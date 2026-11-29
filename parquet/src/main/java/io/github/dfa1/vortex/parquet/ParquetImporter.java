package io.github.dfa1.vortex.parquet;

import dev.hardwood.InputFile;
import dev.hardwood.metadata.LogicalType;
import dev.hardwood.metadata.PhysicalType;
import dev.hardwood.metadata.RepetitionType;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.reader.RowReader;
import dev.hardwood.schema.ColumnProjection;
import dev.hardwood.schema.ColumnSchema;
import dev.hardwood.schema.FileSchema;
import dev.hardwood.schema.SchemaNode;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.encode.DateTimePartsData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimestampDtype;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteSummary;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/// Reads a Parquet file and writes a Vortex file.
///
/// Supports flat schemas and nested LIST / STRUCT columns (recursively composable, e.g.
/// `LIST<STRUCT<...>>`); `MAP` and `VARIANT` groups are not yet supported. Nullable columns
/// (OPTIONAL repetition) at any nesting level — leaf, struct field, or list/list-element — carry
/// real null tracking through to the written file, distinguishing a null value from a
/// zero/empty/absent one.
///
/// Supported Parquet physical types:
/// - BOOLEAN → Bool
/// - INT32 (no annotation / IntType 8/16/32, signed or unsigned) → I8/U8/I16/U16/I32/U32
/// - INT64 (no annotation / IntType 64, signed or unsigned) → I64/U64
/// - FLOAT → F32
/// - DOUBLE → F64
/// - FIXED_LEN_BYTE_ARRAY(2) annotated FLOAT16 → F16
/// - BYTE_ARRAY annotated STRING, ENUM, or JSON → Utf8
/// - BYTE_ARRAY with no logical-type annotation → Binary
///
/// All other physical types (INT96, FIXED_LEN_BYTE_ARRAY without the FLOAT16 annotation, annotated-but-unsupported BYTE_ARRAY,
/// DECIMAL, DATE, TIME, TIMESTAMP) throw [UnsupportedOperationException].
public final class ParquetImporter {

    private ParquetImporter() {
    }

    /// Imports a Parquet file into a Vortex file with the default options.
    ///
    /// @param parquetPath the Parquet file to read
    /// @param vortexPath  the Vortex file to write
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws IOException if either file cannot be read or written
    public static WriteSummary importParquet(Path parquetPath, Path vortexPath) throws IOException {
        return importParquet(parquetPath, vortexPath, ImportOptions.defaults());
    }

    /// Imports a Parquet file into a Vortex file.
    ///
    /// @param parquetPath the Parquet file to read
    /// @param vortexPath  the Vortex file to write
    /// @param options     column projection, chunk size, progress listener and write options
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws IOException if either file cannot be read or written
    public static WriteSummary importParquet(Path parquetPath, Path vortexPath, ImportOptions options) throws IOException {
        return importParquet(InputFile.of(parquetPath), parquetPath.toString(), vortexPath, options);
    }

    /// Imports a Parquet file served over HTTP(S), fetched entirely through targeted Range
    /// requests (see [HttpInputFile]) — no full-file download occurs.
    ///
    /// @param parquetUri the `http(s)://` URL of the source Parquet file
    /// @param vortexPath destination Vortex file
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws IOException if reading `parquetUri` or writing `vortexPath` fails
    public static WriteSummary importParquet(URI parquetUri, Path vortexPath) throws IOException {
        return importParquet(parquetUri, vortexPath, ImportOptions.defaults());
    }

    /// Imports a Parquet file served over HTTP(S), tuned by `options`.
    ///
    /// @param parquetUri the `http(s)://` URL of the source Parquet file
    /// @param vortexPath destination Vortex file
    /// @param options    import tuning (chunk size, column projection, progress, write options)
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws IOException if reading `parquetUri` or writing `vortexPath` fails
    public static WriteSummary importParquet(URI parquetUri, Path vortexPath, ImportOptions options) throws IOException {
        return importParquet(new HttpInputFile(parquetUri), parquetUri.toString(), vortexPath, options);
    }

