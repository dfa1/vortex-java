package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.proto.ProtoSpatialMetadata;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import io.github.dfa1.vortex.core.model.TimestampMetadata;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Exports Vortex data as Apache Arrow vectors, with the Rust reference's default mapping
/// (`vortex-arrow`'s `ArrowSession::to_arrow_field`):
///
/// | Vortex | Arrow |
/// |---|---|
/// | `Null` | `Null` |
/// | `Bool` | `Bool` |
/// | `I8`..`I64`, `U8`..`U64` | `Int(8..64, signed)` |
/// | `F16`, `F32`, `F64` | `FloatingPoint(HALF, SINGLE, DOUBLE)` |
/// | `Decimal(p, s)` | `Decimal(p, s, 128)` up to precision 38, else `Decimal(p, s, 256)` |
/// | `vortex.date` (days, ms) | `Date(DAY)`, `Date(MILLISECOND)` |
/// | `vortex.time` (s, ms, µs, ns) | `Time(unit, 32)` for s and ms, `Time(unit, 64)` for µs and ns |
/// | `vortex.timestamp(unit, tz)` | `Timestamp(unit, tz)` |
/// | `vortex.duration(unit)` | `Duration(unit)` |
/// | `List(e)` | `List` of an `item` field of `e`'s type |
/// | `FixedSizeList(e, n)` | `FixedSizeList(n)` of an `item` field of `e`'s type |
/// | `Struct` | `Struct`, one child per field |
/// | `Utf8` | `Utf8View` |
/// | `Binary` | `BinaryView` |
/// | `vortex.json` | its storage, Arrow extension `arrow.json` |
/// | `vortex.uuid` | Arrow Java's `UuidType`: `arrow.uuid` over `FixedSizeBinary(16)` |
/// | `vortex.st.*` geometries | their storage as the `geoarrow.*` type, GeoArrow's list child names, the CRS as `{"crs":"..."}` |
/// | any other extension | its storage, `ARROW:extension:name` the Vortex id, its metadata in base64 |
/// | `Map(k, v)` | `Map(keysSorted)` of a non-null `entries` struct of `key` and `value` |
/// | `Variant` | `arrow.parquet.variant`: a struct of `metadata` and `value` `BinaryView`s |
///
/// Extensions follow the Arrow plugins vortex-jni's session registers, and Rust's
/// `to_arrow_storage_field` for the rest. Strings export as views, as Rust does by default: a
/// dictionary column becomes one 16-byte view per row gathered from its values' views. The
/// overloads taking a target [Schema] export to other layouts and to Arrow dictionaries instead,
/// as Rust's export to a target field does. A shredded variant is unshredded into its `value`
/// binaries, as Rust exports it. A `Union`, which Rust does not export either, is rejected with an
/// [IllegalArgumentException].
///
/// Values are copied out of the Vortex chunk into buffers of the caller's [BufferAllocator], so the
/// Arrow vectors outlive the chunk and the reader; the caller closes them. A scan as an Arrow stream:
///
/// ```java
/// try (BufferAllocator allocator = new RootAllocator();
///      VortexReader file = VortexReader.open(Path.of("trades.vortex"));
///      ArrowReader stream = ArrowExport.reader(file, ScanOptions.all(), allocator)) {
///     while (stream.loadNextBatch()) {
///         VectorSchemaRoot batch = stream.getVectorSchemaRoot();
///     }
/// }
/// ```
///
/// Arrow needs an allocation manager on the class path (`arrow-memory-unsafe` or
/// `arrow-memory-netty`, which this module leaves to the caller) and
/// `--add-opens java.base/java.nio=ALL-UNNAMED`.
public final class ArrowExport {

    private static final String LIST_ITEM = "item";
    private static final String EXTENSION_NAME = "ARROW:extension:name";
    private static final String EXTENSION_METADATA = "ARROW:extension:metadata";

    private ArrowExport() {
    }

    /// Returns the Arrow schema of a Vortex struct dtype, one field per Vortex field.
    ///
    /// @param dtype a Vortex struct dtype, typically [VortexReader#dtype()]
    /// @return the Arrow schema
    /// @throws IllegalArgumentException if a field's dtype has no Arrow export
    public static Schema schema(DType.Struct dtype) {
        List<Field> fields = new ArrayList<>(dtype.fieldNames().size());
        for (int i = 0; i < dtype.fieldNames().size(); i++) {
            fields.add(field(dtype.fieldNames().get(i).value(), dtype.fieldTypes().get(i)));
        }
        return new Schema(fields);
    }

