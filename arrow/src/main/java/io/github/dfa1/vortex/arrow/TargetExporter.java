package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.DictByteArray;
import io.github.dfa1.vortex.reader.array.DictDoubleArray;
import io.github.dfa1.vortex.reader.array.DictFloat16Array;
import io.github.dfa1.vortex.reader.array.DictFloatArray;
import io.github.dfa1.vortex.reader.array.DictIntArray;
import io.github.dfa1.vortex.reader.array.DictLongArray;
import io.github.dfa1.vortex.reader.array.DictShortArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.OffsetByteArray;
import io.github.dfa1.vortex.reader.array.OffsetDoubleArray;
import io.github.dfa1.vortex.reader.array.OffsetFloat16Array;
import io.github.dfa1.vortex.reader.array.OffsetFloatArray;
import io.github.dfa1.vortex.reader.array.OffsetIntArray;
import io.github.dfa1.vortex.reader.array.OffsetLongArray;
import io.github.dfa1.vortex.reader.array.OffsetShortArray;
import io.github.dfa1.vortex.reader.array.VarBinDictArray;
import io.github.dfa1.vortex.reader.array.VarBinSlicedArray;
import io.github.dfa1.vortex.reader.decode.SegmentBroadcast;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryEncoder;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Exports a column to an Arrow field the caller chooses, as Rust's `execute_arrow` does with a
/// target field (`vortex-arrow/src/executor`, 0.96.0).
///
/// The target is checked against the column's dtype first, then [ColumnExporter] writes the
/// target's layout straight from the Vortex buffers, with no default export in between. A
/// dictionary target over a Vortex dictionary hands over its codes and values; any other column is
/// hashed into a dictionary.
final class TargetExporter {

    private static final String EXTENSION_NAME = "ARROW:extension:name";

    private TargetExporter() {
    }

    /// Exports `array`, a column of `dtype`, as a vector of `target`; a dictionary target's values
    /// go into `dictionaries` under the target's dictionary id, replacing and closing any there.
    ///
    /// @throws IllegalArgumentException if `target` does not describe `dtype`, or names a
    ///                                  conversion with no export yet
    static FieldVector export(Field target, DType dtype, Array array, BufferAllocator allocator,
                              SegmentAllocator scratch, DictionaryProvider.MapDictionaryProvider dictionaries) {
        if (target.getDictionary() == null) {
            requireExportable(dtype, target);
            return ColumnExporter.export(target, array, allocator, scratch);
        }
        Field values = new Field(target.getName(), new FieldType(target.isNullable(), target.getType(), null,
                target.getMetadata()), target.getChildren());
        requireExportable(dtype, values);
        MaskedArray.Unwrapped parts = MaskedArray.unwrap(array);
        Dict dict = dict(parts.inner(), scratch);
        if (dict != null) {
            FieldVector indices = indices(target, Math.toIntExact(array.length()), parts, dict, allocator, scratch);
            if (indices != null) {
                try {
                    put(dictionaries, new Dictionary(ColumnExporter.export(values, dict.values(), allocator, scratch),
                            target.getDictionary()));
                } catch (RuntimeException e) {
                    indices.close();
                    throw e;
                }
                return indices;
            }
        }
        return hash(ColumnExporter.export(values, array, allocator, scratch), target, dictionaries);
    }

