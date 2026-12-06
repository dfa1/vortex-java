package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinDictArray;
import io.github.dfa1.vortex.reader.array.VarBinSlicedArray;
import io.github.dfa1.vortex.reader.array.VarBinViewArray;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BaseVariableWidthViewVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/// Exports a string or binary column as an Arrow view vector (`Utf8View`/`BinaryView`), Rust's
/// default for both.
///
/// Each row is a 16-byte view: the u32 length, then the value inline when it is at most 12 bytes,
/// else a 4-byte prefix, the u32 index of its data buffer and the u32 offset in it. A Vortex view
/// array already has this layout and is copied as is; a dictionary builds its values' views once
/// and gathers one view per row, as Rust's `take` over a view array does; anything else writes a
/// view per row.
final class ViewExporter {

    private static final int VIEW_SIZE = 16;
    private static final int MAX_INLINED_SIZE = 12;
    private static final int PREFIX_SIZE = 4;

    private ViewExporter() {
    }

    static void export(BaseVariableWidthViewVector vector, MaskedArray.Unwrapped parts, int n,
                       BufferAllocator allocator, SegmentAllocator scratch) {
        if (!(parts.inner() instanceof VarBinArray src)) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName() + " as Arrow views");
        }
        List<ArrowBuf> buffers = new ArrayList<>();
        try {
            ArrowBuf validity = allocator.buffer(ColumnExporter.validityBytes(n));
            buffers.add(validity);
            ColumnExporter.validity(parts.validity(), validity, n, scratch);
            ArrowBuf views = allocator.buffer((long) n * VIEW_SIZE);
            buffers.add(views);
            buffers.addAll(writeViews(src, n, ColumnExporter.segment(views, (long) n * VIEW_SIZE), allocator, scratch));
            vector.loadFieldBuffers(new ArrowFieldNode(n, BitVectorHelper.getNullCount(validity, n)), buffers);
        } finally {
            // the vector retained what it keeps
            buffers.forEach(ArrowBuf::close);
        }
    }

    /// Fills `views` with `n` views of `src` and returns the data buffers they point into.
    private static List<ArrowBuf> writeViews(VarBinArray src, int n, MemorySegment views, BufferAllocator allocator,
                                             SegmentAllocator scratch) {
        return switch (src) {
            case VarBinViewArray v -> copyViews(v, n, views, allocator);
            case VarBinDictArray d -> gather(d, 0, n, views, allocator, scratch);
            case VarBinSlicedArray s when s.inner() instanceof VarBinDictArray d ->
                    gather(d, s.offset(), n, views, allocator, scratch);
            default -> build(src, n, views, allocator);
        };
    }

    /// Copies a Vortex view array's views and data buffers as they are, after checking every view:
    /// Arrow, and any native consumer the vector is handed to, read them without bounds checks.
    private static List<ArrowBuf> copyViews(VarBinViewArray src, int n, MemorySegment views, BufferAllocator allocator) {
        checkViews(src, n);
        MemorySegment.copy(src.views(), 0, views, 0, (long) n * VIEW_SIZE);
        List<ArrowBuf> data = new ArrayList<>(src.dataBufs().length);
        try {
            for (MemorySegment buf : src.dataBufs()) {
                ArrowBuf copy = allocator.buffer(buf.byteSize());
                data.add(copy);
                ColumnExporter.copy(buf, copy, buf.byteSize());
            }
        } catch (RuntimeException e) {
            data.forEach(ArrowBuf::close);
            throw e;
        }
        return data;
    }

    /// Views of rows `start..start+n` of a dictionary column: the dictionary's values get their
    /// views once, then each row copies the view its code selects.
    private static List<ArrowBuf> gather(VarBinDictArray dict, long start, int n, MemorySegment views,
                                         BufferAllocator allocator, SegmentAllocator scratch) {
        VarBinArray values = dict.values();
        int valueCount = Math.toIntExact(values.length());
        MemorySegment valueViews = scratch.allocate((long) valueCount * VIEW_SIZE);
        List<ArrowBuf> data = build(values, valueCount, valueViews, allocator);
        try {
            for (int i = 0; i < n; i++) {
                // codes are not checked against the dictionary at decode, so a bad one is caught here
                long code = dict.code(start + i);
                if (code < 0 || code >= valueCount) {
                    throw new VortexException("dictionary code " + code + " at row " + (start + i)
                            + " is outside a dictionary of " + valueCount + " values");
                }
                MemorySegment.copy(valueViews, code * VIEW_SIZE, views, (long) i * VIEW_SIZE, VIEW_SIZE);
            }
        } catch (RuntimeException e) {
            data.forEach(ArrowBuf::close);
            throw e;
        }
        return data;
    }

    /// Rejects views that do not fit: fewer than `n` of them, a negative length, or a long value
    /// whose buffer index or byte range falls outside the data buffers.
    private static void checkViews(VarBinViewArray src, int n) {
        MemorySegment views = src.views();
        if (views.byteSize() < (long) n * VIEW_SIZE) {
            throw new VortexException("varbin views segment of " + views.byteSize() + " bytes holds fewer than "
                    + n + " views");
        }
        MemorySegment[] data = src.dataBufs();
        for (int i = 0; i < n; i++) {
            long view = (long) i * VIEW_SIZE;
            int size = views.get(VortexFormat.LE_INT, view);
            if (size < 0) {
                throw new VortexException("negative varbin view size " + size + " at row " + i);
            }
            if (size > MAX_INLINED_SIZE) {
                long buffer = Integer.toUnsignedLong(views.get(VortexFormat.LE_INT, view + 8));
                long offset = Integer.toUnsignedLong(views.get(VortexFormat.LE_INT, view + 12));
                if (buffer >= data.length || offset + size > data[(int) buffer].byteSize()) {
                    throw new VortexException("varbin view at row " + i + " points at bytes [" + offset + ", "
                            + (offset + size) + ") of data buffer " + buffer + ", outside the " + data.length
                            + " data buffer(s)");
                }
            }
        }
    }

    /// Writes a view per row, appending values longer than 12 bytes to one data buffer.
    private static List<ArrowBuf> build(VarBinArray src, int n, MemorySegment views, BufferAllocator allocator) {
        long[] longBytes = {0};
        src.forEachByteLength(length -> {
            if (length > MAX_INLINED_SIZE) {
                longBytes[0] += length;
            }
        });
        // ponytail: one data buffer, so at most 2 GiB of long values per chunk; split past that
        if (longBytes[0] > Integer.MAX_VALUE) {
            throw new VortexException("a chunk's string values over 12 bytes total " + longBytes[0]
                    + " bytes; the Arrow export holds at most 2 GiB of them per chunk");
        }
        ArrowBuf data = allocator.buffer(longBytes[0]);
        try {
            MemorySegment dataSegment = ColumnExporter.segment(data, longBytes[0]);
            views.fill((byte) 0); // the bytes after a short inline value must be zero
            int offset = 0;
            for (int i = 0; i < n; i++) {
                // ponytail: a byte[] per row; read offsets-backed arrays in place if a profile asks
                byte[] value = src.getBytes(i);
                long view = (long) i * VIEW_SIZE;
                views.set(VortexFormat.LE_INT, view, value.length);
                if (value.length <= MAX_INLINED_SIZE) {
                    MemorySegment.copy(value, 0, views, ValueLayout.JAVA_BYTE, view + 4, value.length);
                } else {
                    MemorySegment.copy(value, 0, views, ValueLayout.JAVA_BYTE, view + 4, PREFIX_SIZE);
                    views.set(VortexFormat.LE_INT, view + 8, 0);
                    views.set(VortexFormat.LE_INT, view + 12, offset);
                    MemorySegment.copy(value, 0, dataSegment, ValueLayout.JAVA_BYTE, offset, value.length);
                    offset += value.length;
                }
            }
        } catch (RuntimeException e) {
            data.close();
            throw e;
        }
        if (longBytes[0] == 0) {
            data.close();
            return List.of();
        }
        return List.of(data);
    }
}
