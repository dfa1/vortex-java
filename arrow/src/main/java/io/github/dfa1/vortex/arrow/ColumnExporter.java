package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.FixedSizeListArray;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.reader.array.MapArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedBoolArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VariantArray;
import io.github.dfa1.vortex.reader.decode.SegmentBroadcast;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BaseLargeVariableWidthVector;
import org.apache.arrow.vector.BaseVariableWidthVector;
import org.apache.arrow.vector.BaseVariableWidthViewVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.Decimal256Vector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.FixedSizeBinaryVector;
import org.apache.arrow.vector.NullVector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.LargeListVector;
import org.apache.arrow.vector.complex.LargeListViewVector;
import org.apache.arrow.vector.complex.ListViewVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.types.pojo.Field;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.ArrayList;
import java.util.function.Consumer;

/// Copies one decoded Vortex column into a new Arrow vector.
///
/// A nullable column arrives as a [MaskedArray]: its payload is copied as the vector's values and
/// its validity bitmap, already Arrow's LSB-first layout, as the vector's validity.
final class ColumnExporter {

    /// The fields of an unshredded Parquet Variant, as `ParquetVariantEncodingDecoder` decodes them.
    private static final List<ColumnName> VARIANT_FIELDS = List.of(ColumnName.of("metadata"), ColumnName.of("value"));

    private ColumnExporter() {
    }

    /// Exports `array` as a vector of `field`'s type.
    ///
    /// @param field     the Arrow field, from [ArrowExport#field]
    /// @param array     the decoded column
    /// @param allocator the allocator for the vector's buffers
    /// @param scratch   allocator for decoded intermediates, freed after the export
    /// @return the vector; the caller closes it
    static FieldVector export(Field field, Array array, BufferAllocator allocator, SegmentAllocator scratch) {
        int n = IoBounds.toIntSize(array.length());
        MaskedArray.Unwrapped parts = unwrapAll(array, n, scratch);
        FieldVector vector = field.createVector(allocator);
        try {
            switch (vector) {
                case NullVector v -> v.setValueCount(n);
                // before the fixed-width case: BitVector is one, but packs a value per bit
                case BitVector v -> bits(v, parts, n, scratch);
                // before the fixed-width case: both are one, but a Vortex decimal's width varies
                case DecimalVector v -> DecimalExporter.export(v, parts, n, scratch);
                case Decimal256Vector v -> DecimalExporter.export(v, parts, n, scratch);
                // before the fixed-width case: a uuid's storage is a fixed-size list of bytes
                case FixedSizeBinaryVector v -> fixedSizeBinary(v, parts, n, scratch);
                case UuidVector v -> fixedSizeBinary(v.getUnderlyingVector(), parts, n, scratch);
                case BaseFixedWidthVector v -> fixedWidth(v, parts, n, allocator, scratch);
                case BaseVariableWidthViewVector v -> ViewExporter.export(v, parts, n, allocator, scratch);
                case BaseVariableWidthVector v -> BytesExporter.export(v, parts, n, allocator, scratch);
                case BaseLargeVariableWidthVector v -> BytesExporter.export(v, parts, n, allocator, scratch);
                // before the list case: a map is a list of its entries
                case MapVector v -> NestedExporter.list(v, v.getDataVector(), mapEntries(parts, n, scratch), n,
                        allocator, scratch);
                case ListVector v -> NestedExporter.list(v, v.getDataVector(), parts, n, allocator, scratch);
                case LargeListVector v -> NestedExporter.list(v, v.getDataVector(), parts, n, allocator, scratch);
                case ListViewVector v -> NestedExporter.list(v, v.getDataVector(), parts, n, allocator, scratch);
                case LargeListViewVector v -> NestedExporter.list(v, v.getDataVector(), parts, n, allocator, scratch);
                case FixedSizeListVector v -> NestedExporter.fixedSizeList(v, parts, n, allocator, scratch);
                case StructVector v -> NestedExporter.struct(v, parts, n, allocator, scratch);
                default -> throw new IllegalArgumentException("no Arrow export for " + field + " yet");
            }
            return vector;
        } catch (RuntimeException e) {
            vector.close();
            throw e;
        }
    }

    /// Splits `array` into its payload and one validity. A nullable field of a nullable struct comes
    /// masked twice, its own nulls inside the struct's; a row is valid only if every layer says so.
    private static MaskedArray.Unwrapped unwrapAll(Array array, int n, SegmentAllocator scratch) {
        MaskedArray.Unwrapped parts = MaskedArray.unwrap(array);
        while (parts.inner() instanceof MaskedArray inner) {
            MaskedArray.Unwrapped next = MaskedArray.unwrap(inner);
            parts = new MaskedArray.Unwrapped(next.inner(), and(parts.validity(), next.validity(), n, scratch));
        }
        if (parts.inner() instanceof VariantArray variant) {
            parts = variantStorage(variant, parts.validity(), n, scratch);
        }
        return parts;
    }