    /// Returns the Arrow field for a Vortex column, nullable when the dtype is.
    ///
    /// @param name  the field name
    /// @param dtype the column's Vortex dtype
    /// @return the Arrow field
    /// @throws IllegalArgumentException if the dtype has no Arrow export
    public static Field field(String name, DType dtype) {
        if (dtype instanceof DType.Extension e && !temporal(e.extensionId())) {
            return extensionField(name, e);
        }
        if (dtype instanceof DType.Variant) {
            // Rust's to_arrow_field: the Parquet Variant binaries, each nullable as the column is
            return new Field(name, new FieldType(dtype.nullable(), ArrowType.Struct.INSTANCE, null,
                    Map.of(EXTENSION_NAME, "arrow.parquet.variant")), List.of(
                    new Field("metadata", new FieldType(dtype.nullable(), ArrowType.BinaryView.INSTANCE, null), null),
                    new Field("value", new FieldType(dtype.nullable(), ArrowType.BinaryView.INSTANCE, null), null)));
        }
        return new Field(name, new FieldType(dtype.nullable(), arrowType(dtype), null), children(dtype));
    }

    private static boolean temporal(ExtensionId id) {
        return ExtensionId.VORTEX_DATE.equals(id) || ExtensionId.VORTEX_TIME.equals(id)
                || ExtensionId.VORTEX_TIMESTAMP.equals(id) || ExtensionId.VORTEX_DURATION.equals(id);
    }

    /// Rust's `ArrowSession::to_arrow_field` for a non-temporal extension: the Arrow plugin the
    /// vortex-jni session registers when there is one (`arrow.json`, `arrow.uuid`, `geoarrow.wkb`,
    /// `geoarrow.point`), else the storage field carrying the Vortex id and its metadata in base64,
    /// as `to_arrow_storage_field` writes them.
    private static Field extensionField(String name, DType.Extension dtype) {
        DType storage = dtype.storageDType();
        if (dtype.extensionId() instanceof ExtensionId.WellKnown known) {
            switch (known) {
                case VORTEX_UUID -> {
                    // re-encoded from its FixedSizeList(U8, 16) storage; Arrow Java's own arrow.uuid type,
                    // which its C Data import also gives once the type has registered itself
                    return new Field(name, new FieldType(storage.nullable(), UuidType.INSTANCE, null), null);
                }
                case VORTEX_JSON -> {
                    return withMetadata(field(name, storage), Map.of(EXTENSION_NAME, "arrow.json", EXTENSION_METADATA, ""));
                }
                case VORTEX_ST_WKB -> {
                    return geoArrow(field(name, storage), "geoarrow.wkb", dtype);
                }
                case VORTEX_ST_POINT -> {
                    return geoArrow(field(name, storage), "geoarrow.point", dtype);
                }
                case VORTEX_ST_BOX -> {
                    return geoArrow(field(name, storage), "geoarrow.box", dtype);
                }
                case VORTEX_ST_LINESTRING -> {
                    return geoArrow(nested(name, storage, "vertices"), "geoarrow.linestring", dtype);
                }
                case VORTEX_ST_MULTIPOINT -> {
                    return geoArrow(nested(name, storage, "points"), "geoarrow.multipoint", dtype);
                }
                case VORTEX_ST_POLYGON -> {
                    return geoArrow(nested(name, storage, "rings", "vertices"), "geoarrow.polygon", dtype);
                }
                case VORTEX_ST_MULTILINESTRING -> {
                    return geoArrow(nested(name, storage, "linestrings", "vertices"), "geoarrow.multilinestring",
                            dtype);
                }
                case VORTEX_ST_MULTIPOLYGON -> {
                    return geoArrow(nested(name, storage, "polygons", "rings", "vertices"), "geoarrow.multipolygon",
                            dtype);
                }
                default -> {
                    // the temporal ids never reach here, see field()
                }
            }
        }
        if (!(dtype.metadata() instanceof OpaqueMetadata(MemorySegment bytes))) {
            throw new IllegalArgumentException("no Arrow export yet for the metadata of " + dtype.extensionId());
        }
        return withMetadata(field(name, storage), Map.of(
                EXTENSION_NAME, dtype.extensionId().id(),
                EXTENSION_METADATA, Base64.getEncoder().encodeToString(bytes.toArray(ValueLayout.JAVA_BYTE)),
                "vortex:extension:metadata:encoding", "base64"));
    }

