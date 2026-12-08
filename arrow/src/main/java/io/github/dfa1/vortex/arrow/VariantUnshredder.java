package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.ListViewArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;
import io.github.dfa1.vortex.reader.array.VariantArray;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Folds a shredded variant's typed values back into Parquet Variant `value` binaries, as Rust
/// exports a shredded variant to Arrow: `vortex-parquet-variant` turns the logical shredded child
/// into Parquet's `typed_value` (`parquet_typed_value_from_logical_shredded`), then arrow-rs's
/// `unshred_variant` (parquet-variant-compute 60.2.0) writes each row. The bytes must be arrow-rs's
/// own, so its builder rules are kept:
///
/// - a row's own residual value is copied as it is, a field's or a list element's is rebuilt (its
///   objects re-laid out with fields sorted by name, the smallest offset and id widths);
/// - an object writes its shredded fields first, in their order, then its residual fields copied
///   as they are; its header lists the fields sorted by name;
/// - a missing value is `Variant::Null` for a row or a list element, and no field at all in an
///   object;
/// - a string of up to 63 bytes is a short string.
///
/// The Variant bytes come from the file: every count, offset and size is checked against the bytes
/// before it is used, and nesting stops at arrow-rs's 128 levels, so a malformed value throws
/// [VortexException]. Rust validates every value in full; this checks the structure it walks, so a
/// row residual copied as it is is checked down to its own size only.
///
/// ponytail: typed values of bool, the signed integers, floats, strings, binaries, objects and
/// lists; Rust also shreds decimals, dates, times, timestamps and uuids, add them when a file has
/// them.
final class VariantUnshredder {

    private static final int MAX_SHORT_STRING = 63;
    /// arrow-rs's `MAX_NESTING_DEPTH`.
    private static final int MAX_DEPTH = 128;
    private static final List<ColumnName> STORAGE_FIELDS = List.of(ColumnName.of("metadata"), ColumnName.of("value"));

    private VariantUnshredder() {
    }

    /// The `{metadata, value}` storage of `variant` with its shredded child folded into `value`.
    ///
    /// @param variant  the shredded variant
    /// @param storage  its unwrapped `{metadata, value}` core storage
    /// @param validity the variant's row validity, `null` when every row is valid
    /// @param n        the rows
    /// @param scratch  allocator for the rebuilt `value` binaries
    /// @return the storage with every valid row's whole value in `value`
    static StructArray unshred(VariantArray variant, StructArray storage, BoolArray validity, int n,
                               SegmentAllocator scratch) {
        VarBinArray metadata = binaries(storage.field(0), "metadata");
        Array value = storage.field(1);
        Array typed = variant.shredded();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        MemorySegment offsets = scratch.allocate((n + 1L) * Long.BYTES, Long.BYTES);
        Metadata cached = null;
        byte[] cachedBytes = null;
        for (int i = 0; i < n; i++) {
            offsets.setAtIndex(ValueLayout.JAVA_LONG, i, bytes.size());
            if (validity != null && !validity.getBoolean(i)) {
                continue;
            }
            byte[] metadataBytes = metadata.getBytes(i);
            if (!Arrays.equals(metadataBytes, cachedBytes)) {
                cached = Metadata.parse(metadataBytes);
                cachedBytes = metadataBytes;
            }
            new Out(cached, bytes).row(Mode.ROW, value, typed, i);
        }
        offsets.setAtIndex(ValueLayout.JAVA_LONG, n, bytes.size());
        byte[] all = bytes.toByteArray();
        MemorySegment data = scratch.allocate(Math.max(1, all.length));
        MemorySegment.copy(all, 0, data, ValueLayout.JAVA_BYTE, 0, all.length);
        Array values = new VarBinOffsetArray(value.dtype(), n, data, offsets, PType.I64);
        return new StructArray((DType.Struct) storage.dtype(), n, List.of(storage.field(0), values),
                storage.validity());
    }