    /// Rust's export checks: a target the column's type can be exported to. Strings and binaries
    /// go to any offset or view layout of either, lists to any list or list view, containers child
    /// by child (by position, named as the target's). An extension exports to a field that imports
    /// back as it (Rust's `ensure_field_keeps_extension`), or to its storage under a field naming its
    /// Vortex id (`execute_arrow_ext_storage`). Anything else exports to its default type only.
    ///
    /// ponytail: no primitive, decimal or temporal casts and no dictionary below the top level, which
    /// Rust also exports; add them when a consumer asks for one.
    private static void requireExportable(DType dtype, Field target) {
        if (target.getDictionary() != null) {
            throw new IllegalArgumentException("no Arrow export yet for a dictionary field below the top level: " + target);
        }
        ArrowType type = target.getType();
        List<Field> children = target.getChildren();
        switch (dtype) {
            case DType.Extension e -> {
                requireDescribes(e, target);
                ArrowType natural = ArrowExport.field(target.getName(), e).getType();
                boolean leaf = natural.equals(type) && children.isEmpty()
                        && !e.extensionId().id().equals(target.getMetadata().get(EXTENSION_NAME));
                // an arrow.uuid field whose Arrow Java type did not register as UuidType
                boolean uuidBytes = ExtensionId.VORTEX_UUID.equals(e.extensionId())
                        && type.equals(new ArrowType.FixedSizeBinary(16));
                if (!leaf && !uuidBytes) {
                    requireExportable(e.storageDType(), target);
                }
            }
            case DType.Utf8 _, DType.Binary _ -> require(dtype, target, type instanceof ArrowType.Utf8
                    || type instanceof ArrowType.LargeUtf8 || type instanceof ArrowType.Binary
                    || type instanceof ArrowType.LargeBinary || type.equals(defaultType(dtype)));
            case DType.List l -> {
                require(dtype, target, (type instanceof ArrowType.List || type instanceof ArrowType.LargeList
                        || type instanceof ArrowType.ListView || type instanceof ArrowType.LargeListView)
                        && children.size() == 1);
                requireExportable(l.elementType(), children.getFirst());
            }
            case DType.FixedSizeList l -> {
                require(dtype, target, type instanceof ArrowType.FixedSizeList f && f.getListSize() == l.fixedSize()
                        && children.size() == 1);
                requireExportable(l.elementType(), children.getFirst());
            }
            case DType.Struct s -> {
                require(dtype, target, type instanceof ArrowType.Struct && children.size() == s.fieldTypes().size());
                for (int i = 0; i < children.size(); i++) {
                    requireExportable(s.fieldTypes().get(i), children.get(i));
                }
            }
            case DType.Map m -> {
                require(dtype, target, type instanceof ArrowType.Map && children.size() == 1
                        && children.getFirst().getChildren().size() == 2);
                requireExportable(m.keyType(), children.getFirst().getChildren().get(0));
                requireExportable(m.valueType(), children.getFirst().getChildren().get(1));
            }
            default -> require(dtype, target, sameShape(ArrowExport.field(target.getName(), dtype), target));
        }
    }

    private static ArrowType defaultType(DType dtype) {
        return ArrowExport.field("", dtype).getType();
    }

    /// The same Arrow types all the way down, whatever the names.
    private static boolean sameShape(Field expected, Field actual) {
        if (!expected.getType().equals(actual.getType())
                || expected.getChildren().size() != actual.getChildren().size()) {
            return false;
        }
        for (int i = 0; i < expected.getChildren().size(); i++) {
            if (!sameShape(expected.getChildren().get(i), actual.getChildren().get(i))) {
                return false;
            }
        }
        return true;
    }

    private static void require(DType dtype, Field target, boolean exportable) {
        if (!exportable) {
            throw new IllegalArgumentException("no Arrow export of " + dtype + " to " + target + " yet");
        }
    }

    /// Rust's `ensure_field_keeps_extension`: an extension column exports only to a field that
    /// imports back as the same extension type, whatever the nullability.
    private static void requireDescribes(DType.Extension dtype, Field target) {
        DType described;
        try {
            described = ArrowImport.dtype(target, null);
        } catch (RuntimeException e) {
            described = null;
        }
        if (described == null || !described.withNullable(dtype.nullable()).equals(dtype)) {
            throw new IllegalArgumentException("cannot export " + dtype + " to Arrow field " + target
                    + ", which does not describe it; export to ArrowExport.field to keep the type, or to the"
                    + " storage field naming " + dtype.extensionId() + " to export the storage");
        }
    }

    /// A Vortex dictionary's values and codes, the codes as a segment of `ptype`.
    private record Dict(Array values, MemorySegment codes, PType ptype) {
    }

    private static Dict dict(Array array, SegmentAllocator scratch) {
        return switch (array) {
            // a chunk cut from a longer dictionary column, as the scan's repartitioning cuts them
            case VarBinSlicedArray s -> sliced(dict(s.inner(), scratch), s.offset());
            case OffsetByteArray o -> sliced(dict(o.inner(), scratch), o.offset());
            case OffsetShortArray o -> sliced(dict(o.inner(), scratch), o.offset());
            case OffsetIntArray o -> sliced(dict(o.inner(), scratch), o.offset());
            case OffsetLongArray o -> sliced(dict(o.inner(), scratch), o.offset());
            case OffsetFloat16Array o -> sliced(dict(o.inner(), scratch), o.offset());
            case OffsetFloatArray o -> sliced(dict(o.inner(), scratch), o.offset());
            case OffsetDoubleArray o -> sliced(dict(o.inner(), scratch), o.offset());
            case VarBinDictArray d -> new Dict(d.values(), d.dictCodesSegs(), d.dictCodesPType());
            case DictByteArray d -> dict(d.values(), d.codes(), scratch);
            case DictShortArray d -> dict(d.values(), d.codes(), scratch);
            case DictIntArray d -> dict(d.values(), d.codes(), scratch);
            case DictLongArray d -> dict(d.values(), d.codes(), scratch);
            case DictFloat16Array d -> dict(d.values(), d.codes(), scratch);
            case DictFloatArray d -> dict(d.values(), d.codes(), scratch);
            case DictDoubleArray d -> dict(d.values(), d.codes(), scratch);
            default -> null;
        };
    }