    /// `field` named as the GeoArrow type, with the CRS of the Vortex metadata (Rust's
    /// `SpatialMetadataProto`) as GeoArrow's JSON `{"crs":"..."}`, a string as Rust stores it.
    private static Field geoArrow(Field field, String geoArrowName, DType.Extension dtype) {
        if (!(dtype.metadata() instanceof OpaqueMetadata(MemorySegment bytes))) {
            throw new IllegalArgumentException("no Arrow export yet for the metadata of " + dtype.extensionId());
        }
        String crs;
        try {
            crs = ProtoSpatialMetadata.decode(bytes, 0, bytes.byteSize()).crs();
        } catch (IOException | RuntimeException e) {
            throw new VortexException("malformed " + dtype.extensionId() + " metadata: " + e.getMessage(), e);
        }
        if (crs == null) {
            return withMetadata(field, Map.of(EXTENSION_NAME, geoArrowName));
        }
        return withMetadata(field, Map.of(EXTENSION_NAME, geoArrowName,
                EXTENSION_METADATA, "{\"crs\":" + jsonString(crs) + "}"));
    }

    /// A geometry's storage lists with GeoArrow's child names, outermost first; the innermost child
    /// is the coordinate struct, exported as it is.
    private static Field nested(String name, DType storage, String... childNames) {
        if (childNames.length == 0) {
            return field(name, storage);
        }
        if (!(storage instanceof DType.List list)) {
            throw new IllegalArgumentException("geometry storage is not a list: " + storage);
        }
        Field child = nested(childNames[0], list.elementType(), Arrays.copyOfRange(childNames, 1, childNames.length));
        return new Field(name, new FieldType(list.nullable(), ArrowType.List.INSTANCE, null), List.of(child));
    }