    /// Where a value is written, which decides how a residual value and a missing one are kept.
    private enum Mode {
        /// A row: the residual copied as it is, a missing value `Variant::Null`.
        ROW,
        /// An object field: the residual rebuilt, a missing value no field.
        FIELD,
        /// A list element: the residual rebuilt, a missing value `Variant::Null`.
        ELEMENT
    }

    /// One value being written into `buffer`, against one row's metadata dictionary.
    private record Out(Metadata metadata, ByteArrayOutputStream buffer) {

        Out(Metadata metadata) {
            this(metadata, new ByteArrayOutputStream());
        }

        /// arrow-rs's `append_row`: the typed value when there is one, else the residual, else
        /// missing. Returns whether anything was written, which an object needs to skip a field.
        boolean row(Mode mode, Array value, Array typed, long i) {
            byte[] residual = null;
            if (value != null && valid(value, i)) {
                residual = binaries(value, "value").getBytes(i);
            }
            if (typed == null || !valid(typed, i)) {
                if (residual != null) {
                    if (mode == Mode.ROW) {
                        // append_variant_bytes: the value as it is, to its own size
                        buffer.write(residual, 0, size(residual, 0));
                    } else {
                        rebuild(residual, 0, metadata, buffer, 0);
                    }
                    return true;
                }
                if (mode == Mode.FIELD) {
                    return false;
                }
                buffer.write(0); // Variant::Null
                return true;
            }
            Array shredded = unwrap(typed);
            if (shredded instanceof StructArray object) {
                object(object, residual, i);
                return true;
            }
            if (residual != null) {
                throw new VortexException("invalid shredded variant: both value and typed_value hold row " + i);
            }
            if (shredded instanceof ListArray list) {
                list(list.elements(), NestedExporter.integerAt(list.offsets(), i),
                        NestedExporter.integerAt(list.offsets(), i + 1));
            } else if (shredded instanceof ListViewArray view) {
                // a filtered list keeps its rows' element ranges as a view
                long start = NestedExporter.integerAt(view.offsets(), i);
                list(view.elements(), start, start + NestedExporter.integerAt(view.sizes(), i));
            } else {
                primitive(shredded, i, buffer);
            }
            return true;
        }

        /// arrow-rs's `StructUnshredVariantBuilder`: the shredded fields, then the residual
        /// object's fields as they are.
        private void object(StructArray object, byte[] residual, long i) {
            DType.Struct dtype = (DType.Struct) object.dtype();
            ObjectBuilder builder = new ObjectBuilder(metadata);
            Set<String> shreddedNames = new HashSet<>();
            for (int f = 0; f < dtype.fieldNames().size(); f++) {
                String name = dtype.fieldNames().get(f).value();
                shreddedNames.add(name);
                Array field = object.field(f);
                Out out = new Out(metadata);
                boolean present;
                if (unwrap(field) instanceof VariantArray nested) {
                    // the field's shell: its residual and typed value, both hidden where the
                    // nested variant is null
                    present = valid(field, i) && out.row(Mode.FIELD, nestedValue(nested), nested.shredded(), i);
                } else {
                    present = out.row(Mode.FIELD, null, field, i);
                }
                if (present) {
                    builder.put(name, out.buffer.toByteArray());
                }
            }
            if (residual != null) {
                if (basicType(residual, 0) != 2) {
                    throw new VortexException("expected an object in the residual value of a shredded object, row " + i);
                }
                for (Field field : fields(residual, 0, metadata)) {
                    if (shreddedNames.contains(field.name())) {
                        throw new VortexException("field '" + field.name() + "' appears in both typed_value and value");
                    }
                    builder.put(field.name(), Arrays.copyOfRange(residual, field.start(), field.end()));
                }
            }
            builder.finish(buffer);
        }

