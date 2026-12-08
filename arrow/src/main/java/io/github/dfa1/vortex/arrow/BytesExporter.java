package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinDictArray;
import io.github.dfa1.vortex.reader.array.LazyFsstVarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;
import io.github.dfa1.vortex.reader.array.VarBinSlicedArray;
import io.github.dfa1.vortex.reader.array.VarBinViewArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BaseLargeVariableWidthVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.types.pojo.ArrowType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/// Copies a string or binary column into an Arrow `Utf8`, `LargeUtf8`, `Binary` or `LargeBinary`
/// vector, as Rust's `to_arrow_byte_array`: an offsets-backed column's bytes in one copy and its
/// offsets rebased in one pass, an FSST column decoded in one call, a dictionary's values gathered
/// row by row from its pool.
final class BytesExporter {

    private static final int VIEW_SIZE = 16;
    private static final int MAX_INLINED_SIZE = 12;

    private BytesExporter() {
    }

    static void export(FieldVector vector, MaskedArray.Unwrapped parts, int n, BufferAllocator allocator,
                       SegmentAllocator scratch) {
        if (!(parts.inner() instanceof VarBinArray src)) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName()
                    + " as Arrow " + vector.getField().getType());
        }
        boolean large = vector instanceof BaseLargeVariableWidthVector;
        int width = large ? Long.BYTES : Integer.BYTES;
        List<ArrowBuf> buffers = new ArrayList<>(3);
        try {
            ArrowBuf validity = allocator.buffer(ColumnExporter.validityBytes(n));
            buffers.add(validity);
            ColumnExporter.validity(parts.validity(), validity, n, scratch);
            ArrowBuf offsets = allocator.buffer((n + 1L) * width);
            buffers.add(offsets);
            MemorySegment out = ColumnExporter.segment(offsets, (n + 1L) * width);
            ArrowBuf data = switch (src) {
                case VarBinOffsetArray o -> rebase(o, n, out, large, allocator);
                case VarBinDictArray d -> gather(d, 0, n, out, large, allocator);
                // a chunk cut from a longer dictionary column, as the scan's repartitioning cuts them
                case VarBinSlicedArray s when s.inner() instanceof VarBinDictArray d ->
                        gather(d, s.offset(), n, out, large, allocator);
                // the whole chunk's code stream decoded in one call, as Rust's canonical FSST
                case LazyFsstVarBinArray f -> rebase(VarBinArray.toOffsetMode(f, scratch), n, out, large, allocator);
                // Rust's own string form, so every string vortex-jni writes arrives this way
                case VarBinViewArray v -> views(v, n, out, large, allocator);
                default -> rows(src, n, out, large, allocator);
            };
            buffers.add(data);
            if (isString(vector.getField().getType()) && src.dtype() instanceof DType.Binary) {
                requireUtf8(validity, out, data, n, large);
            }
            vector.loadFieldBuffers(new ArrowFieldNode(n, BitVectorHelper.getNullCount(validity, n)), buffers);
        } finally {
            // the vector retained what it keeps
            buffers.forEach(ArrowBuf::close);
        }
    }

    /// The bytes the rows span, copied at once, and the offsets shifted to start at zero.
    private static ArrowBuf rebase(VarBinOffsetArray src, int n, MemorySegment out, boolean large,
                                   BufferAllocator allocator) {
        MemorySegment in = src.offsetsSegment();
        PType ptype = src.offsetsPtype();
        if (in.byteSize() < (n + 1L) * ptype.byteSize()) {
            throw new VortexException("varbin offsets hold fewer than the " + (n + 1) + " entries " + n
                    + " rows need");
        }
        long first = offsetAt(in, ptype, 0);
        long last = offsetAt(in, ptype, n);
        if (first < 0 || last < first || last > src.bytesSegment().byteSize()) {
            throw new VortexException("varbin offsets [" + first + ", " + last + "] are outside the "
                    + src.bytesSegment().byteSize() + " bytes");
        }
        long total = last - first;
        requireFits(total, large);
        boolean decreasing = false;
        if (ptype == PType.I32 && !large) {
            // the common case: one branch-free pass the JIT can vectorize
            int base = (int) first;
            int previous = base;
            for (int i = 0; i <= n; i++) {
                int offset = in.getAtIndex(VortexFormat.LE_INT, i);
                decreasing |= offset < previous;
                previous = offset;
                out.setAtIndex(VortexFormat.LE_INT, i, offset - base);
            }
        } else {
            long previous = first;
            for (int i = 0; i <= n; i++) {
                long offset = offsetAt(in, ptype, i);
                decreasing |= offset < previous;
                previous = offset;
                setOffset(out, i, offset - first, large);
            }
        }
        if (decreasing) {
            throw new VortexException("varbin offsets decrease");
        }
        ArrowBuf data = allocator.buffer(total);
        if (total > 0) {
            MemorySegment.copy(src.bytesSegment(), first, ColumnExporter.segment(data, total), 0, total);
        }
        return data;
    }

    /// Rows `first..first + n` of a dictionary, each value copied from its pool, without a `byte[]`
    /// per row.
    private static ArrowBuf gather(VarBinDictArray src, long first, int n, MemorySegment out, boolean large,
                                   BufferAllocator allocator) {
        if (first < 0 || first + n > src.length()) {
            throw new VortexException("rows " + first + ".." + (first + n) + " are outside the dictionary's "
                    + src.length() + " rows");
        }
        VarBinOffsetArray pool = src.values();
        MemorySegment poolOffsets = pool.offsetsSegment();
        PType ptype = pool.offsetsPtype();
        long entries = pool.length();
        long total = 0;
        for (int i = 0; i < n; i++) {
            long code = src.code(first + i);
            if (code < 0 || code >= entries) {
                throw new VortexException("dictionary code " + code + " at row " + i + " is outside its "
                        + entries + " values");
            }
            long start = offsetAt(poolOffsets, ptype, code);
            long end = offsetAt(poolOffsets, ptype, code + 1);
            if (start < 0 || end < start || end > pool.bytesSegment().byteSize()) {
                throw new VortexException("dictionary value " + code + " spans [" + start + ", " + end
                        + "), outside its " + pool.bytesSegment().byteSize() + " bytes");
            }
            setOffset(out, i, total, large);
            total += end - start;
        }
        setOffset(out, n, total, large);
        requireFits(total, large);
        ArrowBuf data = allocator.buffer(total);
        MemorySegment dst = ColumnExporter.segment(data, total);
        long at = 0;
        for (int i = 0; i < n; i++) {
            long code = src.code(first + i);
            long start = offsetAt(poolOffsets, ptype, code);
            long length = offsetAt(poolOffsets, ptype, code + 1) - start;
            MemorySegment.copy(pool.bytesSegment(), start, dst, at, length);
            at += length;
        }
        return data;
    }

    /// A view array's values, each copied from its view (12 bytes or fewer) or its data buffer,
    /// after [ViewExporter#checkViews] has checked every view against the buffers.
    private static ArrowBuf views(VarBinViewArray src, int n, MemorySegment out, boolean large,
                                  BufferAllocator allocator) {
        ViewExporter.checkViews(src, n);
        MemorySegment views = src.views();
        long total = 0;
        for (int i = 0; i < n; i++) {
            setOffset(out, i, total, large);
            total += views.get(VortexFormat.LE_INT, (long) i * VIEW_SIZE);
        }
        setOffset(out, n, total, large);
        requireFits(total, large);
        ArrowBuf data = allocator.buffer(total);
        MemorySegment dst = ColumnExporter.segment(data, total);
        long at = 0;
        for (int i = 0; i < n; i++) {
            long view = (long) i * VIEW_SIZE;
            int size = views.get(VortexFormat.LE_INT, view);
            if (size <= MAX_INLINED_SIZE) {
                MemorySegment.copy(views, view + 4, dst, at, size);
            } else {
                int buffer = views.get(VortexFormat.LE_INT, view + 8);
                long offset = Integer.toUnsignedLong(views.get(VortexFormat.LE_INT, view + 12));
                MemorySegment.copy(src.dataBufs()[buffer], offset, dst, at, size);
            }
            at += size;
        }
        return data;
    }

    /// Any other representation, value by value.
    ///
    /// ponytail: a `byte[]` per row; read run-end, sparse and chunked columns in place if a
    /// profile asks
    private static ArrowBuf rows(VarBinArray src, int n, MemorySegment out, boolean large,
                                 BufferAllocator allocator) {
        long total = 0;
        for (int i = 0; i < n; i++) {
            setOffset(out, i, total, large);
            total += src.getByteLength(i);
        }
        setOffset(out, n, total, large);
        requireFits(total, large);
        ArrowBuf data = allocator.buffer(total);
        try {
            MemorySegment dst = ColumnExporter.segment(data, total);
            long at = 0;
            for (int i = 0; i < n; i++) {
                // a malformed row throws here, after its length passed above
                byte[] value = src.getBytes(i);
                if (value.length != src.getByteLength(i)) {
                    throw new VortexException("row " + i + " holds " + value.length + " bytes but claims "
                            + src.getByteLength(i));
                }
                MemorySegment.copy(value, 0, dst, ValueLayout.JAVA_BYTE, at, value.length);
                at += value.length;
            }
        } catch (RuntimeException e) {
            data.close();
            throw e;
        }
        return data;
    }

    private static long offsetAt(MemorySegment offsets, PType ptype, long i) {
        return switch (ptype) {
            case I8 -> offsets.get(ValueLayout.JAVA_BYTE, i);
            case U8 -> Byte.toUnsignedLong(offsets.get(ValueLayout.JAVA_BYTE, i));
            case I16 -> offsets.getAtIndex(VortexFormat.LE_SHORT, i);
            case U16 -> Short.toUnsignedLong(offsets.getAtIndex(VortexFormat.LE_SHORT, i));
            case I32 -> offsets.getAtIndex(VortexFormat.LE_INT, i);
            case U32 -> Integer.toUnsignedLong(offsets.getAtIndex(VortexFormat.LE_INT, i));
            case I64, U64 -> offsets.getAtIndex(VortexFormat.LE_LONG, i);
            default -> throw new VortexException("varbin offsets must be integers, got " + ptype);
        };
    }

    private static void setOffset(MemorySegment out, long i, long value, boolean large) {
        if (large) {
            out.setAtIndex(VortexFormat.LE_LONG, i, value);
        } else {
            out.setAtIndex(VortexFormat.LE_INT, i, (int) value);
        }
    }

    private static void requireFits(long total, boolean large) {
        if (!large && total > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("a chunk's " + total + " bytes of values do not fit Arrow's 32-bit"
                    + " offsets; export to LargeUtf8 or LargeBinary");
        }
    }

    private static boolean isString(ArrowType type) {
        return type instanceof ArrowType.Utf8 || type instanceof ArrowType.LargeUtf8;
    }

    /// Rust's `validate_live_values_utf8`: a binary exported as a string must be UTF-8 where its
    /// rows are valid; the bytes of a null row are never read.
    private static void requireUtf8(ArrowBuf validity, MemorySegment offsets, ArrowBuf data, int n, boolean large) {
        var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        for (int i = 0; i < n; i++) {
            if (BitVectorHelper.get(validity, i) == 0) {
                continue;
            }
            long start = large ? offsets.getAtIndex(VortexFormat.LE_LONG, i) : offsets.getAtIndex(VortexFormat.LE_INT, i);
            long end = large ? offsets.getAtIndex(VortexFormat.LE_LONG, i + 1L)
                    : offsets.getAtIndex(VortexFormat.LE_INT, i + 1L);
            try {
                decoder.reset().decode(data.nioBuffer(start, Math.toIntExact(end - start)));
            } catch (CharacterCodingException e) {
                throw new VortexException("non UTF-8 data at row " + i + ": " + e, e);
            }
        }
    }
}
