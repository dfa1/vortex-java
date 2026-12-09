package io.github.dfa1.vortex.arrow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.ExtensionMetadata;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import io.github.dfa1.vortex.core.model.TimestampMetadata;
import io.github.dfa1.vortex.core.proto.ProtoSpatialMetadata;
import io.github.dfa1.vortex.reader.extension.ExtensionMetadataParser;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.WriteSummary;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Writes Apache Arrow data as Vortex, with the Rust reference's import mapping (`vortex-arrow`'s
/// `ArrowSession::from_arrow_field` and the Arrow plugins vortex-jni's session registers), the
/// inverse of [ArrowExport]:
///
/// | Arrow | Vortex |
/// |---|---|
/// | `Null`, `Bool` | `Null`, `Bool` |
/// | `Int(8..64, signed)`, `FloatingPoint(HALF..DOUBLE)` | `I8`..`I64`, `U8`..`U64`, `F16`..`F64` |
/// | `Decimal(p, s, 128 or 256)` | `Decimal(p, s)` |
/// | `Utf8`, `LargeUtf8`, `Utf8View` | `Utf8` |
/// | `Binary`, `LargeBinary`, `BinaryView` | `Binary` |
/// | `Date(DAY)`, `Date(MILLISECOND)` | `vortex.date` in days, milliseconds |
/// | `Time(unit)`, `Timestamp(unit, tz)`, `Duration(unit)` | `vortex.time`, `vortex.timestamp`, `vortex.duration` |
/// | `List`, `LargeList`, `ListView`, `LargeListView` | `List` (a list view written as one) |
/// | `FixedSizeList(n)`, `Struct`, `Map(keysSorted)` | `FixedSizeList(n)`, `Struct`, `Map` |
/// | a dictionary or run-end encoded column | its values' type, the values expanded |
/// | `arrow.uuid`, `arrow.json`, `geoarrow.*` (CRS included) | `vortex.uuid`, `vortex.json`, `vortex.st.*` |
/// | a field naming a well-known Vortex id, metadata in base64 | that extension over its storage |
///
/// Any other Arrow extension imports as its storage, as Rust imports an id its session does not
/// know. A `Union`, an `Interval`, a `FixedSizeBinary` that is not a uuid and an
/// `arrow.parquet.variant` are rejected with an [IllegalArgumentException].
///
/// A non-nullable leaf whose vector still holds nulls imports a zero at those rows, as Rust's
/// `import_leaf` does; a non-nullable container keeps its rows as they are (`level_validity`).
/// Values are copied out of the Arrow buffers, so the vectors may be closed or reused as soon as a
/// call returns. An Arrow IPC stream as one Vortex file:
///
/// ```java
/// try (BufferAllocator allocator = new RootAllocator();
///      ArrowReader stream = new ArrowStreamReader(Files.newInputStream(Path.of("trades.arrows")), allocator);
///      FileChannel out = FileChannel.open(Path.of("trades.vortex"), CREATE, WRITE)) {
///     WriteSummary summary = ArrowImport.write(stream, out, WriteOptions.defaults());
/// }
/// ```
public final class ArrowImport {

    private static final String EXTENSION_NAME = "ARROW:extension:name";
    private static final String EXTENSION_METADATA = "ARROW:extension:metadata";
    private static final String METADATA_ENCODING = "vortex:extension:metadata:encoding";
    private static final ObjectMapper JSON = new ObjectMapper();

    private ArrowImport() {
    }

    /// Returns the Vortex dtype of an Arrow schema: a non-nullable struct, one field per Arrow
    /// field, Rust's `ArrowSession::from_arrow_schema`.
    ///
    /// @param schema the Arrow schema; a dictionary-encoded field needs [#dtype(Schema, DictionaryProvider)]
    /// @return the Vortex struct dtype
    /// @throws IllegalArgumentException if a field has no Vortex import
    public static DType.Struct dtype(Schema schema) {
        return dtype(schema, null);
    }

