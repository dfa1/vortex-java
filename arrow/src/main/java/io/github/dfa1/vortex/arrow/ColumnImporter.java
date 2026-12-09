package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.ListViewData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.ExtensionTypeVector;
import org.apache.arrow.vector.Decimal256Vector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.FixedSizeBinaryVector;
import org.apache.arrow.vector.ValueVector;
import org.apache.arrow.vector.VariableWidthFieldVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.LargeListVector;
import org.apache.arrow.vector.complex.LargeListViewVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.ListViewVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.RunEndEncodedVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.dictionary.DictionaryEncoder;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Copies one Arrow vector into the column carrier [io.github.dfa1.vortex.writer.VortexWriter]
/// takes for its Vortex dtype: primitive arrays, `byte[][]`, `BigDecimal[]` and the
/// `writer.encode` records, wrapped in [NullableData] when the dtype is nullable. Rust imports each
/// Arrow layout as the matching Vortex array (`vortex-arrow`'s `convert.rs`): a list as a list, a
/// list view and a map as a list view, so the writer starts from the same tree.
final class ColumnImporter {

    private ColumnImporter() {
    }

    /// The carrier of the first `n` rows of `vector`, typed as `dtype`.
    static Object carrier(ValueVector vector, DType dtype, int n, DictionaryProvider dictionaries) {
        DictionaryEncoding encoding = vector.getField().getDictionary();
        if (encoding != null) {
            // Rust's from_arrow_dictionary keeps a DictArray; the writer takes values, so expand
            try (ValueVector decoded = DictionaryEncoder.decode(vector,
                    ArrowImport.dictionary(dictionaries, encoding))) {
                return carrier(decoded, dtype, n, null);
            }
        }
        if (vector instanceof RunEndEncodedVector ree) {
            try (FieldVector expanded = expand(ree, n)) {
                return carrier(expanded, dtype, n, null);
            }
        }
        if (vector instanceof ExtensionTypeVector<?> extension) {
            // an Arrow extension type (arrow.uuid, or any registered one) holds its storage vector
            return carrier(extension.getUnderlyingVector(), dtype, n, dictionaries);
        }
        Object values = values(vector, dtype, n, dictionaries);
        if (dtype instanceof DType.Null) {
            return values;
        }
        if (dtype.nullable()) {
            return new NullableData(values, validity(vector, n));
        }
        if (vector.getNullCount() > 0) {
            // Rust's import_leaf: a non-nullable field fills its null rows with the type's zero
            zeroFill(values, vector, n);
        }
        return values;
    }

    /// The validity of the first `n` rows of `vector`, read from its LSB-first validity bitmap a
    /// byte at a time rather than through a bounds-checked `isNull` per row. A vector without
    /// nulls skips the bitmap; one whose bitmap is shorter than its rows (a vector type that keeps
    /// none) asks `isNull`.
    static boolean[] validity(ValueVector vector, int n) {
        boolean[] out = new boolean[n];
        if (vector.getNullCount() == 0) {
            Arrays.fill(out, true);
            return out;
        }
        int bytes = (n + 7) >>> 3;
        ArrowBuf buffer = vector.getValidityBuffer();
        if (buffer == null || buffer.capacity() < bytes) {
            for (int i = 0; i < n; i++) {
                out[i] = !vector.isNull(i);
            }
            return out;
        }
        byte[] bits = new byte[bytes];
        buffer.getBytes(0, bits);
        for (int i = 0; i < n; i++) {
            out[i] = ((bits[i >>> 3] >>> (i & 7)) & 1) != 0;
        }
        return out;
    }

    private static FieldVector expand(RunEndEncodedVector ree, int n) {
        FieldVector values = ree.getValuesVector();
        FieldVector out = values.getField().createVector(ree.getAllocator());
        try {
            out.setInitialCapacity(n);
            out.allocateNew();
            for (int i = 0; i < n; i++) {
                out.copyFromSafe(ree.getPhysicalIndex(i), i, values);
            }
            out.setValueCount(n);
            return out;
        } catch (RuntimeException e) {
            out.close();
            throw e;
        }
    }

