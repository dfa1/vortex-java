package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/// A struct column is written as Rust's `vortex.struct` layout: each field is its own column,
/// chunked and compressed on its own, under a validity child when the struct is nullable. The
/// writer's per-column machinery (repartition, global dictionaries, zone maps, segment sizes) is
/// keyed by [ColumnName], so each field of a struct, at any depth, is a *leaf column* named
/// `parent/field`; a struct with no fields stays a leaf, written as one array.
///
/// Rust zones the fields of a struct only while no struct above them is nullable.
final class StructColumns {

    private final DType.Struct leafSchema;
    private final Set<ColumnName> unzoned;
    private final Map<ColumnName, ColumnName> owners;

    /// @param schema the file's schema
    /// @throws IllegalArgumentException if a leaf's `parent/field` name equals another column's
    StructColumns(DType.Struct schema) {
        List<ColumnName> names = new ArrayList<>();
        List<DType> types = new ArrayList<>();
        this.unzoned = new LinkedHashSet<>();
        this.owners = new LinkedHashMap<>();
        for (int i = 0; i < schema.fieldNames().size(); i++) {
            flatten(schema.fieldNames().get(i), schema.fieldNames().get(i), schema.fieldTypes().get(i), true, names, types);
        }
        this.leafSchema = new DType.Struct(names, types, false);
    }

    /// Whether `dtype` is written as a struct layout rather than as one array.
    static boolean isLayoutStruct(DType dtype) {
        return dtype instanceof DType.Struct struct && !struct.fieldNames().isEmpty();
    }

    /// The leaf column of `field` in the struct column `parent`.
    static ColumnName fieldKey(ColumnName parent, ColumnName field) {
        return ColumnName.of(parent.value() + "/" + field.value());
    }

    /// The columns actually written, one per leaf in schema order, with their dtypes.
    DType.Struct leafSchema() {
        return leafSchema;
    }

    /// The leaves that carry no zone map: those under a nullable struct.
    Set<ColumnName> unzoned() {
        return unzoned;
    }

    /// The top-level column a leaf belongs to, for attributing its bytes to that column.
    ColumnName owner(ColumnName leaf) {
        return owners.getOrDefault(leaf, leaf);
    }