    /// A variant's Parquet Variant binaries, the `{metadata, value}` struct Arrow's
    /// `arrow.parquet.variant` stores, with the variant's own nulls.
    private static MaskedArray.Unwrapped variantStorage(VariantArray variant, BoolArray validity, int n,
                                                       SegmentAllocator scratch) {
        MaskedArray.Unwrapped core = unwrapAll(variant.coreStorage(), n, scratch);
        if (!(core.inner() instanceof StructArray struct)
                || !((DType.Struct) struct.dtype()).fieldNames().equals(VARIANT_FIELDS)) {
            throw new IllegalArgumentException("no Arrow export yet for a variant whose Parquet storage carries "
                    + core.inner().dtype());
        }
        BoolArray rows = and(validity, core.validity(), n, scratch);
        if (variant.shredded() != null) {
            // Rust unshreds into the default {metadata, value} field (#843)
            struct = VariantUnshredder.unshred(variant, struct, rows, n, scratch);
        }
        return new MaskedArray.Unwrapped(struct, rows);
    }

    /// A map's entries list, with the map's own nulls: the entries carry them, as a mask over the
    /// list view.
    private static MaskedArray.Unwrapped mapEntries(MaskedArray.Unwrapped parts, int n, SegmentAllocator scratch) {
        if (!(parts.inner() instanceof MapArray map)) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName() + " as an Arrow map");
        }
        MaskedArray.Unwrapped entries = unwrapAll(map.entries(), n, scratch);
        return new MaskedArray.Unwrapped(entries.inner(), and(parts.validity(), entries.validity(), n, scratch));
    }

    /// The rows valid in both `a` and `b`, either of which may be `null` (all valid).
    static BoolArray and(BoolArray a, BoolArray b, int n, SegmentAllocator scratch) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        long bytes = validityBytes(n);
        MemorySegment left = a.materialize(scratch);
        MemorySegment right = b.materialize(scratch);
        if (left.byteSize() < bytes || right.byteSize() < bytes) {
            throw new VortexException("validity bitmap shorter than its " + n + " rows");
        }
        MemorySegment out = scratch.allocate(bytes);
        long words = bytes & ~(Long.BYTES - 1L);
        for (long i = 0; i < words; i += Long.BYTES) {
            out.set(ValueLayout.JAVA_LONG_UNALIGNED, i,
                    left.get(ValueLayout.JAVA_LONG_UNALIGNED, i) & right.get(ValueLayout.JAVA_LONG_UNALIGNED, i));
        }
        for (long i = words; i < bytes; i++) {
            out.set(ValueLayout.JAVA_BYTE, i,
                    (byte) (left.get(ValueLayout.JAVA_BYTE, i) & right.get(ValueLayout.JAVA_BYTE, i)));
        }
        return new MaterializedBoolArray(DTypes.BOOL, n, out);
    }

    /// Writes the validity bitmap of `n` rows into `dst`: all valid when `validity` is `null`.
    static void validity(BoolArray validity, ArrowBuf dst, int n, SegmentAllocator scratch) {
        long bytes = validityBytes(n);
        if (validity == null) {
            dst.setOne(0L, bytes);
        } else {
            copy(validity.materialize(scratch), dst, bytes);
        }
    }

    /// Loads a vector's own buffers: a validity buffer for `validity`, then whatever `rest` appends
    /// (list offsets, views and their data). The vector retains what it keeps; every buffer is
    /// closed here, on success or failure.
    static void load(FieldVector vector, BoolArray validity, int n, BufferAllocator allocator,
                     SegmentAllocator scratch, Consumer<List<ArrowBuf>> rest) {
        List<ArrowBuf> buffers = new ArrayList<>();
        try {
            ArrowBuf validityBuf = allocator.buffer(validityBytes(n));
            buffers.add(validityBuf);
            validity(validity, validityBuf, n, scratch);
            rest.accept(buffers);
            vector.loadFieldBuffers(new ArrowFieldNode(n, BitVectorHelper.getNullCount(validityBuf, n)), buffers);
        } finally {
            buffers.forEach(ArrowBuf::close);
        }
    }

    /// Copies the first `bytes` of `src` to the start of `dst`.
    ///
    /// @throws VortexException if `src` is shorter than `bytes`: a decoded buffer smaller than its
    ///                         declared rows is malformed input, not an out-of-bounds read
    static void copy(MemorySegment src, ArrowBuf dst, long bytes) {
        if (src.byteSize() < bytes) {
            throw new VortexException("decoded buffer of " + src.byteSize() + " bytes holds fewer than the "
                    + bytes + " bytes its rows need");
        }
        if (bytes > 0) {
            MemorySegment.copy(src, 0, segment(dst, bytes), 0, bytes);
        }
    }

    /// The first `bytes` of `buf` as a writable segment, through the buffer's NIO view rather than
    /// the restricted `MemorySegment.reinterpret`, so callers need no native access.
    static MemorySegment segment(ArrowBuf buf, long bytes) {
        return MemorySegment.ofBuffer(buf.nioBuffer(0, Math.toIntExact(bytes)));
    }

    static long validityBytes(int n) {
        return BitVectorHelper.getValidityBufferSizeFromCount(n);
    }

    /// A bool column: Vortex's bitmap is Arrow's layout, copied as is.
    private static void bits(BitVector vector, MaskedArray.Unwrapped parts, int n, SegmentAllocator scratch) {
        vector.allocateNew(n);
        copy(parts.inner().materialize(scratch), vector.getDataBuffer(), validityBytes(n));
        validity(parts.validity(), vector.getValidityBuffer(), n, scratch);
        vector.setValueCount(n);
    }

    /// A `FixedSizeList(U8, width)` as Arrow fixed-size binary, as Rust's `try_fsl_to_fsb`: each
    /// row's bytes are its list's elements.
    private static void fixedSizeBinary(FixedSizeBinaryVector vector, MaskedArray.Unwrapped parts, int n,
                                        SegmentAllocator scratch) {
        int width = vector.getByteWidth();
        if (!(parts.inner() instanceof FixedSizeListArray list) || list.fixedSize() != width) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName()
                    + " as Arrow fixed-size binary of " + width + " bytes");
        }
        long bytes = (long) n * width;
        vector.allocateNew(n);
        if (n > 0) {
            MemorySegment src = Array.limited(list.elements(), bytes).materialize(scratch);
            if (src.byteSize() < bytes) {
                throw new VortexException("fixed-size binary of " + n + " rows of " + width
                        + " bytes has only " + src.byteSize() + " bytes");
            }
            MemorySegment.copy(src, 0, segment(vector.getDataBuffer(), bytes), 0, bytes);
        }
        validity(parts.validity(), vector.getValidityBuffer(), n, scratch);
        vector.setValueCount(n);
    }

    /// A fixed-width column, decoded straight into the vector's data buffer: [IntoSegment] hands
    /// that buffer to the array's `materialize` as its output, so the values are written once
    /// instead of into a scratch segment and then copied. A decoded buffer may also come back
    /// elsewhere, a zero-copy slice of the file or one value for every row (a constant child the
    /// decoder broadcasts lazily); [SegmentBroadcast#broadcastCopy] copies or expands those, and
    /// fails with a [VortexException] on any other short buffer.
    private static void fixedWidth(BaseFixedWidthVector vector, MaskedArray.Unwrapped parts, int n,
                                   BufferAllocator allocator, SegmentAllocator scratch) {
        long bytes = (long) n * vector.getTypeWidth();
        load(vector, parts.validity(), n, allocator, scratch, buffers -> {
            ArrowBuf data = allocator.buffer(bytes);
            buffers.add(data);
            if (n > 0) {
                MemorySegment dst = segment(data, bytes);
                MemorySegment src = parts.inner().materialize(new IntoSegment(dst, scratch));
                if (!src.isNative() || src.address() != dst.address()) {
                    SegmentBroadcast.broadcastCopy(src, dst, n, vector.getTypeWidth());
                }
            }
        });
    }

    /// Hands out `target`, zeroed as an [java.lang.foreign.Arena] would, for the first request of
    /// exactly its size it can align; every other request goes to `fallback`. An array's
    /// `materialize` allocates its output this way, so the output lands in `target`; any scratch
    /// the decode allocates first and drops is still correct, since the caller copies whatever
    /// segment comes back unless it is `target` itself.
    private static final class IntoSegment implements SegmentAllocator {

        private final MemorySegment target;
        private final SegmentAllocator fallback;
        private boolean handedOut;

        IntoSegment(MemorySegment target, SegmentAllocator fallback) {
            this.target = target;
            this.fallback = fallback;
        }

        @Override
        public MemorySegment allocate(long byteSize, long byteAlignment) {
            if (!handedOut && byteSize == target.byteSize() && target.address() % byteAlignment == 0) {
                handedOut = true;
                target.fill((byte) 0);
                return target;
            }
            return fallback.allocate(byteSize, byteAlignment);
        }
    }
}