    private static Object values(ValueVector vector, DType dtype, int n, DictionaryProvider dictionaries) {
        if (dtype instanceof DType.Extension e) {
            if (ExtensionId.VORTEX_UUID.equals(e.extensionId())) {
                FixedSizeBinaryVector bytes = (FixedSizeBinaryVector) vector;
                return new FixedSizeListData(bytes(bytes.getDataBuffer(), (long) n * 16), n);
            }
            return values(vector, e.storageDType(), n, dictionaries);
        }
        return switch (dtype) {
            // the writer ignores a null column's data but counts its rows
            case DType.Null _ -> new long[n];
            case DType.Bool _ -> {
                BitVector bits = (BitVector) vector;
                boolean[] out = new boolean[n];
                for (int i = 0; i < n; i++) {
                    out[i] = !bits.isNull(i) && bits.get(i) != 0;
                }
                yield out;
            }
            case DType.Primitive p -> primitive(((BaseFixedWidthVector) vector).getDataBuffer(), p, n);
            case DType.Decimal _ -> {
                BigDecimal[] out = new BigDecimal[n];
                for (int i = 0; i < n; i++) {
                    if (!vector.isNull(i)) {
                        out[i] = switch (vector) {
                            case DecimalVector v -> v.getObject(i);
                            case Decimal256Vector v -> v.getObject(i);
                            default -> throw new VortexException("not a decimal vector: " + vector.getClass());
                        };
                    }
                }
                yield out;
            }
            case DType.Utf8 _, DType.Binary _ -> {
                VariableWidthFieldVector bytes = (VariableWidthFieldVector) vector;
                byte[][] out = new byte[n][];
                for (int i = 0; i < n; i++) {
                    out[i] = bytes.isNull(i) ? null : bytes.get(i);
                }
                yield out;
            }
            case DType.Struct s -> {
                StructVector struct = (StructVector) vector;
                List<Object> fields = new ArrayList<>(s.fieldTypes().size());
                for (int i = 0; i < s.fieldTypes().size(); i++) {
                    fields.add(carrier(struct.getChildByOrdinal(i), s.fieldTypes().get(i), n, dictionaries));
                }
                yield new StructData(fields);
            }
            case DType.Map m -> {
                MapVector map = (MapVector) vector;
                StructVector entries = (StructVector) map.getDataVector();
                int[] offsets = ints(map.getOffsetBuffer(), n + 1);
                int used = offsets[n];
                int[] starts = new int[n];
                int[] sizes = new int[n];
                for (int i = 0; i < n; i++) {
                    starts[i] = offsets[i];
                    sizes[i] = offsets[i + 1] - offsets[i];
                }
                StructData kv = new StructData(List.of(
                        carrier(entries.getChildByOrdinal(0), m.keyType(), used, dictionaries),
                        carrier(entries.getChildByOrdinal(1), m.valueType(), used, dictionaries)));
                yield new ListViewData(kv, starts, sizes, n);
            }
            case DType.List l -> list(vector, l.elementType(), n, dictionaries);
            case DType.FixedSizeList l -> {
                FixedSizeListVector list = (FixedSizeListVector) vector;
                yield new FixedSizeListData(carrier(list.getDataVector(), l.elementType(),
                        Math.multiplyExact(n, l.fixedSize()), dictionaries), n);
            }
            default -> throw new IllegalArgumentException("no Arrow import for " + dtype);
        };
    }