    private static WriteSummary importParquet(InputFile input, String sourceName, Path vortexPath, ImportOptions options)
            throws IOException {
        try (ParquetFileReader parquet = ParquetFileReader.open(input)) {
            FileSchema fileSchema = parquet.getFileSchema();
            List<SchemaNode> allTopLevel = fileSchema.getRootNode().children();
            List<SchemaNode> topLevel = options.hasProjection()
                                                ? filterTopLevel(allTopLevel, options.columns())
                                                : allTopLevel;
            int colCount = topLevel.size();

            List<ColumnName> names = new ArrayList<>(colCount);
            List<DType> types = new ArrayList<>(colCount);
            for (SchemaNode node : topLevel) {
                checkNotBareRepeated(node);
                names.add(ColumnName.of(node.name()));
                types.add(mapDType(node));
            }
            checkNoDuplicateNames(names, sourceName);
            DType.Struct schema = new DType.Struct(names, types, false);
            long totalRows = parquet.getFileMetaData().numRows();

            ColumnProjection projection = options.hasProjection()
                                                  ? ColumnProjection.columns(options.columns().toArray(String[]::new))
                                                  : ColumnProjection.all();

            try (FileChannel channel = FileChannel.open(
                    vortexPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                 VortexWriter writer = VortexWriter.create(channel, schema, options.writeOptions());
                 RowReader rowReader = parquet.buildRowReader().projection(projection).build()) {

                int chunkSize = options.chunkSize();
                Object[] buffers = allocateBuffers(types, chunkSize);
                ColumnBuilder[] nestedBuilders = allocateNestedBuilders(types);
                long maxChunkBytes = options.maxChunkBytes();
                int chunkPos = 0;
                long chunkBytes = 0;
                long rowsDone = 0;

                while (rowReader.hasNext()) {
                    rowReader.next();
                    fillRow(rowReader, names, types, buffers, nestedBuilders, chunkPos, sourceName, rowsDone);
                    chunkBytes += varLenBytes(buffers, chunkPos);
                    chunkPos++;
                    long buffered = chunkBytes + nestedBytes(nestedBuilders);
                    rowsDone++;

                    if (chunkPos == chunkSize || buffered >= maxChunkBytes) {
                        writer.writeChunk(buildChunk(names, types, buffers, nestedBuilders, chunkPos));
                        buffers = allocateBuffers(types, chunkSize);
                        nestedBuilders = allocateNestedBuilders(types);
                        chunkPos = 0;
                        chunkBytes = 0;
                        if (options.progressListener() != null) {
                            options.progressListener().onProgress(rowsDone, totalRows);
                        }
                    }
                }

                if (chunkPos > 0) {
                    writer.writeChunk(buildChunk(names, types, buffers, nestedBuilders, chunkPos));
                    if (options.progressListener() != null) {
                        options.progressListener().onProgress(rowsDone, totalRows);
                    }
                }
                return writer.finish();
            }
        }
    }

    /// The text and binary bytes the row at `pos` holds (a string counts its chars, close enough
    /// for a bound), what makes a wide-string chunk heavy.
    private static long varLenBytes(Object[] buffers, int pos) {
        long bytes = 0;
        for (Object buffer : buffers) {
            switch (buffer) {
                case String[] arr when arr[pos] != null -> bytes += arr[pos].length();
                case byte[][] arr when arr[pos] != null -> bytes += arr[pos].length;
                case null, default -> {
                }
            }
        }
        return bytes;
    }

    private static long nestedBytes(ColumnBuilder[] builders) {
        long bytes = 0;
        for (ColumnBuilder builder : builders) {
            if (builder != null) {
                bytes += builder.bytes();
            }
        }
        return bytes;
    }

    static void checkNoDuplicateNames(List<ColumnName> names, String sourceName) {
        Set<ColumnName> seen = new HashSet<>();
        Set<ColumnName> duplicates = new LinkedHashSet<>();
        for (ColumnName name : names) {
            if (!seen.add(name)) {
                duplicates.add(name);
            }
        }
        if (!duplicates.isEmpty()) {
            throw new IllegalArgumentException(
                    "Parquet schema has duplicate column name(s): " + duplicates + "; source file: " + sourceName);
        }
    }

    /// Maps a top-level or nested schema node to its Vortex dtype, recursing through
    /// LIST/STRUCT groups. Leaf mapping is shared with [#mapDType(ColumnSchema)] via
    /// [#mapLeafDType(PhysicalType, LogicalType, boolean, String)].
    static DType mapDType(SchemaNode node) {
        if (node instanceof SchemaNode.GroupNode group) {
            return mapGroupDType(group);
        }
        SchemaNode.PrimitiveNode prim = (SchemaNode.PrimitiveNode) node;
        boolean nullable = prim.repetitionType() == RepetitionType.OPTIONAL;
        return mapLeafDType(prim.type(), prim.logicalType(), nullable, prim.name());
    }

    /// Rejects a bare `REPEATED` field reached as an ordinary struct/top-level field (not
    /// resolved through [SchemaNode.GroupNode#getListElement()]) — the legacy encoding where a
    /// field repeats without an enclosing `LIST` group (parquet-testing's
    /// `repeated_primitive_no_list.parquet`). Silently mapping it as a scalar would keep only
    /// whatever a single-value getter happens to return per row instead of every repetition.
    private static void checkNotBareRepeated(SchemaNode node) {
        if (node.repetitionType() == RepetitionType.REPEATED) {
            throw new UnsupportedOperationException(
                    "repeated field without an enclosing LIST group is not supported: " + node.name());
        }
    }

    private static DType mapGroupDType(SchemaNode.GroupNode group) {
        boolean nullable = group.repetitionType() == RepetitionType.OPTIONAL;
        if (group.isStruct()) {
            List<SchemaNode> children = group.children();
            List<ColumnName> fieldNames = new ArrayList<>(children.size());
            List<DType> fieldTypes = new ArrayList<>(children.size());
            for (SchemaNode child : children) {
                checkNotBareRepeated(child);
                fieldNames.add(ColumnName.of(child.name()));
                fieldTypes.add(mapDType(child));
            }
            return new DType.Struct(fieldNames, fieldTypes, nullable);
        }
        if (group.isList()) {
            SchemaNode element = group.getListElement();
            if (element == null) {
                throw new UnsupportedOperationException("malformed LIST schema: " + group.name());
            }
            return new DType.List(mapDType(element), nullable);
        }
        throw new UnsupportedOperationException(
                "unsupported nested Parquet group (MAP / VARIANT not yet supported): " + group.name());
    }

    static DType mapDType(ColumnSchema col) {
        boolean nullable = col.repetitionType() == RepetitionType.OPTIONAL;
        return mapLeafDType(col.type(), col.logicalType(), nullable, col.name());
    }

    private static DType mapLeafDType(PhysicalType type, LogicalType logical, boolean nullable, String name) {
        // DECIMAL annotates any of INT32, INT64, FIXED_LEN_BYTE_ARRAY or BYTE_ARRAY (the unscaled
        // value, big-endian for the byte forms); each maps to Vortex's decimal, as Arrow's
        // decimal128/256 does in Rust's Arrow import, never to the bare integer that drops the scale
        if (logical instanceof LogicalType.DecimalType(int precision, int scale)) {
            try {
                return DType.Decimal.of(precision, scale, nullable);
            } catch (VortexException e) {
                // Parquet allows a byte-array DECIMAL wider than Vortex's 76 digits (Rust's Arrow
                // has no type for it either)
                throw new UnsupportedOperationException("DECIMAL(" + precision + ", " + scale + ") column '"
                        + name + "' has no Vortex decimal: " + e.getMessage(), e);
            }
        }
        return switch (type) {
            case BOOLEAN -> new DType.Bool(nullable);
            case INT32 -> mapInt32(logical, nullable);
            case INT64 -> mapInt64(logical, nullable);
            case FLOAT -> new DType.Primitive(PType.F32, nullable);
            case DOUBLE -> new DType.Primitive(PType.F64, nullable);
            case BYTE_ARRAY -> mapByteArray(logical, nullable, name);
            case FIXED_LEN_BYTE_ARRAY -> mapFixedLenByteArray(logical, nullable, name);
            default -> throw new UnsupportedOperationException(
                    "unsupported Parquet physical type: " + type + " (column: " + name + ")");
        };
    }

    /// Only Parquet's `FLOAT16` annotation (a 2-byte little-endian half) maps; any other
    /// fixed-length byte array has no Vortex counterpart here.
    private static DType mapFixedLenByteArray(LogicalType logical, boolean nullable, String name) {
        if (logical instanceof LogicalType.Float16Type) {
            return new DType.Primitive(PType.F16, nullable);
        }
        throw new UnsupportedOperationException(
                "unsupported Parquet physical type: FIXED_LEN_BYTE_ARRAY without the FLOAT16 annotation (column: "
                        + name + ")");
    }

    private static DType mapInt32(LogicalType logical, boolean nullable) {
        if (logical instanceof LogicalType.IntType(int bitWidth, boolean isSigned)) {
            PType ptype = switch (bitWidth) {
                case 8 -> isSigned ? PType.I8 : PType.U8;
                case 16 -> isSigned ? PType.I16 : PType.U16;
                default -> isSigned ? PType.I32 : PType.U32;
            };
            return new DType.Primitive(ptype, nullable);
        }
        return new DType.Primitive(PType.I32, nullable);
    }

    private static DType mapInt64(LogicalType logical, boolean nullable) {
        if (logical instanceof LogicalType.IntType it) {
            return new DType.Primitive(it.isSigned() ? PType.I64 : PType.U64, nullable);
        }
        if (logical instanceof LogicalType.TimestampType ts) {
            return timestampExtension(ts.unit(), nullable);
        }
        return new DType.Primitive(PType.I64, nullable);
    }

    private static DType.Extension timestampExtension(LogicalType.TimeUnit parquetUnit, boolean nullable) {
        TimeUnit unit = switch (parquetUnit) {
            case MILLIS -> TimeUnit.Milliseconds;
            case MICROS -> TimeUnit.Microseconds;
            case NANOS -> TimeUnit.Nanoseconds;
        };
        // The wire layout (TimeUnit tag + tz_len + tz UTF-8) lives in TimestampDtype — reuse it.
        return TimestampDtype.of(unit, null, nullable);
    }

    /// Un-annotated `BYTE_ARRAY` maps to [DType.Binary] (e.g. an embedded audio/image blob);
    /// any other, unrecognized annotation (DECIMAL, UUID, ...) still throws rather than
    /// silently dropping its semantic into a plain byte string.
    private static DType mapByteArray(LogicalType logical, boolean nullable, String colName) {
        if (logical instanceof LogicalType.StringType
                    || logical instanceof LogicalType.EnumType
                    || logical instanceof LogicalType.JsonType) {
            return new DType.Utf8(nullable);
        }
        if (logical == null) {
            return new DType.Binary(nullable);
        }
        throw new UnsupportedOperationException(
                "BYTE_ARRAY column '" + colName + "' has an unsupported logical type annotation; "
                        + "only STRING / ENUM / JSON / none (binary) are supported (got: " + logical + ")");
    }

    private static Object[] allocateBuffers(List<DType> types, int chunkSize) {
        Object[] buffers = new Object[types.size()];
        for (int c = 0; c < types.size(); c++) {
            DType type = types.get(c);
            if (!(type instanceof DType.Struct) && !(type instanceof DType.List)) {
                buffers[c] = allocateBuffer(type, chunkSize);
            }
        }
        return buffers;
    }

    private static ColumnBuilder[] allocateNestedBuilders(List<DType> types) {
        ColumnBuilder[] builders = new ColumnBuilder[types.size()];
        for (int c = 0; c < types.size(); c++) {
            DType type = types.get(c);
            if (type instanceof DType.Struct || type instanceof DType.List) {
                builders[c] = ColumnBuilder.forType(type);
            }
        }
        return builders;
    }

    /// Nullable Bool/Primitive columns allocate boxed arrays (`Boolean[]`, `Integer[]`, ...)
    /// instead of primitive ones: a primitive array has no way to represent null, so a null row
    /// would otherwise silently become the type's zero value with no validity tracking at all —
    /// `ChunkImpl`/`VortexWriter` already auto-detect a boxed array's null elements into
    /// `NullableData`, the same mechanism nullable `String[]`/`byte[][]` leaves rely on.
    /// Non-nullable columns keep the primitive fast path unchanged.
    private static Object allocateBuffer(DType type, int chunkSize) {
        boolean nullable = type.nullable();
        return switch (type) {
            case DType.Bool _ -> nullable ? new Boolean[chunkSize] : new boolean[chunkSize];
            case DType.Utf8 _ -> new String[chunkSize];
            case DType.Binary _ -> new byte[chunkSize][];
            case DType.Extension _ -> nullable ? new Long[chunkSize] : new long[chunkSize]; // timestamp storage
            case DType.Decimal _ -> new BigDecimal[chunkSize];
            case DType.Primitive p -> switch (p.ptype()) {
                case I8, U8 -> nullable ? new Byte[chunkSize] : new byte[chunkSize];
                case I16, U16 -> nullable ? new Short[chunkSize] : new short[chunkSize];
                case I32, U32 -> nullable ? new Integer[chunkSize] : new int[chunkSize];
                case I64, U64 -> nullable ? new Long[chunkSize] : new long[chunkSize];
                case F32 -> nullable ? new Float[chunkSize] : new float[chunkSize];
                case F64 -> nullable ? new Double[chunkSize] : new double[chunkSize];
                case F16 -> nullable ? new Short[chunkSize] : new short[chunkSize];
            };
            default -> throw new UnsupportedOperationException("unsupported type: " + type);
        };
    }

    static void fillRow(RowReader reader, List<ColumnName> names, List<DType> types,
            Object[] buffers, ColumnBuilder[] nestedBuilders, int pos, String sourceName, long rowIndex) {
        for (int c = 0; c < names.size(); c++) {
            String name = names.get(c).value();
            try {
                if (nestedBuilders[c] != null) {
                    nestedBuilders[c].append(reader.isNull(name) ? null : reader.getValue(name));
                    continue;
                }
                // isNull is only ever true for a nullable column, which never allocates a
                // primitive (non-boxed) buffer — see allocateBuffer — so the primitive-array
                // cases below never need an isNull check themselves, trusting the schema's own
                // REQUIRED declaration. A file whose data violates that declaration (a genuine
                // null under a REQUIRED column) throws from the getter below instead, caught and
                // rethrown with a clear message by the catch below.
                boolean isNull = types.get(c).nullable() && reader.isNull(name);
                if (types.get(c) instanceof DType.Primitive p && p.ptype() == PType.F16) {
                    // Same carrier as I16, but the value is a 2-byte FIXED_LEN_BYTE_ARRAY, not an INT32
                    putHalf(buffers[c], pos, isNull ? null : Objects.requireNonNull(reader.getBinary(name)));
                    continue;
                }
                switch (buffers[c]) {
                    case boolean[] arr -> arr[pos] = reader.getBoolean(name);
                    case Boolean[] arr -> arr[pos] = isNull ? null : reader.getBoolean(name);
                    case float[] arr -> arr[pos] = reader.getFloat(name);
                    case Float[] arr -> arr[pos] = isNull ? null : reader.getFloat(name);
                    case double[] arr -> arr[pos] = reader.getDouble(name);
                    case Double[] arr -> arr[pos] = isNull ? null : reader.getDouble(name);
                    case long[] arr -> arr[pos] = reader.getLong(name);
                    case Long[] arr -> arr[pos] = isNull ? null : reader.getLong(name);
                    case int[] arr -> arr[pos] = reader.getInt(name);
                    case Integer[] arr -> arr[pos] = isNull ? null : reader.getInt(name);
                    case short[] arr -> arr[pos] = (short) reader.getInt(name);
                    case Short[] arr -> arr[pos] = isNull ? null : (short) reader.getInt(name);
                    case byte[] arr -> arr[pos] = (byte) reader.getInt(name);
                    case Byte[] arr -> arr[pos] = isNull ? null : (byte) reader.getInt(name);
                    case String[] arr -> arr[pos] = isNull ? null : Objects.requireNonNull(reader.getString(name));
                    // getString/getBinary/getDecimal return null rather than throwing, so a null
                    // under a REQUIRED column becomes the NPE the catch below reports with its file
                    // row (a FLOAT16 one used to become a silent +0.0)
                    case BigDecimal[] arr -> arr[pos] = isNull ? null : Objects.requireNonNull(reader.getDecimal(name));
                    case byte[][] arr -> arr[pos] = isNull ? null : Objects.requireNonNull(reader.getBinary(name));
                    default -> throw new UnsupportedOperationException(
                            "unexpected buffer type: " + buffers[c].getClass().getSimpleName());
                }
            } catch (NullPointerException e) {
                throw new IllegalArgumentException(
                        "Parquet column '" + name + "' is declared REQUIRED (non-nullable) but row "
                                + rowIndex + " is null; the file's data violates its own schema. Source file: "
                                + sourceName, e);
            }
        }
    }

    /// Stores a FLOAT16 value, a little-endian half in two bytes, in the row's slot: its raw bits,
    /// not a `float`, so a NaN payload or `-0.0` survives.
    private static void putHalf(Object buffer, int pos, byte[] bytes) {
        if (bytes != null && bytes.length != 2) {
            throw new IllegalArgumentException("FLOAT16 value must be 2 bytes, got " + bytes.length);
        }
        short bits = bytes == null ? 0 : (short) ((bytes[0] & 0xFF) | (bytes[1] << 8));
        switch (buffer) {
            case short[] arr -> arr[pos] = bits;
            case Short[] arr -> arr[pos] = bytes == null ? null : bits;
            default -> throw new UnsupportedOperationException(
                    "unexpected buffer type for FLOAT16: " + buffer.getClass().getSimpleName());
        }
    }

    private static Map<ColumnName, Object> buildChunk(List<ColumnName> names, List<DType> types,
            Object[] buffers, ColumnBuilder[] nestedBuilders, int size) {
        Map<ColumnName, Object> chunk = new LinkedHashMap<>();
        for (int c = 0; c < names.size(); c++) {
            Object value;
            if (nestedBuilders[c] != null) {
                value = nestedBuilders[c].build();
            } else {
                value = trimBuffer(buffers[c], size);
                if (types.get(c) instanceof DType.Extension) {
                    value = timestampChunk(value);
                }
            }
            chunk.put(names.get(c), value);
        }
        return chunk;
    }

    /// Wraps a chunk of timestamp storage for the writer. A nullable column's boxed `Long[]` with
    /// nulls becomes [NullableData] (a zero placeholder under each invalid slot), as
    /// `TimestampExtensionEncoder` builds for an `Instant` collection with nulls; without nulls it
    /// stays pre-decomposed [DateTimePartsData], as a non-nullable column's `long[]` always does.
    private static Object timestampChunk(Object buffer) {
        if (buffer instanceof long[] values) {
            return new DateTimePartsData(values, false);
        }
        Long[] boxed = (Long[]) buffer;
        long[] values = new long[boxed.length];
        boolean[] validity = new boolean[boxed.length];
        boolean anyNull = false;
        for (int i = 0; i < boxed.length; i++) {
            if (boxed[i] == null) {
                anyNull = true;
            } else {
                values[i] = boxed[i];
                validity[i] = true;
            }
        }
        return anyNull ? new NullableData(values, validity) : new DateTimePartsData(values, true);
    }

    /// Filters the top-level schema nodes to those named in `names`, in the requested order.
    ///
    /// @param all   every top-level schema node, in file order
    /// @param names requested top-level field names, in the desired output order
    /// @return the matching nodes, reordered to match `names`
    /// @throws IllegalArgumentException if a requested name has no matching top-level field
    static List<SchemaNode> filterTopLevel(List<SchemaNode> all, List<String> names) {
        List<SchemaNode> result = new ArrayList<>(names.size());
        for (String name : names) {
            boolean found = false;
            for (SchemaNode node : all) {
                if (node.name().equals(name)) {
                    result.add(node);
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new IllegalArgumentException("column not found in Parquet schema: " + name);
            }
        }
        return result;
    }

    private static Object trimBuffer(Object buffer, int size) {
        return switch (buffer) {
            case boolean[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Boolean[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case float[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Float[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case double[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Double[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case long[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Long[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case int[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Integer[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case short[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Short[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case byte[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case Byte[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case String[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case BigDecimal[] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            case byte[][] arr -> size == arr.length ? arr : Arrays.copyOf(arr, size);
            default -> throw new UnsupportedOperationException(
                    "unexpected buffer type: " + buffer.getClass().getSimpleName());
        };
    }
}
