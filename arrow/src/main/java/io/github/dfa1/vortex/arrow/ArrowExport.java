package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import io.github.dfa1.vortex.core.model.TimestampMetadata;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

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
/// | `List(e)` | `List` of an `item` field of `e`'s type |
/// | `FixedSizeList(e, n)` | `FixedSizeList(n)` of an `item` field of `e`'s type |
/// | `Struct` | `Struct`, one child per field |
/// | `Utf8` | `Utf8View` |
/// | `Binary` | `BinaryView` |
/// | `vortex.json` | its storage, Arrow extension `arrow.json` |
/// | `vortex.uuid` | Arrow Java's `UuidType`: `arrow.uuid` over `FixedSizeBinary(16)` |
/// | `vortex.st.wkb`, `vortex.st.point` without a CRS | their storage, `geoarrow.wkb`, `geoarrow.point` |
/// | any other extension | its storage, `ARROW:extension:name` the Vortex id, its metadata in base64 |
///
/// Extensions follow the Arrow plugins vortex-jni's session registers, and Rust's
/// `to_arrow_storage_field` for the rest. Strings export as views, as Rust does, never as
/// dictionaries: a dictionary column becomes one 16-byte view per row gathered from its values'
/// views. Any other dtype (`Map`, `Variant`, `Union`, the other geometries, a geometry with a CRS) is
/// rejected with an [IllegalArgumentException] until its export is added.
///
/// Values are copied out of the Vortex chunk into buffers of the caller's [BufferAllocator], so the
/// Arrow vectors outlive the chunk and the reader; the caller closes them.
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
        return new Field(name, new FieldType(dtype.nullable(), arrowType(dtype), null), children(dtype));
    }

    private static boolean temporal(ExtensionId id) {
        return ExtensionId.VORTEX_DATE.equals(id) || ExtensionId.VORTEX_TIME.equals(id)
                || ExtensionId.VORTEX_TIMESTAMP.equals(id);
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
                case VORTEX_ST_WKB, VORTEX_ST_POINT -> {
                    // ponytail: geoarrow's JSON metadata is only written empty; a CRS (in the protobuf
                    // metadata) and the other geometries' GeoArrow layouts wait for a file that has them
                    if (!(dtype.metadata() instanceof OpaqueMetadata(MemorySegment bytes)) || bytes.byteSize() > 0) {
                        throw new IllegalArgumentException("no Arrow export yet for " + known.id() + " with a CRS");
                    }
                    String geoArrow = known == ExtensionId.VORTEX_ST_WKB ? "geoarrow.wkb" : "geoarrow.point";
                    return withMetadata(field(name, storage), Map.of(EXTENSION_NAME, geoArrow));
                }
                case VORTEX_ST_LINESTRING, VORTEX_ST_POLYGON, VORTEX_ST_MULTIPOINT, VORTEX_ST_MULTILINESTRING,
                     VORTEX_ST_MULTIPOLYGON, VORTEX_ST_BOX ->
                        throw new IllegalArgumentException("no Arrow export yet for " + known.id());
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
        root.setRowCount(Math.toIntExact(chunk.rowCount()));
        return root;
    }

    /// Scans a file into an Arrow stream, one batch per chunk the scan yields. Projection, filter
    /// and row limit come from `options` and run on the encoded data, before anything reaches
    /// Arrow. Closing the stream closes the scan, not the reader.
    ///
    /// @param reader    the open file
    /// @param options   the scan to run
    /// @param allocator the allocator for the Arrow buffers
    /// @return the Arrow stream; the caller closes it
    /// @throws IllegalArgumentException if a projected column's dtype has no Arrow export
    public static ArrowReader reader(VortexReader reader, ScanOptions options, BufferAllocator allocator) {
        Schema schema = projectedSchema((DType.Struct) reader.dtype(), options.columns());
        return new ScanArrowReader(reader.scan(options), schema, allocator);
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
            return switch (unit) {
                case Seconds -> new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.SECOND, 32);
                case Milliseconds -> new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.MILLISECOND, 32);
                case Microseconds -> new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.MICROSECOND, 64);
                case Nanoseconds -> new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.NANOSECOND, 64);
                case Days -> throw new IllegalArgumentException("vortex.time has no time unit " + unit);
            };
        }
        if (ExtensionId.VORTEX_TIMESTAMP.equals(dtype.extensionId()) && dtype.metadata() instanceof TimestampMetadata ts) {
            return new ArrowType.Timestamp(arrowUnit(ts.unit()), ts.timezone());
        }
        throw new IllegalArgumentException("no Arrow export for extension " + dtype.extensionId() + " yet");
    }

    private static org.apache.arrow.vector.types.TimeUnit arrowUnit(TimeUnit unit) {
        return switch (unit) {
            case Seconds -> org.apache.arrow.vector.types.TimeUnit.SECOND;
            case Milliseconds -> org.apache.arrow.vector.types.TimeUnit.MILLISECOND;
            case Microseconds -> org.apache.arrow.vector.types.TimeUnit.MICROSECOND;
            case Nanoseconds -> org.apache.arrow.vector.types.TimeUnit.NANOSECOND;
            case Days -> throw new IllegalArgumentException("vortex.timestamp has no time unit " + unit);
        };
    }
}