    private static Object list(ValueVector vector, DType element, int n, DictionaryProvider dictionaries) {
        return switch (vector) {
            case ListVector list -> {
                int[] ints = ints(list.getOffsetBuffer(), n + 1);
                long[] offsets = new long[n + 1];
                for (int i = 0; i <= n; i++) {
                    offsets[i] = ints[i];
                }
                yield new ListData(carrier(list.getDataVector(), element, ints[n], dictionaries), offsets, n);
            }
            case LargeListVector list -> {
                long[] offsets = longs(list.getOffsetBuffer(), n + 1);
                yield new ListData(carrier(list.getDataVector(), element, Math.toIntExact(offsets[n]), dictionaries),
                        offsets, n);
            }
            // Rust imports a list view as a ListViewArray and its compressor keeps it one
            case ListViewVector list -> new ListViewData(
                    carrier(list.getDataVector(), element, list.getDataVector().getValueCount(), dictionaries),
                    ints(list.getOffsetBuffer(), n), ints(list.getSizeBuffer(), n), n);
            case LargeListViewVector list -> new ListViewData(
                    carrier(list.getDataVector(), element, list.getDataVector().getValueCount(), dictionaries),
                    narrow(longs(list.getOffsetBuffer(), n)), narrow(longs(list.getSizeBuffer(), n)), n);
            default -> throw new IllegalArgumentException("not a list vector: " + vector.getClass().getSimpleName());
        };
    }

    private static int[] narrow(long[] values) {
        int[] out = new int[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = Math.toIntExact(values[i]);
        }
        return out;
    }

    private static Object primitive(ArrowBuf data, DType.Primitive dtype, int n) {
        ByteBuffer buffer = ByteBuffer.allocate(0);
        if (n > 0) {
            buffer = data.nioBuffer(0, Math.multiplyExact(n, dtype.ptype().byteSize())).order(ByteOrder.LITTLE_ENDIAN);
        }
        return switch (dtype.ptype()) {
            case I8, U8 -> {
                byte[] out = new byte[n];
                buffer.get(out);
                yield out;
            }
            // F16 as its raw half-float bits, as the writer takes it
            case I16, U16, F16 -> {
                short[] out = new short[n];
                buffer.asShortBuffer().get(out);
                yield out;
            }
            case I32, U32 -> {
                int[] out = new int[n];
                buffer.asIntBuffer().get(out);
                yield out;
            }
            case I64, U64 -> {
                long[] out = new long[n];
                buffer.asLongBuffer().get(out);
                yield out;
            }
            case F32 -> {
                float[] out = new float[n];
                buffer.asFloatBuffer().get(out);
                yield out;
            }
            case F64 -> {
                double[] out = new double[n];
                buffer.asDoubleBuffer().get(out);
                yield out;
            }
        };
    }

    private static byte[] bytes(ArrowBuf data, long length) {
        byte[] out = new byte[Math.toIntExact(length)];
        if (length > 0) {
            data.getBytes(0, out);
        }
        return out;
    }

    private static int[] ints(ArrowBuf data, int n) {
        int[] out = new int[n];
        if (n > 0 && data.capacity() > 0) {
            data.nioBuffer(0, n * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(out);
        }
        return out;
    }

    private static long[] longs(ArrowBuf data, int n) {
        long[] out = new long[n];
        if (n > 0 && data.capacity() > 0) {
            data.nioBuffer(0, Math.multiplyExact(n, Long.BYTES)).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().get(out);
        }
        return out;
    }

    /// Zeroes the null rows of a non-nullable leaf. A container keeps its storage, as Rust's
    /// `level_validity` gives it no validity and leaves the rows as they are.
    private static void zeroFill(Object values, ValueVector vector, int n) {
        for (int i = 0; i < n; i++) {
            if (!vector.isNull(i)) {
                continue;
            }
            switch (values) {
                case byte[] a -> a[i] = 0;
                case short[] a -> a[i] = 0;
                case int[] a -> a[i] = 0;
                case long[] a -> a[i] = 0;
                case float[] a -> a[i] = 0;
                case double[] a -> a[i] = 0;
                case boolean[] a -> a[i] = false;
                case byte[][] a -> a[i] = new byte[0];
                case BigDecimal[] a -> a[i] = BigDecimal.ZERO;
                default -> {
                    return;
                }
            }
        }
    }
}