    /// The codes of a dictionary's rows from `offset` on.
    private static Dict sliced(Dict dict, long offset) {
        if (dict == null) {
            return null;
        }
        long from = offset * dict.ptype().byteSize();
        if (offset < 0 || from > dict.codes().byteSize()) {
            throw new VortexException("a slice at row " + offset + " is past the dictionary's codes");
        }
        return new Dict(dict.values(), dict.codes().asSlice(from), dict.ptype());
    }

    private static Dict dict(Array values, Array codes, SegmentAllocator scratch) {
        return new Dict(values, codes.materialize(scratch), ((DType.Primitive) codes.dtype()).ptype());
    }

    /// Rust's `to_dictionary` for a single dictionary: its codes as the index vector. Returns `null`
    /// when a code does not fit the index type, for the caller to hash the rows instead, as Rust's
    /// checked cast does.
    ///
    /// Every loop below has one shape for its whole run (the code and index types are picked before
    /// it), so none branches per row: the codes are widened to longs once, their range checked in
    /// one pass, then copied as they are when they are as wide as the index, else narrowed.
    private static FieldVector indices(Field target, int n, MaskedArray.Unwrapped parts, Dict dict,
                                       BufferAllocator allocator, SegmentAllocator scratch) {
        DictionaryEncoding encoding = target.getDictionary();
        ArrowType.Int index = encoding.getIndexType();
        int width = index.getBitWidth() / Byte.SIZE;
        MemorySegment codes = dict.codes();
        long codeBytes = (long) n * dict.ptype().byteSize();
        if (codes.byteSize() < codeBytes) {
            // constant codes decode to one element the accessors broadcast; any other short buffer
            // is malformed, and broadcastCopy says so
            MemorySegment full = scratch.allocate(codeBytes);
            SegmentBroadcast.broadcastCopy(codes, full, n, dict.ptype().byteSize());
            codes = full;
        }
        MemorySegment wide = scratch.allocate((long) n * Long.BYTES, Long.BYTES);
        widen(codes, dict.ptype(), wide, n);
        long min = 0;
        long max = -1;
        for (int i = 0; i < n; i++) {
            long code = wide.getAtIndex(ValueLayout.JAVA_LONG, i);
            min = Math.min(min, code);
            max = Math.max(max, code);
        }
        long entries = dict.values().length();
        if (min < 0 || max >= entries) {
            throw new VortexException("a dictionary code is outside its " + entries + " values");
        }
        if (max > maxIndex(index)) {
            return null;
        }
        long bytes = (long) n * width;
        try (ArrowBuf validity = allocator.buffer(ColumnExporter.validityBytes(n));
             ArrowBuf data = allocator.buffer(bytes)) {
            ColumnExporter.validity(parts.validity(), validity, n, scratch);
            MemorySegment out = ColumnExporter.segment(data, bytes);
            if (dict.ptype().byteSize() == width) {
                // in range, so the bits are the same read signed or unsigned
                MemorySegment.copy(codes, 0, out, 0, bytes);
            } else {
                narrow(wide, out, width, n);
            }
            FieldVector vector = new FieldType(target.isNullable(), index, encoding)
                    .createNewSingleVector(target.getName(), allocator, null);
            vector.loadFieldBuffers(new ArrowFieldNode(n, BitVectorHelper.getNullCount(validity, n)),
                    List.of(validity, data));
            return vector;
        }
    }

    private static long maxIndex(ArrowType.Int index) {
        int bits = index.getBitWidth();
        if (bits == Long.SIZE) {
            return Long.MAX_VALUE;
        }
        return (1L << (bits - (index.getIsSigned() ? 1 : 0))) - 1;
    }

