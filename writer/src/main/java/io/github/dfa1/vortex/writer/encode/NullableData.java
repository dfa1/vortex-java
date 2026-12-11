package io.github.dfa1.vortex.writer.encode;

import java.util.Arrays;
import java.util.List;

/// Writer-side carrier for nullable column data: a packed values array paired with a
/// per-row validity bitmap.
///
/// `values` carries the raw storage in the shape an [EncodingEncoder] expects
/// (`int[]`, `long[]`, `byte[]`, `double[]`, ...). Null
/// positions hold zero-valued placeholders so primitive encoders can compress them
/// alongside real data. `validity` has the same logical length: `true`
/// for valid rows, `false` for nulls.
///
/// A nullable primitive column keeps its validity on the encoding that stores the values, as
/// Rust's arrays do (a `vortex.primitive` or `fastlanes.bitpacked` with a `vortex.bool` child);
/// other nullable columns are written as `vortex.masked`: a non-nullable child (the storage)
/// plus a Bool validity child. Readers reconstruct a `MaskedArray` — named as text, not linked,
/// because the writer module does not depend on the reader.
///
/// Invariant: `values` length (or storage row count) matches
/// `validity.length`; placeholders at null positions must be zero so
/// the validity child contains no semantic nulls.
///
/// @param values   packed values array; concrete type depends on the column dtype
/// @param validity per-row validity bitmap, parallel to `values`
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
public record NullableData(Object values, boolean[] validity) {

    /// Returns the number of rows.
    ///
    /// @return the validity length
    public int length() {
        return validity.length;
    }

    /// Returns the number of null rows.
    ///
    /// @return how many rows are invalid
    public int nullCount() {
        int valid = 0;
        for (boolean v : validity) {
            valid += v ? 1 : 0;
        }
        return validity.length - valid;
    }

    /// The positions of the valid rows, in order.
    ///
    /// @param nulls the null count, [#nullCount()]
    /// @return one index per valid row
    public int[] validIndices(int nulls) {
        int[] out = new int[validity.length - nulls];
        for (int i = 0, p = 0; p < out.length; i++) {
            if (validity[i]) {
                out[p++] = i;
            }
        }
        return out;
    }

    /// Returns the values of the valid rows, in row order: the array Rust's stats see, since
    /// they skip nulls (`vortex-compressor` `stats/integer.rs`).
    ///
    /// @return a new primitive (or text: `String[]`, `byte[][]`) array of the same type as `values`,
    ///         one element per valid row
    public Object validValues() {
        int count = validity.length - nullCount();
        return switch (values) {
            case Object[] a -> {
                Object[] out = Arrays.copyOf(a, count);
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case byte[] a -> {
                byte[] out = new byte[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case short[] a -> {
                short[] out = new short[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case int[] a -> {
                int[] out = new int[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case long[] a -> {
                long[] out = new long[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case float[] a -> {
                float[] out = new float[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case double[] a -> {
                double[] out = new double[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            case boolean[] a -> {
                boolean[] out = new boolean[count];
                for (int i = 0, j = 0; j < count; i++) {
                    if (validity[i]) {
                        out[j++] = a[i];
                    }
                }
                yield out;
            }
            default -> throw new IllegalArgumentException("not a primitive array: " + values.getClass());
        };
    }

    /// `data` with the validity of every array in it that has no null dropped, at every level of a
    /// nested carrier: Rust's Arrow import gives such an array `Validity::AllValid`, which a slice
    /// keeps and which writes no validity child (#857), while an array with a null gets a bitmap,
    /// which a slice keeps as a bitmap even where every one of its rows is valid (#856). Resolving it
    /// once per batch, where the batch enters the writer, leaves a [NullableData] downstream always
    /// Rust's bitmap.
    ///
    /// @param data a column carrier as the caller passed it
    /// @return the carrier with every null-free validity dropped
    public static Object withoutAllValid(Object data) {
        return switch (data) {
            case NullableData(var values, var validity) -> {
                Object inner = withoutAllValid(values);
                if (BitmapCompressor.allTrue(validity)) {
                    yield inner;
                }
                yield inner == values ? data : new NullableData(inner, validity);
            }
            case StructData(var fields) -> {
                List<Object> resolved = fields.stream().map(NullableData::withoutAllValid).toList();
                yield sameElements(fields, resolved) ? data : new StructData(resolved);
            }
            case ListData(var elements, var offsets, var outerLen) -> {
                Object inner = withoutAllValid(elements);
                yield inner == elements ? data : new ListData(inner, offsets, outerLen);
            }
            case ListViewData(var elements, var offsets, var sizes, var outerLen) -> {
                Object inner = withoutAllValid(elements);
                yield inner == elements ? data : new ListViewData(inner, offsets, sizes, outerLen);
            }
            case FixedSizeListData(var elements, var outerLen) -> {
                Object inner = withoutAllValid(elements);
                yield inner == elements ? data : new FixedSizeListData(inner, outerLen);
            }
            case null, default -> data;
        };
    }

    private static boolean sameElements(List<Object> a, List<Object> b) {
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }
}