        /// arrow-rs's `ListUnshredVariantBuilder`: elements `start..end`, each written as a list
        /// element.
        private void list(Array elements, long start, long end) {
            if (start < 0 || end < start || end > elements.length()) {
                throw new VortexException("shredded list elements [" + start + ", " + end + ") are outside its "
                        + elements.length() + " elements");
            }
            List<byte[]> values = new ArrayList<>();
            boolean variants = unwrap(elements) instanceof VariantArray;
            for (long e = start; e < end; e++) {
                Out out = new Out(metadata);
                if (variants && unwrap(elements) instanceof VariantArray nested && valid(elements, e)) {
                    out.row(Mode.ELEMENT, nestedValue(nested), nested.shredded(), e);
                } else if (variants) {
                    out.row(Mode.ELEMENT, null, null, e);
                } else {
                    out.row(Mode.ELEMENT, null, elements, e);
                }
                values.add(out.buffer.toByteArray());
            }
            writeList(values, buffer);
        }
    }

    /// The residual `value` of a nested variant's storage, which must be the `{metadata, value}`
    /// struct the export reads at the top level.
    private static Array nestedValue(VariantArray nested) {
        Array core = MaskedArray.innerOrSelf(nested.coreStorage());
        if (!(core instanceof StructArray struct)
                || !((DType.Struct) struct.dtype()).fieldNames().equals(STORAGE_FIELDS)) {
            throw new IllegalArgumentException("no Arrow export yet for a nested variant whose Parquet storage carries "
                    + core.dtype());
        }
        return struct.field(1);
    }

    private static VarBinArray binaries(Array array, String what) {
        if (!(MaskedArray.innerOrSelf(array) instanceof VarBinArray binaries)) {
            throw new VortexException("variant " + what + " is not binary: " + array.dtype());
        }
        return binaries;
    }

    /// arrow-rs's `append_value` for a typed leaf.
    private static void primitive(Array typed, long i, ByteArrayOutputStream out) {
        DType dtype = typed.dtype();
        switch (typed) {
            case BoolArray b -> out.write(b.getBoolean(i) ? 0x04 : 0x08);
            case ByteArray b when dtype instanceof DType.Primitive p && p.ptype() == PType.I8 -> {
                out.write(3 << 2);
                out.write(b.getByte(i));
            }
            case ShortArray s when dtype instanceof DType.Primitive p && p.ptype() == PType.I16 ->
                    write(out, little(out, 4 << 2, Short.BYTES).putShort(s.getShort(i)));
            case IntArray a when dtype instanceof DType.Primitive p && p.ptype() == PType.I32 ->
                    write(out, little(out, 5 << 2, Integer.BYTES).putInt(a.getInt(i)));
            case LongArray a when dtype instanceof DType.Primitive p && p.ptype() == PType.I64 ->
                    write(out, little(out, 6 << 2, Long.BYTES).putLong(a.getLong(i)));
            case FloatArray f -> write(out, little(out, 14 << 2, Float.BYTES).putFloat(f.getFloat(i)));
            case DoubleArray d -> write(out, little(out, 7 << 2, Double.BYTES).putDouble(d.getDouble(i)));
            case VarBinArray s when dtype instanceof DType.Utf8 -> {
                byte[] value = s.getBytes(i);
                if (value.length <= MAX_SHORT_STRING) {
                    out.write(value.length << 2 | 1);
                } else {
                    write(out, little(out, 16 << 2, Integer.BYTES).putInt(value.length));
                }
                out.writeBytes(value);
            }
            case VarBinArray b -> {
                byte[] value = b.getBytes(i);
                write(out, little(out, 15 << 2, Integer.BYTES).putInt(value.length));
                out.writeBytes(value);
            }
            default -> throw new IllegalArgumentException(
                    "no Arrow export yet for a shredded variant whose typed value is " + dtype);
        }
    }