    /// Returns the Vortex dtype of an Arrow schema whose dictionary-encoded fields take their values'
    /// type from `dictionaries`.
    ///
    /// @param schema       the Arrow schema
    /// @param dictionaries the dictionaries of the schema's encoded fields, or `null` when it has none
    /// @return the Vortex struct dtype
    /// @throws IllegalArgumentException if a field has no Vortex import
    public static DType.Struct dtype(Schema schema, DictionaryProvider dictionaries) {
        List<ColumnName> names = new ArrayList<>(schema.getFields().size());
        List<DType> types = new ArrayList<>(schema.getFields().size());
        for (Field field : schema.getFields()) {
            names.add(ColumnName.of(field.getName()));
            types.add(dtype(field, dictionaries));
        }
        return new DType.Struct(names, types, false);
    }

    /// Writes one Arrow batch as one [VortexWriter#writeChunk(Map)], the shape of vortex-jni's
    /// `VortexWriter.writeBatch`.
    ///
    /// @param writer a writer whose schema is [#dtype(Schema)] of the batch's schema
    /// @param batch  the rows to write
    /// @throws IOException              if the writer fails to write
    /// @throws IllegalArgumentException if a column has no Vortex import, or the batch has a
    ///         dictionary-encoded column (use [#write(VortexWriter, VectorSchemaRoot, DictionaryProvider)])
    public static void write(VortexWriter writer, VectorSchemaRoot batch) throws IOException {
        write(writer, batch, null);
    }

    /// Writes one Arrow batch whose dictionary-encoded columns take their values from `dictionaries`.
    ///
    /// @param writer       a writer whose schema is [#dtype(Schema, DictionaryProvider)] of the batch's schema
    /// @param batch        the rows to write
    /// @param dictionaries the dictionaries of the batch's encoded columns, or `null` when it has none
    /// @throws IOException              if the writer fails to write
    /// @throws IllegalArgumentException if a column has no Vortex import
    public static void write(VortexWriter writer, VectorSchemaRoot batch, DictionaryProvider dictionaries)
            throws IOException {
        Map<ColumnName, Object> columns = new LinkedHashMap<>();
        for (FieldVector vector : batch.getFieldVectors()) {
            Field field = vector.getField();
            DType dtype = dtype(field, dictionaries);
            columns.put(ColumnName.of(field.getName()),
                    ColumnImporter.carrier(vector, dtype, batch.getRowCount(), dictionaries));
        }
        writer.writeChunk(columns);
    }

    /// Writes a whole Arrow stream as one Vortex file, Rust's writer shape: the schema comes from
    /// the stream, each batch is written as it is loaded, and the file is finished at the end.
    ///
    /// When the stream or a batch fails, the file is left unfinished, without the trailer a reader
    /// needs, rather than finished with the batches before the failure.
    ///
    /// @param stream  the Arrow stream, also the provider of its dictionaries; the caller closes it
    /// @param out     the channel the file is written to; the caller closes it
    /// @param options the write options
    /// @return the summary of the finished file
    /// @throws IOException              if the stream fails to load or the writer fails to write
    /// @throws IllegalArgumentException if a column has no Vortex import
    public static WriteSummary write(ArrowReader stream, WritableByteChannel out, WriteOptions options)
            throws IOException {
        VectorSchemaRoot root = stream.getVectorSchemaRoot();
        // not try-with-resources: close() finishes the file, and a failed stream must not leave a
        // readable file of its first batches. Unfinished, it has no trailer, as a failed Rust write.
        // The writer holds no native memory, so an unfinished one needs no release.
        @SuppressWarnings("resource")
        VortexWriter writer = VortexWriter.create(out, dtype(root.getSchema(), stream), options);
        while (stream.loadNextBatch()) {
            write(writer, root, stream);
        }
        return writer.finish();
    }

    static DType dtype(Field field, DictionaryProvider dictionaries) {
        boolean nullable = field.isNullable();
        DictionaryEncoding encoding = field.getDictionary();
        if (encoding != null) {
            // Rust's from_arrow_data_type: a dictionary imports as its values' type
            // ... keeping the field's own metadata, so an extension name still applies (Rust's
            // from_arrow_field recurses on field.with_data_type(value_type))
            Field values = dictionary(dictionaries, encoding).getVector().getField();
            return dtype(new Field(field.getName(), new FieldType(nullable, values.getType(), null,
                    field.getMetadata()), values.getChildren()), null);
        }
        ArrowType type = field.getType();
        String extension = field.getMetadata().get(EXTENSION_NAME);
        if (type instanceof ArrowType.ExtensionType ext) {
            extension = ext.extensionName();
            type = ext.storageType();
        }
        if (extension != null) {
            DType imported = extension(extension, field, type, nullable);
            if (imported != null) {
                return imported;
            }
        }
        return storage(field, type, nullable);
    }