    /// `value` as a JSON string, escaped as serde_json writes it: quote, backslash and the control
    /// characters, everything else as it is.
    static String jsonString(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static Field withMetadata(Field field, Map<String, String> metadata) {
        FieldType type = field.getFieldType();
        return new Field(field.getName(), new FieldType(type.isNullable(), type.getType(), type.getDictionary(),
                metadata), field.getChildren());
    }

    /// A list's element field is named `item`, as Rust's `Field::LIST_FIELD_DEFAULT_NAME`; a
    /// struct's are its fields.
    private static List<Field> children(DType dtype) {
        return switch (dtype) {
            case DType.List l -> List.of(field(LIST_ITEM, l.elementType()));
            case DType.FixedSizeList l -> List.of(field(LIST_ITEM, l.elementType()));
            case DType.Struct s -> schema(s).getFields();
            // Rust's to_arrow_field: a non-null entries struct of a key and a value field
            case DType.Map m -> List.of(new Field("entries", FieldType.notNullable(ArrowType.Struct.INSTANCE),
                    List.of(field("key", m.keyType()), field("value", m.valueType()))));
            default -> null;
        };
    }

    /// Copies a decoded chunk into Arrow vectors, one per column, in the chunk's column order.
    ///
    /// @param chunk     the chunk to export; it stays open and owned by the caller
    /// @param allocator the allocator for the Arrow buffers
    /// @return a root holding the chunk's rows; the caller closes it
    /// @throws IllegalArgumentException if a column's dtype has no Arrow export
    public static VectorSchemaRoot export(Chunk chunk, BufferAllocator allocator) {
        List<FieldVector> vectors = new ArrayList<>(chunk.columns().size());
        try (Arena scratch = Arena.ofConfined()) {
            for (Map.Entry<ColumnName, Chunk.Column> column : chunk.columns().entrySet()) {
                Field field = field(column.getKey().value(), column.getValue().dtype());
                vectors.add(ColumnExporter.export(field, column.getValue().array(), allocator, scratch));
            }
        } catch (RuntimeException e) {
            vectors.forEach(FieldVector::close);
            throw e;
        }
        VectorSchemaRoot root = new VectorSchemaRoot(vectors);
        root.setRowCount(IoBounds.toIntSize(chunk.rowCount()));
        return root;
    }

    /// Copies a decoded chunk into Arrow vectors of the caller's `target` schema, as Rust's export
    /// to a target field (`execute_arrow`). The target names, by name, an Arrow type for each column
    /// that describes the column's type:
    ///
    /// - a string or binary column to `Utf8`, `LargeUtf8`, `Binary`, `LargeBinary` or its view type;
    /// - a list to `List`, `LargeList`, `ListView` or `LargeListView`;
    /// - a struct, fixed-size list or map to the same container, child by child;
    /// - an extension to a field that imports back as it (its default field, or `arrow.json` over
    ///   `LargeUtf8`, say), or to its storage under a field whose `ARROW:extension:name` is its
    ///   Vortex id;
    /// - a top-level column to a dictionary-encoded field (Arrow Java's message format: the field
    ///   has the values' type and children, and a [org.apache.arrow.vector.types.pojo.DictionaryEncoding]).
    ///   A Vortex dictionary column hands over its codes and values; any other column is hashed.
    ///
    /// Every other column exports to its default type only.
    ///
    /// @param chunk        the chunk to export; it stays open and owned by the caller
    /// @param target       one field per column, named as the column
    /// @param allocator    the allocator for the Arrow buffers
    /// @param dictionaries receives the dictionary of each dictionary-encoded field under its id,
    ///                     replacing and closing the one there before; the caller closes it
    /// @return a root holding the chunk's rows, a dictionary-encoded column as its indices; the
    ///         caller closes it
    /// @throws IllegalArgumentException if a column has no field in `target`, or a field does not
    ///                                  describe its column's type
    public static VectorSchemaRoot export(Chunk chunk, Schema target, BufferAllocator allocator,
                                          DictionaryProvider.MapDictionaryProvider dictionaries) {
        requireDistinctDictionaries(target);
        List<FieldVector> vectors = new ArrayList<>(chunk.columns().size());
        try (Arena scratch = Arena.ofConfined()) {
            for (Map.Entry<ColumnName, Chunk.Column> column : chunk.columns().entrySet()) {
                // throws IllegalArgumentException naming the column when the target has no such field
                Field field = target.findField(column.getKey().value());
                vectors.add(TargetExporter.export(field, column.getValue().dtype(), column.getValue().array(),
                        allocator, scratch, dictionaries));
            }
        } catch (RuntimeException e) {
            vectors.forEach(FieldVector::close);
            throw e;
        }
        VectorSchemaRoot root = new VectorSchemaRoot(vectors);
        root.setRowCount(Math.toIntExact(chunk.rowCount()));
        return root;
    }

    /// Each dictionary-encoded field must have a dictionary id of its own: the export builds one
    /// dictionary per column, so two columns under one id would overwrite each other's.
    static void requireDistinctDictionaries(Schema target) {
        Set<Long> ids = new HashSet<>();
        for (Field field : target.getFields()) {
            if (field.getDictionary() != null && !ids.add(field.getDictionary().getId())) {
                throw new IllegalArgumentException("target fields share dictionary id "
                        + field.getDictionary().getId() + "; give each dictionary-encoded field its own");
            }
        }
    }

    /// Scans a file into an Arrow stream, one batch per chunk the scan yields. Projection, filter,
    /// row range and limit come from `options` and run on the encoded data, before anything reaches
    /// Arrow. Closing the stream closes the scan, not the reader.
    ///
    /// @param reader    the open file
    /// @param options   the scan to run
    /// @param allocator the allocator for the Arrow buffers
    /// @return the Arrow stream; the caller closes it
    /// @throws IllegalArgumentException if a projected column's dtype has no Arrow export
    public static ArrowReader reader(VortexReader reader, ScanOptions options, BufferAllocator allocator) {
        Schema schema = projectedSchema((DType.Struct) reader.dtype(), options.columns());
        return new ScanArrowReader(reader.scan(options), schema, false, allocator);
    }

    /// Scans a file into an Arrow stream of the caller's `target` schema, as
    /// [#export(Chunk, Schema, BufferAllocator, DictionaryProvider.MapDictionaryProvider)] exports
    /// each chunk. A dictionary-encoded field gets a new dictionary with every batch, which the
    /// stream's [ArrowReader#getDictionaryVectors()] holds until the next one: Arrow IPC's
    /// dictionary replacement, so a consumer that keeps a dictionary across batches must copy it.
    ///
    /// @param reader    the open file
    /// @param options   the scan to run
    /// @param target    one field per projected column, named as the column
    /// @param allocator the allocator for the Arrow buffers
    /// @return the Arrow stream; the caller closes it
    /// @throws IllegalArgumentException if `target` does not name the projected columns; a field that
    ///                                  does not describe its column fails the batch
    public static ArrowReader reader(VortexReader reader, ScanOptions options, Schema target,
                                     BufferAllocator allocator) {
        Schema projected = projectedSchema((DType.Struct) reader.dtype(), options.columns());
        List<String> want = projected.getFields().stream().map(Field::getName).sorted().toList();
        List<String> got = target.getFields().stream().map(Field::getName).sorted().toList();
        if (!want.equals(got)) {
            throw new IllegalArgumentException("target schema names " + got + ", the scan projects " + want);
        }
        requireDistinctDictionaries(target);
        return new ScanArrowReader(reader.scan(options), target, true, allocator);
    }

    private static Schema projectedSchema(DType.Struct dtype, List<ColumnName> columns) {
        if (columns.isEmpty()) {
            return schema(dtype);
        }
        List<Field> fields = new ArrayList<>(columns.size());
        for (ColumnName column : columns) {
            fields.add(field(column.value(), dtype.field(column)));
        }
        return new Schema(fields);
    }

    private static ArrowType arrowType(DType dtype) {
        return switch (dtype) {
            case DType.Null _ -> ArrowType.Null.INSTANCE;
            case DType.Bool _ -> ArrowType.Bool.INSTANCE;
            case DType.Primitive p -> switch (p.ptype()) {
                case I8 -> new ArrowType.Int(8, true);
                case I16 -> new ArrowType.Int(16, true);
                case I32 -> new ArrowType.Int(32, true);
                case I64 -> new ArrowType.Int(64, true);
                case U8 -> new ArrowType.Int(8, false);
                case U16 -> new ArrowType.Int(16, false);
                case U32 -> new ArrowType.Int(32, false);
                case U64 -> new ArrowType.Int(64, false);
                case F16 -> new ArrowType.FloatingPoint(FloatingPointPrecision.HALF);
                case F32 -> new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE);
                case F64 -> new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);
            };
            // Rust's to_data_type_naive: Decimal128 up to precision 38, Decimal256 past it
            case DType.Decimal d -> new ArrowType.Decimal(d.precision(), d.scale(), d.precision() <= 38 ? 128 : 256);
            case DType.Utf8 _ -> ArrowType.Utf8View.INSTANCE;
            case DType.Binary _ -> ArrowType.BinaryView.INSTANCE;
            case DType.Extension e -> temporalType(e);
            case DType.List _ -> ArrowType.List.INSTANCE;
            case DType.FixedSizeList l -> new ArrowType.FixedSizeList(l.fixedSize());
            case DType.Struct _ -> ArrowType.Struct.INSTANCE;
            case DType.Map m -> new ArrowType.Map(m.keysSorted());
            default -> throw new IllegalArgumentException("no Arrow export for " + dtype + " yet");
        };
    }

    /// Rust's `to_data_type_naive` for the temporal extensions: their storage integer under the
    /// matching Arrow temporal type, no Arrow extension metadata. The storage ptype the extension
    /// validates is already the Arrow type's native width, so the values copy as they are.
    private static ArrowType temporalType(DType.Extension dtype) {
        if (ExtensionId.VORTEX_DATE.equals(dtype.extensionId()) && dtype.metadata() instanceof TimeUnitMetadata(TimeUnit unit)) {
            return switch (unit) {
                case Days -> new ArrowType.Date(DateUnit.DAY);
                case Milliseconds -> new ArrowType.Date(DateUnit.MILLISECOND);
                default -> throw new IllegalArgumentException("vortex.date has no time unit " + unit);
            };
        }
        if (ExtensionId.VORTEX_TIME.equals(dtype.extensionId()) && dtype.metadata() instanceof TimeUnitMetadata(TimeUnit unit)) {
            int bitWidth = unit == TimeUnit.Seconds || unit == TimeUnit.Milliseconds ? 32 : 64;
            return new ArrowType.Time(arrowUnit(dtype.extensionId(), unit), bitWidth);
        }
        if (ExtensionId.VORTEX_DURATION.equals(dtype.extensionId()) && dtype.metadata() instanceof TimeUnitMetadata(TimeUnit unit)) {
            return new ArrowType.Duration(arrowUnit(dtype.extensionId(), unit));
        }
        if (ExtensionId.VORTEX_TIMESTAMP.equals(dtype.extensionId()) && dtype.metadata() instanceof TimestampMetadata ts) {
            return new ArrowType.Timestamp(arrowUnit(dtype.extensionId(), ts.unit()), ts.timezone());
        }
        throw new IllegalArgumentException("no Arrow export for extension " + dtype.extensionId() + " yet");
    }

    private static org.apache.arrow.vector.types.TimeUnit arrowUnit(ExtensionId extension, TimeUnit unit) {
        return switch (unit) {
            case Seconds -> org.apache.arrow.vector.types.TimeUnit.SECOND;
            case Milliseconds -> org.apache.arrow.vector.types.TimeUnit.MILLISECOND;
            case Microseconds -> org.apache.arrow.vector.types.TimeUnit.MICROSECOND;
            case Nanoseconds -> org.apache.arrow.vector.types.TimeUnit.NANOSECOND;
            case Days -> throw new IllegalArgumentException(extension + " has no time unit " + unit);
        };
    }
}
