package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import io.github.dfa1.vortex.core.model.TimestampMetadata;
import io.github.dfa1.vortex.core.proto.ProtoSpatialMetadata;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.IntervalUnit;
import org.apache.arrow.vector.types.UnionMode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.MemorySegment;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The Arrow → Vortex dtype mapping, row by row against Rust's `from_arrow_data_type` at the pinned
/// tag, and the fields Rust refuses.
class ArrowImportTest {

    private static final ArrowType F64 = new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);

    static Stream<Arguments> mapping() {
        return Stream.of(
                Arguments.of(ArrowType.Null.INSTANCE, new DType.Null(true)),
                Arguments.of(ArrowType.Bool.INSTANCE, new DType.Bool(true)),
                Arguments.of(new ArrowType.Int(8, true), new DType.Primitive(PType.I8, true)),
                Arguments.of(new ArrowType.Int(16, false), new DType.Primitive(PType.U16, true)),
                Arguments.of(new ArrowType.Int(32, true), new DType.Primitive(PType.I32, true)),
                Arguments.of(new ArrowType.Int(64, false), new DType.Primitive(PType.U64, true)),
                Arguments.of(new ArrowType.FloatingPoint(FloatingPointPrecision.HALF), new DType.Primitive(PType.F16, true)),
                Arguments.of(new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE), new DType.Primitive(PType.F32, true)),
                Arguments.of(F64, new DType.Primitive(PType.F64, true)),
                Arguments.of(new ArrowType.Decimal(10, 2, 128), new DType.Decimal((byte) 10, (byte) 2, true)),
                Arguments.of(new ArrowType.Decimal(50, 3, 256), new DType.Decimal((byte) 50, (byte) 3, true)),
                Arguments.of(ArrowType.Utf8.INSTANCE, new DType.Utf8(true)),
                Arguments.of(ArrowType.LargeUtf8.INSTANCE, new DType.Utf8(true)),
                Arguments.of(ArrowType.Utf8View.INSTANCE, new DType.Utf8(true)),
                Arguments.of(ArrowType.Binary.INSTANCE, new DType.Binary(true)),
                Arguments.of(ArrowType.LargeBinary.INSTANCE, new DType.Binary(true)),
                Arguments.of(ArrowType.BinaryView.INSTANCE, new DType.Binary(true)),
                Arguments.of(new ArrowType.Date(DateUnit.DAY),
                        temporal(ExtensionId.VORTEX_DATE, PType.I32, new TimeUnitMetadata(TimeUnit.Days))),
                Arguments.of(new ArrowType.Date(DateUnit.MILLISECOND),
                        temporal(ExtensionId.VORTEX_DATE, PType.I64, new TimeUnitMetadata(TimeUnit.Milliseconds))),
                Arguments.of(new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.SECOND, 32),
                        temporal(ExtensionId.VORTEX_TIME, PType.I32, new TimeUnitMetadata(TimeUnit.Seconds))),
                Arguments.of(new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.NANOSECOND, 64),
                        temporal(ExtensionId.VORTEX_TIME, PType.I64, new TimeUnitMetadata(TimeUnit.Nanoseconds))),
                Arguments.of(new ArrowType.Timestamp(org.apache.arrow.vector.types.TimeUnit.MICROSECOND, "UTC"),
                        temporal(ExtensionId.VORTEX_TIMESTAMP, PType.I64,
                                new TimestampMetadata(TimeUnit.Microseconds, "UTC"))),
                Arguments.of(new ArrowType.Timestamp(org.apache.arrow.vector.types.TimeUnit.SECOND, null),
                        temporal(ExtensionId.VORTEX_TIMESTAMP, PType.I64, new TimestampMetadata(TimeUnit.Seconds, null))),
                Arguments.of(new ArrowType.Duration(org.apache.arrow.vector.types.TimeUnit.MILLISECOND),
                        temporal(ExtensionId.VORTEX_DURATION, PType.I64, new TimeUnitMetadata(TimeUnit.Milliseconds))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mapping")
    void mapsALeafAsRustDoes(ArrowType arrow, DType expected) {
        // Given
        Schema schema = new Schema(List.of(Field.nullable("c", arrow)));

        // When
        DType.Struct result = ArrowImport.dtype(schema);

        // Then
        assertThat(result).isEqualTo(new DType.Struct(List.of(ColumnName.of("c")), List.of(expected), false));
    }

    @Test
    void takesNullabilityFromTheField() {
        // Given
        Schema schema = new Schema(List.of(Field.notNullable("c", new ArrowType.Int(32, true))));

        // When
        DType result = ArrowImport.dtype(schema).fieldTypes().getFirst();

        // Then
        assertThat(result).isEqualTo(DTypes.I32);
    }

    @Test
    void mapsEveryListLayoutToOneList() {
        // Given: List, LargeList, ListView and LargeListView of the same element
        Field item = Field.nullable("item", new ArrowType.Int(32, true));
        Schema schema = new Schema(List.of(
                new Field("a", FieldType.nullable(ArrowType.List.INSTANCE), List.of(item)),
                new Field("b", FieldType.nullable(ArrowType.LargeList.INSTANCE), List.of(item)),
                new Field("c", FieldType.nullable(ArrowType.ListView.INSTANCE), List.of(item)),
                new Field("d", FieldType.nullable(ArrowType.LargeListView.INSTANCE), List.of(item))));

        // When
        List<DType> result = ArrowImport.dtype(schema).fieldTypes();

        // Then
        DType expected = new DType.List(new DType.Primitive(PType.I32, true), true);
        assertThat(result).containsExactly(expected, expected, expected, expected);
    }

    @Test
    void mapsNestedTypes() {
        // Given
        Schema schema = new Schema(List.of(
                new Field("fsl", FieldType.notNullable(new ArrowType.FixedSizeList(3)),
                        List.of(Field.notNullable("item", F64))),
                new Field("s", FieldType.nullable(ArrowType.Struct.INSTANCE),
                        List.of(Field.notNullable("x", F64))),
                map(true, false, false)));

        // When
        List<DType> result = ArrowImport.dtype(schema).fieldTypes();

        // Then
        assertThat(result).containsExactly(
                new DType.FixedSizeList(DTypes.F64, 3, false),
                new DType.Struct(List.of(ColumnName.of("x")), List.of(DTypes.F64), true),
                new DType.Map(DTypes.UTF8, new DType.Primitive(PType.I64, true), true, true));
    }

    @Test
    void mapsARunEndEncodedFieldToItsValues() {
        // Given
        Field ree = new Field("r", FieldType.nullable(new ArrowType.RunEndEncoded()), List.of(
                Field.notNullable("run_ends", new ArrowType.Int(32, true)),
                Field.nullable("values", ArrowType.Utf8.INSTANCE)));

        // When
        DType result = ArrowImport.dtype(new Schema(List.of(ree))).fieldTypes().getFirst();

        // Then
        assertThat(result).isEqualTo(new DType.Utf8(true));
    }

    @Test
    void mapsTheExtensionPlugins() {
        // Given
        Schema schema = new Schema(List.of(
                Field.nullable("u", UuidType.INSTANCE),
                extension("j", ArrowType.Utf8.INSTANCE, "arrow.json", ""),
                extension("g", ArrowType.Binary.INSTANCE, "geoarrow.wkb", "{\"crs\":\"EPSG:4326\"}"),
                extension("g2", ArrowType.Binary.INSTANCE, "geoarrow.wkb", null)));

        // When
        List<DType> result = ArrowImport.dtype(schema).fieldTypes();

        // Then
        assertThat(result).containsExactly(
                new DType.Extension(ExtensionId.VORTEX_UUID,
                        new DType.FixedSizeList(DTypes.U8, 16, true), OpaqueMetadata.EMPTY, true),
                new DType.Extension(ExtensionId.VORTEX_JSON, new DType.Utf8(true), OpaqueMetadata.EMPTY, true),
                new DType.Extension(ExtensionId.VORTEX_ST_WKB, new DType.Binary(true),
                        new OpaqueMetadata(MemorySegment.ofArray(new ProtoSpatialMetadata("EPSG:4326").encode())), true),
                new DType.Extension(ExtensionId.VORTEX_ST_WKB, new DType.Binary(true), OpaqueMetadata.EMPTY, true));
    }

    @Test
    void keepsAPROJJSONCrsAsItsJsonText() {
        // Given: GeoArrow also allows the CRS as a PROJJSON object
        Schema schema = new Schema(List.of(
                extension("g", ArrowType.Binary.INSTANCE, "geoarrow.wkb", "{\"crs\":{\"id\":{\"code\":4326}}}")));

        // When
        DType.Extension result = (DType.Extension) ArrowImport.dtype(schema).fieldTypes().getFirst();

        // Then
        assertThat(result.metadata()).isEqualTo(new OpaqueMetadata(MemorySegment.ofArray(
                new ProtoSpatialMetadata("{\"id\":{\"code\":4326}}").encode())));
    }

    @Test
    void importsAFieldNamingAWellKnownVortexIdAsThatExtension() {
        // Given: what ArrowExport writes for an extension without an Arrow plugin (json's metadata is empty)
        byte[] metadata = {};
        Field field = new Field("e", new FieldType(true, ArrowType.Utf8.INSTANCE, null, Map.of(
                "ARROW:extension:name", "vortex.json",
                "ARROW:extension:metadata", Base64.getEncoder().encodeToString(metadata),
                "vortex:extension:metadata:encoding", "base64")), null);

        // When
        DType result = ArrowImport.dtype(new Schema(List.of(field))).fieldTypes().getFirst();

        // Then
        assertThat(result).isEqualTo(new DType.Extension(ExtensionId.VORTEX_JSON, new DType.Utf8(true),
                new OpaqueMetadata(MemorySegment.ofArray(metadata)), true));
    }

    @Test
    void importsAnUnknownExtensionAsItsStorage() {
        // Given: Rust imports an id its session does not know as plain storage
        Field field = extension("e", ArrowType.Utf8.INSTANCE, "acme.thing", "AQI=");

        // When
        DType result = ArrowImport.dtype(new Schema(List.of(field))).fieldTypes().getFirst();

        // Then
        assertThat(result).isEqualTo(new DType.Utf8(true));
    }

    @Test
    void importsAWellKnownIdWithoutMetadataAsThatExtension() {
        // Given: Rust's decode_arrow_ext_metadata takes no metadata as empty bytes
        Field field = extension("u", new ArrowType.FixedSizeList(16), "vortex.uuid", null);
        Field withChild = new Field(field.getName(), field.getFieldType(),
                List.of(Field.notNullable("item", new ArrowType.Int(8, false))));

        // When
        DType result = ArrowImport.dtype(new Schema(List.of(withChild))).fieldTypes().getFirst();

        // Then
        assertThat(result).isEqualTo(new DType.Extension(ExtensionId.VORTEX_UUID,
                new DType.FixedSizeList(DTypes.U8, 16, true), new OpaqueMetadata(MemorySegment.ofArray(new byte[0])), true));
    }

    @Test
    void takesMetadataWithoutAnEncodingKeyAsUtf8() {
        // Given: Rust base64-decodes only when vortex:extension:metadata:encoding says so; tag 2 is milliseconds
        Field field = extension("t", new ArrowType.Int(64, true), "vortex.timestamp", "\u0002\u0000\u0000");

        // When
        DType result = ArrowImport.dtype(new Schema(List.of(field))).fieldTypes().getFirst();

        // Then
        assertThat(result).isEqualTo(new DType.Extension(ExtensionId.VORTEX_TIMESTAMP,
                new DType.Primitive(PType.I64, true), new TimestampMetadata(TimeUnit.Milliseconds, null), true));
    }

    @Test
    void keepsTheExtensionOfADictionaryEncodedField() {
        // Given: an arrow.json column whose strings are dictionary-encoded
        DictionaryEncoding encoding = new DictionaryEncoding(1L, false, new ArrowType.Int(32, true));
        Field field = new Field("j", new FieldType(true, new ArrowType.Int(32, true), encoding,
                Map.of("ARROW:extension:name", "arrow.json")), null);
        try (BufferAllocator allocator = new RootAllocator();
             VarCharVector values = new VarCharVector("j", allocator)) {
            DictionaryProvider provider = new DictionaryProvider.MapDictionaryProvider(new Dictionary(values, encoding));

            // When
            DType result = ArrowImport.dtype(new Schema(List.of(field)), provider).fieldTypes().getFirst();

            // Then
            assertThat(result).isEqualTo(new DType.Extension(ExtensionId.VORTEX_JSON, new DType.Utf8(true),
                    OpaqueMetadata.EMPTY, true));
        }
    }

    static Stream<Arguments> refused() {
        return Stream.of(
                Arguments.of(Field.nullable("u", new ArrowType.Union(UnionMode.Sparse, new int[0])), "not supported"),
                Arguments.of(Field.nullable("i", new ArrowType.Interval(IntervalUnit.DAY_TIME)), "not supported"),
                Arguments.of(Field.nullable("b", new ArrowType.FixedSizeBinary(4)), "not supported"),
                Arguments.of(extension("u", new ArrowType.FixedSizeBinary(8), "arrow.uuid", null), "FixedSizeBinary(16)"),
                Arguments.of(new Field("v", new FieldType(true, ArrowType.Struct.INSTANCE, null,
                        Map.of("ARROW:extension:name", "arrow.parquet.variant")), List.of()), "arrow.parquet.variant"),
                Arguments.of(map(false, true, false), "entries field must be non-nullable"),
                Arguments.of(map(false, false, true), "key field must be non-nullable"),
                Arguments.of(extension("g", ArrowType.Binary.INSTANCE, "geoarrow.wkb", "{not json"), "malformed GeoArrow"),
                Arguments.of(base64("e", ArrowType.Utf8.INSTANCE, "vortex.json", "%%"), "not base64"),
                Arguments.of(new Field("e", new FieldType(true, ArrowType.Utf8.INSTANCE, null, Map.of(
                        "ARROW:extension:name", "vortex.json", "ARROW:extension:metadata", "",
                        "vortex:extension:metadata:encoding", "hex")), null), "unknown"),
                // the named unit must be the Arrow type's: seconds named over a millisecond timestamp
                Arguments.of(base64("t", new ArrowType.Timestamp(org.apache.arrow.vector.types.TimeUnit.MILLISECOND, null),
                        "vortex.timestamp", Base64.getEncoder().encodeToString(new byte[]{3, 0, 0})), "imports as"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("refused")
    void refusesWhatRustRefuses(Field field, String message) {
        // Given
        Schema schema = new Schema(List.of(field));

        // When / Then
        assertThatThrownBy(() -> ArrowImport.dtype(schema))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
    }

    @Test
    void refusesADictionaryFieldWithoutItsProvider() {
        // Given
        Field field = new Field("d", new FieldType(true, new ArrowType.Int(32, true),
                new DictionaryEncoding(1, false, null)), null);

        // When / Then
        assertThatThrownBy(() -> ArrowImport.dtype(new Schema(List.of(field))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DictionaryProvider");
    }

    private static DType.Extension temporal(ExtensionId id, PType storage,
                                            io.github.dfa1.vortex.core.model.ExtensionMetadata metadata) {
        return new DType.Extension(id, new DType.Primitive(storage, true), metadata, true);
    }

    private static Field extension(String name, ArrowType type, String extension, String metadata) {
        Map<String, String> meta = metadata == null
                ? Map.of("ARROW:extension:name", extension)
                : Map.of("ARROW:extension:name", extension, "ARROW:extension:metadata", metadata);
        return new Field(name, new FieldType(true, type, null, meta), null);
    }

    private static Field base64(String name, ArrowType type, String extension, String metadata) {
        return new Field(name, new FieldType(true, type, null, Map.of("ARROW:extension:name", extension,
                "ARROW:extension:metadata", metadata, "vortex:extension:metadata:encoding", "base64")), null);
    }

    private static Field map(boolean keysSorted, boolean nullableEntries, boolean nullableKey) {
        return new Field("m", FieldType.nullable(new ArrowType.Map(keysSorted)), List.of(
                new Field("entries", new FieldType(nullableEntries, ArrowType.Struct.INSTANCE, null), List.of(
                        new Field("key", new FieldType(nullableKey, ArrowType.Utf8.INSTANCE, null), null),
                        Field.nullable("value", new ArrowType.Int(64, true))))));
    }
}