    /// Writes a primitive header and returns a little-endian buffer for its `width` value bytes.
    private static ByteBuffer little(ByteArrayOutputStream out, int header, int width) {
        out.write(header);
        return ByteBuffer.allocate(width).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void write(ByteArrayOutputStream out, ByteBuffer value) {
        out.writeBytes(value.array());
    }

    /// Whether row `i` is valid through every mask, struct validity and variant storage on the way.
    private static boolean valid(Array array, long i) {
        Array a = array;
        while (true) {
            switch (a) {
                case MaskedArray m -> {
                    if (!m.isValid(i)) {
                        return false;
                    }
                    a = m.inner();
                }
                case VariantArray v -> a = v.coreStorage();
                case StructArray s -> {
                    return s.validity() == null || s.validity().getBoolean(i);
                }
                default -> {
                    return true;
                }
            }
        }
    }

    private static Array unwrap(Array array) {
        Array a = array;
        while (a instanceof MaskedArray m) {
            a = m.inner();
        }
        return a;
    }

    // ---- the Parquet Variant binary layout; every read below is bounds-checked ----

    /// arrow-rs's `append_variant` on an encoded value: primitives and short strings as they are,
    /// objects and arrays rebuilt with arrow-rs's layout, each field re-resolved by name.
    private static void rebuild(byte[] value, int at, Metadata metadata, ByteArrayOutputStream out, int depth) {
        if (depth > MAX_DEPTH) {
            throw new VortexException("Variant value nested deeper than " + MAX_DEPTH + " levels");
        }
        int basic = basicType(value, at);
        if (basic == 2) {
            ObjectBuilder builder = new ObjectBuilder(metadata);
            for (Field field : fields(value, at, metadata)) {
                ByteArrayOutputStream child = new ByteArrayOutputStream();
                rebuild(value, field.start(), metadata, child, depth + 1);
                builder.put(field.name(), child.toByteArray());
            }
            builder.finish(out);
        } else if (basic == 3) {
            List<byte[]> elements = new ArrayList<>();
            for (int[] element : elements(value, at)) {
                ByteArrayOutputStream child = new ByteArrayOutputStream();
                rebuild(value, element[0], metadata, child, depth + 1);
                elements.add(child.toByteArray());
            }
            writeList(elements, out);
        } else {
            out.write(value, at, size(value, at));
        }
    }

    private static int basicType(byte[] value, int at) {
        if (at < 0 || at >= value.length) {
            throw new VortexException("Variant value truncated at byte " + at);
        }
        return value[at] & 0x3;
    }

    /// One field of an encoded object: its id, name and value range.
    private record Field(int id, String name, int start, int end) {
    }

    /// The fields of the object at `at`, after [#size] has checked it lies within the bytes, so its
    /// count is bounded by them.
    private static List<Field> fields(byte[] value, int at, Metadata metadata) {
        int end = at + size(value, at);
        int header = (value[at] & 0xFF) >>> 2;
        int offsetSize = (header & 0x3) + 1;
        int idSize = ((header >>> 2) & 0x3) + 1;
        boolean large = ((header >>> 4) & 0x1) == 1;
        int count = (int) read(value, at + 1, large ? 4 : 1);
        int ids = at + 1 + (large ? 4 : 1);
        int offsets = ids + count * idSize;
        int data = offsets + (count + 1) * offsetSize;
        List<Field> out = new ArrayList<>(count);
        for (int f = 0; f < count; f++) {
            int id = (int) read(value, ids + f * idSize, idSize);
            long start = data + read(value, offsets + f * offsetSize, offsetSize);
            if (start >= end) {
                throw new VortexException("Variant object field " + f + " starts past its object");
            }
            int fieldEnd = (int) start + size(value, (int) start);
            if (fieldEnd > end) {
                throw new VortexException("Variant object field " + f + " runs past its object");
            }
            out.add(new Field(id, metadata.name(id), (int) start, fieldEnd));
        }
        return out;
    }

    /// The `[start, end)` of each element of the array at `at`, after [#size] has checked it.
    private static List<int[]> elements(byte[] value, int at) {
        int end = at + size(value, at);
        int header = (value[at] & 0xFF) >>> 2;
        int offsetSize = (header & 0x3) + 1;
        boolean large = ((header >>> 2) & 0x1) == 1;
        int count = (int) read(value, at + 1, large ? 4 : 1);
        int offsets = at + 1 + (large ? 4 : 1);
        int data = offsets + (count + 1) * offsetSize;
        List<int[]> out = new ArrayList<>(count);
        for (int e = 0; e < count; e++) {
            long start = data + read(value, offsets + e * offsetSize, offsetSize);
            long stop = data + read(value, offsets + (e + 1) * offsetSize, offsetSize);
            if (start > stop || start >= end || stop > end) {
                throw new VortexException("Variant array element " + e + " is outside its array");
            }
            out.add(new int[]{(int) start, (int) stop});
        }
        return out;
    }

    /// The byte size of the encoded value at `at`, checked to lie within `value`.
    private static int size(byte[] value, int at) {
        int basic = basicType(value, at);
        int type = (value[at] & 0xFF) >>> 2;
        long size = switch (basic) {
            case 0 -> 1 + switch (type) {
                case 0, 1, 2 -> 0L;
                case 3 -> 1L;
                case 4 -> 2L;
                case 5, 11, 14 -> 4L;
                case 6, 7, 12, 13, 17, 18, 19 -> 8L;
                case 8 -> 5L;
                case 9 -> 9L;
                case 10 -> 17L;
                case 20 -> 16L;
                case 15, 16 -> 4 + read(value, at + 1, 4);
                default -> throw new VortexException("unknown Variant primitive type " + type);
            };
            case 1 -> 1L + type;
            case 2 -> {
                int offsetSize = (type & 0x3) + 1;
                int idSize = ((type >>> 2) & 0x3) + 1;
                boolean large = ((type >>> 4) & 0x1) == 1;
                long count = read(value, at + 1, large ? 4 : 1);
                long header = 1L + (large ? 4 : 1) + count * idSize + (count + 1) * offsetSize;
                requireWithin(value, at, header);
                yield header + read(value, (int) (at + header - offsetSize), offsetSize);
            }
            default -> {
                int offsetSize = (type & 0x3) + 1;
                boolean large = ((type >>> 2) & 0x1) == 1;
                long count = read(value, at + 1, large ? 4 : 1);
                long header = 1L + (large ? 4 : 1) + (count + 1) * offsetSize;
                requireWithin(value, at, header);
                yield header + read(value, (int) (at + header - offsetSize), offsetSize);
            }
        };
        requireWithin(value, at, size);
        return (int) size;
    }

    private static void requireWithin(byte[] value, int at, long size) {
        if (size < 1 || size > value.length - (long) at) {
            throw new VortexException("Variant value at byte " + at + " claims " + size + " bytes, past its "
                    + value.length);
        }
    }

    private static long read(byte[] bytes, int at, int width) {
        if (at < 0 || at > bytes.length - width) {
            throw new VortexException("Variant value truncated at byte " + at);
        }
        long out = 0;
        for (int b = 0; b < width; b++) {
            out |= (bytes[at + b] & 0xFFL) << (8 * b);
        }
        return out;
    }

    private static void writeInt(ByteArrayOutputStream out, long value, int width) {
        for (int b = 0; b < width; b++) {
            out.write((int) (value >>> (8 * b)) & 0xFF);
        }
    }

    /// arrow-rs's `int_size`: the fewest bytes, of 1 to 4, that hold `value`.
    private static int intSize(long value) {
        if (value <= 0xFF) {
            return 1;
        }
        if (value <= 0xFFFF) {
            return 2;
        }
        return value <= 0xFF_FFFF ? 3 : 4;
    }

    /// arrow-rs's `ListBuilder::finish`.
    private static void writeList(List<byte[]> elements, ByteArrayOutputStream out) {
        int dataSize = elements.stream().mapToInt(e -> e.length).sum();
        boolean large = elements.size() > 0xFF;
        int offsetSize = intSize(dataSize);
        out.write((large ? 1 : 0) << 4 | (offsetSize - 1) << 2 | 3);
        writeInt(out, elements.size(), large ? 4 : 1);
        int offset = 0;
        for (byte[] element : elements) {
            writeInt(out, offset, offsetSize);
            offset += element.length;
        }
        writeInt(out, dataSize, offsetSize);
        elements.forEach(out::writeBytes);
    }

    /// arrow-rs's `ObjectBuilder`: field values in insertion order, the header's ids and offsets
    /// sorted by field name.
    private static final class ObjectBuilder {

        private final Metadata metadata;
        /// field id → its value, in insertion order; a repeated id keeps its first position
        private final Map<Integer, byte[]> fields = new LinkedHashMap<>();

        ObjectBuilder(Metadata metadata) {
            this.metadata = metadata;
        }

        /// arrow-rs resolves a field by name, to the first id the dictionary holds it under.
        void put(String name, byte[] value) {
            fields.put(metadata.id(name), value);
        }

        void finish(ByteArrayOutputStream out) {
            List<Integer> ids = new ArrayList<>(fields.keySet());
            Map<Integer, Integer> offsets = new HashMap<>();
            int dataSize = 0;
            for (Map.Entry<Integer, byte[]> field : fields.entrySet()) {
                offsets.put(field.getKey(), dataSize);
                dataSize += field.getValue().length;
            }
            // Rust's str ordering, which is UTF-8 byte order
            ids.sort((a, b) -> Arrays.compareUnsigned(metadata.key(a), metadata.key(b)));
            int maxId = ids.stream().mapToInt(Integer::intValue).max().orElse(0);
            int idSize = intSize(maxId);
            int offsetSize = intSize(dataSize);
            boolean large = ids.size() > 0xFF;
            out.write((large ? 1 : 0) << 6 | (idSize - 1) << 4 | (offsetSize - 1) << 2 | 2);
            writeInt(out, ids.size(), large ? 4 : 1);
            for (int id : ids) {
                writeInt(out, id, idSize);
            }
            for (int id : ids) {
                writeInt(out, offsets.get(id), offsetSize);
            }
            writeInt(out, dataSize, offsetSize);
            fields.values().forEach(out::writeBytes);
        }
    }

    /// A Parquet Variant metadata dictionary, checked as arrow-rs's `VariantMetadata::try_new`
    /// checks it: version 1, every key in bounds and UTF-8.
    private record Metadata(List<String> names, List<byte[]> keys, Map<String, Integer> ids) {

        static Metadata parse(byte[] bytes) {
            if (bytes.length < 1 || (bytes[0] & 0x0F) != 1) {
                throw new VortexException("Variant metadata is not version 1");
            }
            int offsetSize = ((bytes[0] & 0xFF) >>> 6) + 1;
            long count = read(bytes, 1, offsetSize);
            long data = 1L + offsetSize + (count + 1) * offsetSize;
            if (data > bytes.length) {
                throw new VortexException("Variant metadata claims " + count + " keys, past its " + bytes.length
                        + " bytes");
            }
            int offsets = 1 + offsetSize;
            var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            List<String> names = new ArrayList<>((int) count);
            List<byte[]> keys = new ArrayList<>((int) count);
            Map<String, Integer> ids = new HashMap<>();
            for (int k = 0; k < count; k++) {
                long start = data + read(bytes, offsets + k * offsetSize, offsetSize);
                long end = data + read(bytes, offsets + (k + 1) * offsetSize, offsetSize);
                if (start > end || end > bytes.length) {
                    throw new VortexException("Variant metadata key " + k + " is outside its bytes");
                }
                byte[] key = Arrays.copyOfRange(bytes, (int) start, (int) end);
                String name;
                try {
                    name = decoder.reset().decode(ByteBuffer.wrap(key)).toString();
                } catch (CharacterCodingException e) {
                    throw new VortexException("Variant metadata key " + k + " is not UTF-8", e);
                }
                names.add(name);
                keys.add(key);
                ids.putIfAbsent(name, k);
            }
            return new Metadata(names, keys, ids);
        }

        String name(int id) {
            check(id);
            return names.get(id);
        }

        byte[] key(int id) {
            check(id);
            return keys.get(id);
        }

        private void check(int id) {
            if (id < 0 || id >= names.size()) {
                throw new VortexException("Variant field id " + id + " is outside its " + names.size() + " keys");
            }
        }

        int id(String name) {
            Integer id = ids.get(name);
            if (id == null) {
                throw new VortexException("Variant field '" + name + "' is not in the metadata dictionary");
            }
            return id;
        }
    }
}