    static Dictionary dictionary(DictionaryProvider dictionaries, DictionaryEncoding encoding) {
        if (dictionaries == null) {
            throw new IllegalArgumentException("a dictionary-encoded field needs its DictionaryProvider");
        }
        Dictionary dictionary = dictionaries.lookup(encoding.getId());
        if (dictionary == null) {
            throw new IllegalArgumentException("no dictionary with id " + encoding.getId());
        }
        return dictionary;
    }

    /// The import plugins (`arrow.uuid`, `arrow.json`, `geoarrow.*`), then a field naming a
    /// well-known Vortex id; `null` for any other name, which imports as plain storage.
    private static DType extension(String name, Field field, ArrowType type, boolean nullable) {
        String metadata = field.getMetadata().get(EXTENSION_METADATA);
        switch (name) {
            case "arrow.uuid" -> {
                if (!(type instanceof ArrowType.FixedSizeBinary fsb) || fsb.getByteWidth() != 16) {
                    throw new IllegalArgumentException("arrow.uuid storage must be FixedSizeBinary(16), got " + type);
                }
                return new DType.Extension(ExtensionId.VORTEX_UUID,
                        new DType.FixedSizeList(new DType.Primitive(PType.U8, false), 16, nullable),
                        OpaqueMetadata.EMPTY, nullable);
            }
            case "arrow.json" -> {
                return new DType.Extension(ExtensionId.VORTEX_JSON, storage(field, type, nullable),
                        OpaqueMetadata.EMPTY, nullable);
            }
            case "arrow.parquet.variant" ->
                    throw new IllegalArgumentException("no Arrow import yet for arrow.parquet.variant");
            default -> {
                // geoarrow.* below, then the fallback
            }
        }
        ExtensionId geometry = geometry(name);
        if (geometry != null) {
            return new DType.Extension(geometry, storage(field, type, nullable), spatialMetadata(metadata), nullable);
        }
        if (!(ExtensionId.parse(name) instanceof ExtensionId.WellKnown known)) {
            return null;
        }
        // Rust's ext_metadata: no metadata is empty, base64 only when the encoding key says so
        ExtensionMetadata parsed = ExtensionMetadataParser.parse(known,
                MemorySegment.ofArray(metadataBytes(field, name, metadata)));
        DType storage = storage(field, type, nullable);
        if (storage instanceof DType.Extension temporal) {
            // a temporal Arrow type already imports as its extension; the named one must agree
            if (!temporal.extensionId().equals(known) || !temporal.metadata().equals(parsed)) {
                throw new IllegalArgumentException("field '" + field.getName() + "' names " + name + " " + parsed
                        + " but its Arrow type " + type + " imports as " + temporal.extensionId() + " "
                        + temporal.metadata());
            }
            return temporal;
        }
        DType.Extension imported = new DType.Extension(known, storage, parsed, nullable);
        known.validate(imported);
        return imported;
    }

    private static byte[] metadataBytes(Field field, String name, String metadata) {
        if (metadata == null) {
            return new byte[0];
        }
        String encoding = field.getMetadata().get(METADATA_ENCODING);
        if (encoding == null) {
            return metadata.getBytes(StandardCharsets.UTF_8);
        }
        if (!"base64".equals(encoding)) {
            throw new IllegalArgumentException("field '" + field.getName() + "': unknown " + METADATA_ENCODING
                    + " " + encoding);
        }
        try {
            return Base64.getDecoder().decode(metadata);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("field '" + field.getName() + "': " + name
                    + " metadata is not base64", e);
        }
    }