    /// The first `n` codes of `ptype` as longs; a U64 past `Long.MAX_VALUE` comes out negative, which
    /// the range check rejects.
    private static void widen(MemorySegment codes, PType ptype, MemorySegment wide, int n) {
        switch (ptype) {
            case I8 -> {
                for (int i = 0; i < n; i++) {
                    wide.setAtIndex(ValueLayout.JAVA_LONG, i, codes.get(ValueLayout.JAVA_BYTE, i));
                }
            }
            case U8 -> {
                for (int i = 0; i < n; i++) {
                    wide.setAtIndex(ValueLayout.JAVA_LONG, i, codes.get(ValueLayout.JAVA_BYTE, i) & 0xFFL);
                }
            }
            case I16 -> {
                for (int i = 0; i < n; i++) {
                    wide.setAtIndex(ValueLayout.JAVA_LONG, i, codes.getAtIndex(VortexFormat.LE_SHORT, i));
                }
            }
            case U16 -> {
                for (int i = 0; i < n; i++) {
                    wide.setAtIndex(ValueLayout.JAVA_LONG, i, codes.getAtIndex(VortexFormat.LE_SHORT, i) & 0xFFFFL);
                }
            }
            case I32 -> {
                for (int i = 0; i < n; i++) {
                    wide.setAtIndex(ValueLayout.JAVA_LONG, i, codes.getAtIndex(VortexFormat.LE_INT, i));
                }
            }
            case U32 -> {
                for (int i = 0; i < n; i++) {
                    wide.setAtIndex(ValueLayout.JAVA_LONG, i, codes.getAtIndex(VortexFormat.LE_INT, i) & 0xFFFF_FFFFL);
                }
            }
            case I64, U64 -> MemorySegment.copy(codes, VortexFormat.LE_LONG, 0, wide, ValueLayout.JAVA_LONG, 0, n);
            default -> throw new VortexException("dictionary codes must be integers, got " + ptype);
        }
    }

    /// The longs of `wide`, all in the index type's range, as `width`-byte little-endian integers.
    private static void narrow(MemorySegment wide, MemorySegment out, int width, int n) {
        switch (width) {
            case 1 -> {
                for (int i = 0; i < n; i++) {
                    out.set(ValueLayout.JAVA_BYTE, i, (byte) wide.getAtIndex(ValueLayout.JAVA_LONG, i));
                }
            }
            case 2 -> {
                for (int i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_SHORT, i, (short) wide.getAtIndex(ValueLayout.JAVA_LONG, i));
                }
            }
            case 4 -> {
                for (int i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_INT, i, (int) wide.getAtIndex(ValueLayout.JAVA_LONG, i));
                }
            }
            default -> MemorySegment.copy(wide, ValueLayout.JAVA_LONG, 0, out, VortexFormat.LE_LONG, 0, n);
        }
    }

    /// Rust's `decode_to_dictionary`: the distinct valid values of `values`, in first-seen order, as
    /// the dictionary, and each row's index into it.
    private static FieldVector hash(FieldVector values, Field target, DictionaryProvider.MapDictionaryProvider dictionaries) {
        try (values) {
            DictionaryEncoding encoding = target.getDictionary();
            FieldVector pool = values.getField().createVector(values.getAllocator());
            try {
                Map<Object, Integer> seen = new HashMap<>();
                for (int i = 0; i < values.getValueCount(); i++) {
                    if (!values.isNull(i)) {
                        int row = i;
                        seen.computeIfAbsent(key(values.getObject(i)), _ -> {
                            int at = seen.size();
                            pool.copyFromSafe(row, at, values);
                            return at;
                        });
                    }
                }
                pool.setValueCount(seen.size());
                if (seen.size() - 1L > maxIndex(encoding.getIndexType())) {
                    throw new IllegalArgumentException("a dictionary of " + seen.size() + " values does not fit the "
                            + encoding.getIndexType() + " indices of " + target);
                }
                Dictionary dictionary = new Dictionary(pool, encoding);
                FieldVector indices = (FieldVector) DictionaryEncoder.encode(values, dictionary);
                put(dictionaries, dictionary);
                return indices;
            } catch (RuntimeException e) {
                pool.close();
                throw e;
            }
        }
    }

    /// A value as a hash key that is equal exactly when Arrow's `DictionaryEncoder` finds it equal:
    /// binaries by content, which a `byte[]` does not compare by, and floats by their bits, where
    /// `Double.equals` folds every NaN into one.
    private static Object key(Object value) {
        return switch (value) {
            case byte[] bytes -> ByteBuffer.wrap(bytes);
            case Double d -> Double.doubleToRawLongBits(d);
            case Float f -> Float.floatToRawIntBits(f);
            default -> value;
        };
    }

    private static void put(DictionaryProvider.MapDictionaryProvider dictionaries, Dictionary dictionary) {
        Dictionary previous = dictionaries.lookup(dictionary.getEncoding().getId());
        if (previous != null) {
            previous.getVector().close();
        }
        dictionaries.put(dictionary);
    }
}
