package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.error.VortexException;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.List;

/// Decoded struct array: one [Array] per field, keyed by position, and the struct's own validity.
///
/// As Rust's `StructArray`, a nullable struct keeps its validity on the struct, so a null struct
/// row is not mistaken for a struct whose fields are all null. Each field of a nullable struct is
/// also masked with the struct's validity, so a reader of one field sees the struct's nulls too.
///
/// Returned for every struct, one field or many, by
/// [io.github.dfa1.vortex.reader.decode.StructEncodingDecoder] and the struct layout decoder.
public final class StructArray implements Array {

    private final DType.Struct dtype;
    private final long length;
    private final List<Array> fields;
    private final BoolArray validity;

    /// Creates a struct array with no nulls of its own.
    ///
    /// @param dtype  struct dtype providing field names and types
    /// @param length number of rows (all field arrays must have the same length)
    /// @param fields per-field arrays in the same order as `dtype.fieldTypes()`
    public StructArray(DType.Struct dtype, long length, List<Array> fields) {
        this(dtype, length, fields, null);
    }

    /// Creates a struct array.
    ///
    /// @param dtype    struct dtype providing field names and types
    /// @param length   number of rows (all field arrays must have the same length)
    /// @param fields   per-field arrays in the same order as `dtype.fieldTypes()`
    /// @param validity the struct's own validity, or `null` when every row is valid
    public StructArray(DType.Struct dtype, long length, List<Array> fields, BoolArray validity) {
        this.dtype = dtype;
        this.length = length;
        this.fields = List.copyOf(fields);
        this.validity = validity;
    }

    /// Returns the struct's own validity, or `null` when every row is valid.
    ///
    /// @return the validity bitmap, or `null` when no struct row is null
    public BoolArray validity() {
        return validity;
    }

    /// Returns `true` if the struct at row `i` is not null.
    ///
    /// @param i zero-based row index
    /// @return `true` if the struct at `i` is valid
    public boolean isValid(long i) {
        return validity == null || validity.getBoolean(i);
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public DType dtype() {
        return dtype;
    }

    /// Returns the number of fields in this struct.
    ///
    /// @return the field count
    public int fieldCount() {
        return fields.size();
    }

    /// Returns the field array at the given positional index.
    ///
    /// @param i zero-based field index
    /// @return the field array at position `i`
    public Array field(int i) {
        return fields.get(i);
    }

    /// Returns the field array with the given name.
    ///
    /// @param name the field name to look up
    /// @return the field array with the given name
    public Array field(ColumnName name) {
        List<ColumnName> names = dtype.fieldNames();
        for (int i = 0; i < names.size(); i++) {
            if (names.get(i).equals(name)) {
                return fields.get(i);
            }
        }
        throw new VortexException("no field '" + name + "' in struct");
    }

    @Override
    public Array limited(long rows) {
        BoolArray limitedValidity = null;
        if (validity != null) {
            limitedValidity = new OffsetBoolArray(validity.dtype(), rows, validity, 0);
        }
        return new StructArray(dtype, rows, fields.stream().map(f -> Array.limited(f, rows)).toList(),
                limitedValidity);
    }

    /// Always throws: a struct has one segment per field, not a single primary
    /// segment. Materialize each [#field(int)] separately.
    ///
    /// @param arena unused
    /// @return never returns
    /// @throws VortexException always
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        throw new VortexException("StructArray has no primary segment");
    }
}