    private static ExtensionId geometry(String name) {
        return switch (name) {
            case "geoarrow.wkb" -> ExtensionId.VORTEX_ST_WKB;
            case "geoarrow.point" -> ExtensionId.VORTEX_ST_POINT;
            case "geoarrow.box" -> ExtensionId.VORTEX_ST_BOX;
            case "geoarrow.linestring" -> ExtensionId.VORTEX_ST_LINESTRING;
            case "geoarrow.multipoint" -> ExtensionId.VORTEX_ST_MULTIPOINT;
            case "geoarrow.polygon" -> ExtensionId.VORTEX_ST_POLYGON;
            case "geoarrow.multilinestring" -> ExtensionId.VORTEX_ST_MULTILINESTRING;
            case "geoarrow.multipolygon" -> ExtensionId.VORTEX_ST_MULTIPOLYGON;
            default -> null;
        };
    }

    /// GeoArrow's `{"crs": "..."}` back into Rust's `SpatialMetadataProto`; no CRS is empty
    /// metadata, as [ArrowExport] reads it.
    private static ExtensionMetadata spatialMetadata(String json) {
        if (json == null || json.isEmpty()) {
            return OpaqueMetadata.EMPTY;
        }
        JsonNode crs;
        try {
            crs = JSON.readTree(json).get("crs");
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("malformed GeoArrow metadata: " + json, e);
        }
        if (crs == null || crs.isNull()) {
            return OpaqueMetadata.EMPTY;
        }
        // a string CRS as it is; a PROJJSON object kept as its JSON text
        String value = crs.isTextual() ? crs.asText() : crs.toString();
        return new OpaqueMetadata(MemorySegment.ofArray(new ProtoSpatialMetadata(value).encode()));
    }

    /// Rust's `from_arrow_data_type`.
    private static DType storage(Field field, ArrowType type, boolean nullable) {
        return switch (type) {
            // Rust's DType::Null carries no nullability; vortex-java reads every null column as nullable
            case ArrowType.Null _ -> new DType.Null(true);
            case ArrowType.Bool _ -> new DType.Bool(nullable);
            case ArrowType.Int i -> new DType.Primitive(intPType(i), nullable);
            case ArrowType.FloatingPoint f -> new DType.Primitive(switch (f.getPrecision()) {
                case HALF -> PType.F16;
                case SINGLE -> PType.F32;
                case DOUBLE -> PType.F64;
            }, nullable);
            case ArrowType.Decimal d -> new DType.Decimal((byte) d.getPrecision(), (byte) d.getScale(), nullable);
            case ArrowType.Utf8 _, ArrowType.LargeUtf8 _, ArrowType.Utf8View _ -> new DType.Utf8(nullable);
            case ArrowType.Binary _, ArrowType.LargeBinary _, ArrowType.BinaryView _ -> new DType.Binary(nullable);
            case ArrowType.Date d -> switch (d.getUnit()) {
                case DAY -> temporal(ExtensionId.VORTEX_DATE, PType.I32, new TimeUnitMetadata(TimeUnit.Days), nullable);
                case MILLISECOND -> temporal(ExtensionId.VORTEX_DATE, PType.I64,
                        new TimeUnitMetadata(TimeUnit.Milliseconds), nullable);
            };
            case ArrowType.Time t -> temporal(ExtensionId.VORTEX_TIME, t.getBitWidth() == 32 ? PType.I32 : PType.I64,
                    new TimeUnitMetadata(unit(t.getUnit())), nullable);
            case ArrowType.Timestamp t -> temporal(ExtensionId.VORTEX_TIMESTAMP, PType.I64,
                    new TimestampMetadata(unit(t.getUnit()), t.getTimezone()), nullable);
            case ArrowType.Duration d -> temporal(ExtensionId.VORTEX_DURATION, PType.I64,
                    new TimeUnitMetadata(unit(d.getUnit())), nullable);
            case ArrowType.List _, ArrowType.LargeList _, ArrowType.ListView _, ArrowType.LargeListView _ ->
                    new DType.List(dtype(onlyChild(field), null), nullable);
            case ArrowType.FixedSizeList l -> new DType.FixedSizeList(dtype(onlyChild(field), null), l.getListSize(),
                    nullable);
            case ArrowType.Struct _ -> {
                DType.Struct fields = dtype(new Schema(field.getChildren()), null);
                yield new DType.Struct(fields.fieldNames(), fields.fieldTypes(), nullable);
            }
            case ArrowType.Map m -> map(field, m, nullable);
            case ArrowType.RunEndEncoded _ -> {
                // Rust's from_arrow_data_type: the values' type; children are run_ends, values
                if (field.getChildren().size() != 2) {
                    throw new IllegalArgumentException("run-end encoded field '" + field.getName()
                            + "' must have run_ends and values children");
                }
                yield withNullable(dtype(field.getChildren().get(1), null), nullable);
            }
            default -> throw new IllegalArgumentException("Arrow data type not supported: " + type);
        };
    }