    /// Rust 0.96's `normalize_field` (`layouts/struct_/normalize.rs`, vortex-data/vortex#11160):
    /// before a field of a struct is written on its own, the rows its struct hides lose their
    /// redundant validity. A nullable bool, primitive, decimal, utf8 or binary field holds its
    /// type's zero, valid, at every hidden row, unless it is an integer already null wherever it
    /// is hidden; a struct field passes the hiding down to its own fields and shows the rows its
    /// parent hides. Any other field is written as it is.
    ///
    /// @param dtype   the field's dtype
    /// @param data    the field's rows
    /// @param visible the rows the struct shows, not all `true`
    /// @return the field as Rust writes it
    static Object normalize(DType dtype, Object data, boolean[] visible) {
        if (dtype instanceof DType.Struct struct) {
            return normalizeStruct(struct, data, visible);
        }
        if (!dtype.nullable() || !(dtype instanceof DType.Bool || dtype instanceof DType.Primitive
                || dtype instanceof DType.Decimal || dtype instanceof DType.Utf8 || dtype instanceof DType.Binary)) {
            return data;
        }
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData(Object values1, boolean[] validity1)) {
            values = values1;
            validity = validity1;
        }
        if (dtype instanceof DType.Primitive p && p.ptype().isInteger() && validity != null
                && !validOutside(validity, visible)) {
            return data;
        }
        Object zeroed = zeroHidden(dtype, values, visible);
        if (validity == null) {
            // a field without a null is all valid, and Rust's zip of it with the non-null default
            // stays all valid: no validity child (#857)
            return zeroed;
        }
        boolean[] shown = new boolean[visible.length];
        for (int i = 0; i < visible.length; i++) {
            shown[i] = !visible[i] || validity[i];
        }
        return new NullableData(zeroed, shown);
    }

    private static Object normalizeStruct(DType.Struct struct, Object data, boolean[] visible) {
        StructData fields;
        boolean[] validity = null;
        if (data instanceof NullableData(Object values, boolean[] validity1)) {
            fields = (StructData) values;
            validity = validity1;
        } else {
            fields = (StructData) data;
        }
        boolean[] childVisible = new boolean[visible.length];
        int visibleCount = 0;
        int childVisibleCount = 0;
        for (int i = 0; i < visible.length; i++) {
            childVisible[i] = visible[i] && (validity == null || validity[i]);
            visibleCount += visible[i] ? 1 : 0;
            childVisibleCount += childVisible[i] ? 1 : 0;
        }
        List<Object> normalized = new ArrayList<>(fields.fieldArrays().size());
        for (int f = 0; f < fields.fieldArrays().size(); f++) {
            normalized.add(normalize(struct.fieldTypes().get(f), fields.fieldArrays().get(f), childVisible));
        }
        StructData out = new StructData(normalized);
        if (childVisibleCount == visibleCount) {
            return out;
        }
        boolean[] shown = new boolean[visible.length];
        if (childVisibleCount > 0) {
            for (int i = 0; i < visible.length; i++) {
                shown[i] = validity[i] || !visible[i];
            }
        }
        return new NullableData(out, shown);
    }

    /// Whether some valid row is hidden.
    private static boolean validOutside(boolean[] validity, boolean[] visible) {
        for (int i = 0; i < visible.length; i++) {
            if (validity[i] && !visible[i]) {
                return true;
            }
        }
        return false;
    }

    /// A copy of `values` holding the type's zero at every hidden row.
    private static Object zeroHidden(DType dtype, Object values, boolean[] visible) {
        int[] hidden = IntStream.range(0, visible.length).filter(i -> !visible[i]).toArray();
        return switch (values) {
            case boolean[] a -> {
                boolean[] out = a.clone();
                for (int i : hidden) {
                    out[i] = false;
                }
                yield out;
            }
            case byte[] a -> {
                byte[] out = a.clone();
                for (int i : hidden) {
                    out[i] = 0;
                }
                yield out;
            }
            case short[] a -> {
                short[] out = a.clone();
                for (int i : hidden) {
                    out[i] = 0;
                }
                yield out;
            }
            case int[] a -> {
                int[] out = a.clone();
                for (int i : hidden) {
                    out[i] = 0;
                }
                yield out;
            }
            case long[] a -> {
                long[] out = a.clone();
                for (int i : hidden) {
                    out[i] = 0;
                }
                yield out;
            }
            case float[] a -> {
                float[] out = a.clone();
                for (int i : hidden) {
                    out[i] = 0;
                }
                yield out;
            }
            case double[] a -> {
                double[] out = a.clone();
                for (int i : hidden) {
                    out[i] = 0;
                }
                yield out;
            }
            case Object[] a -> {
                Object zero = switch (a) {
                    case String[] _ -> "";
                    case byte[][] _ -> new byte[0];
                    default -> BigDecimal.ZERO.setScale(((DType.Decimal) dtype).scale());
                };
                Object[] out = a.clone();
                for (int i : hidden) {
                    out[i] = zero;
                }
                yield out;
            }
            default -> throw new IllegalStateException("not a leaf carrier: " + values.getClass());
        };
    }

    private void flatten(ColumnName column, ColumnName key, DType dtype, boolean zoned, List<ColumnName> names, List<DType> types) {
        if (!isLayoutStruct(dtype)) {
            names.add(key);
            owners.put(key, column);
            types.add(dtype);
            if (!zoned) {
                unzoned.add(key);
            }
            return;
        }
        DType.Struct struct = (DType.Struct) dtype;
        for (int i = 0; i < struct.fieldNames().size(); i++) {
            flatten(column, fieldKey(key, struct.fieldNames().get(i)), struct.fieldTypes().get(i),
                    zoned && !struct.nullable(), names, types);
        }
    }
}