    private static PType intPType(ArrowType.Int i) {
        return switch (i.getBitWidth()) {
            case 8 -> i.getIsSigned() ? PType.I8 : PType.U8;
            case 16 -> i.getIsSigned() ? PType.I16 : PType.U16;
            case 32 -> i.getIsSigned() ? PType.I32 : PType.U32;
            case 64 -> i.getIsSigned() ? PType.I64 : PType.U64;
            default -> throw new IllegalArgumentException("Arrow data type not supported: " + i);
        };
    }

    private static DType.Extension temporal(ExtensionId id, PType storage, ExtensionMetadata metadata, boolean nullable) {
        return new DType.Extension(id, new DType.Primitive(storage, nullable), metadata, nullable);
    }

    private static TimeUnit unit(org.apache.arrow.vector.types.TimeUnit unit) {
        return switch (unit) {
            case SECOND -> TimeUnit.Seconds;
            case MILLISECOND -> TimeUnit.Milliseconds;
            case MICROSECOND -> TimeUnit.Microseconds;
            case NANOSECOND -> TimeUnit.Nanoseconds;
        };
    }

    private static Field onlyChild(Field field) {
        if (field.getChildren().size() != 1) {
            throw new IllegalArgumentException("list field '" + field.getName() + "' must have one child");
        }
        return field.getChildren().getFirst();
    }

    /// Rust's checks: a non-nullable entries struct of exactly a non-nullable key and a value.
    private static DType map(Field field, ArrowType.Map type, boolean nullable) {
        Field entries = onlyChild(field);
        if (entries.isNullable()) {
            throw new IllegalArgumentException("Arrow map entries field must be non-nullable");
        }
        if (!(entries.getType() instanceof ArrowType.Struct)) {
            throw new IllegalArgumentException("Arrow map entries field must have Struct type, got "
                    + entries.getType());
        }
        if (entries.getChildren().size() != 2) {
            throw new IllegalArgumentException("Arrow map entries struct must contain exactly two fields");
        }
        Field key = entries.getChildren().get(0);
        if (key.isNullable()) {
            throw new IllegalArgumentException("Arrow map key field must be non-nullable");
        }
        return new DType.Map(dtype(key, null), dtype(entries.getChildren().get(1), null), type.getKeysSorted(),
                nullable);
    }

    private static DType withNullable(DType dtype, boolean nullable) {
        if (dtype.nullable() == nullable) {
            return dtype;
        }
        return switch (dtype) {
            case DType.Null _ -> new DType.Null(nullable);
            case DType.Bool _ -> new DType.Bool(nullable);
            case DType.Primitive p -> new DType.Primitive(p.ptype(), nullable);
            case DType.Decimal d -> new DType.Decimal(d.precision(), d.scale(), nullable);
            case DType.Utf8 _ -> new DType.Utf8(nullable);
            case DType.Binary _ -> new DType.Binary(nullable);
            case DType.List l -> new DType.List(l.elementType(), nullable);
            case DType.FixedSizeList l -> new DType.FixedSizeList(l.elementType(), l.fixedSize(), nullable);
            case DType.Struct s -> new DType.Struct(s.fieldNames(), s.fieldTypes(), nullable);
            case DType.Map m -> new DType.Map(m.keyType(), m.valueType(), m.keysSorted(), nullable);
            case DType.Extension e -> new DType.Extension(e.extensionId(), withNullable(e.storageDType(), nullable),
                    e.metadata(), nullable);
            default -> throw new VortexException("no nullability change for " + dtype);
        };
    }
}
