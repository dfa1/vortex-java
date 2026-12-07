package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.TimeDtype;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import io.github.dfa1.vortex.core.model.TimestampDtype;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.TimeMilliVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ViewVarBinaryVector;
import org.apache.arrow.vector.ViewVarCharVector;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArrowExportTest {

    private static final ColumnName COL = ColumnName.of("c");
    // above the dictionary and compression thresholds, so the writer picks its real encodings
    private static final int ROWS = 5_000;

    @TempDir
    Path dir;

    private BufferAllocator allocator;

    @BeforeEach
    void setUp() {
        allocator = new RootAllocator();
    }

    @AfterEach
    void tearDown() {
        // closing throws if any Arrow buffer leaked, so every test also checks ownership
        allocator.close();
    }

    @ParameterizedTest
    @EnumSource(PType.class)
    void mapsEveryPtypeAsRustDoes(PType ptype) {
        // Given
        DType dtype = new DType.Primitive(ptype, false);

        // When
        var result = ArrowExport.field("x", dtype).getType();

        // Then
        assertThat(result).isEqualTo(switch (ptype) {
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
        });
    }

    @Test
    void mapsStringsToViewsAsRustDoes() {
        // Given / When: Rust's default export is a view type, never Utf8 or a dictionary
        var utf8 = ArrowExport.field("s", DTypes.UTF8);
        var binary = ArrowExport.field("b", new DType.Binary(true));

        // Then
        assertThat(utf8.getType()).isEqualTo(ArrowType.Utf8View.INSTANCE);
        assertThat(utf8.isNullable()).isFalse();
        assertThat(binary.getType()).isEqualTo(ArrowType.BinaryView.INSTANCE);
        assertThat(binary.isNullable()).isTrue();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"10, 128", "38, 128", "39, 256", "76, 256"})
    void mapsDecimalsByPrecisionAsRustDoes(int precision, int bitWidth) {
        // Given: Rust's cut is Decimal128 up to precision 38, Decimal256 past it
        DType dtype = new DType.Decimal((byte) precision, (byte) 2, false);

        // When
        var result = ArrowExport.field("d", dtype).getType();

        // Then
        assertThat(result).isEqualTo(new ArrowType.Decimal(precision, 2, bitWidth));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {9, 18, 30, 50})
    void decimalsKeepTheirValuesAndNulls(int precision) throws IOException {
        // Given: negative and positive values, the largest the precision allows, and nulls. Precision
        // 18 and below take the long path, 30 a 128-bit and 50 a 256-bit value with sign extension
        BigDecimal max = new BigDecimal(BigInteger.TEN.pow(precision).subtract(BigInteger.ONE), 2);
        BigDecimal[] values = new BigDecimal[ROWS];
        for (int i = 0; i < ROWS; i++) {
            values[i] = switch (i % 5) {
                case 0 -> null;
                case 1 -> max;
                case 2 -> max.negate();
                case 3 -> BigDecimal.valueOf(-i, 2);
                default -> BigDecimal.valueOf(i, 2);
            };
        }
        Path file = write(new DType.Decimal((byte) precision, (byte) 2, true), values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).isEqualTo(Arrays.asList((Object[]) values));
    }

    @Test
    void mapsTemporalExtensionsAsRustDoes() {
        // Given / When / Then: Rust's to_data_type_naive, the storage integer under the Arrow
        // temporal type of the same unit, the timezone kept as the file stores it
        assertThat(ArrowExport.field("d", date(TimeUnit.Days, false)).getType())
                .isEqualTo(new ArrowType.Date(DateUnit.DAY));
        assertThat(ArrowExport.field("d", date(TimeUnit.Milliseconds, false)).getType())
                .isEqualTo(new ArrowType.Date(DateUnit.MILLISECOND));
        assertThat(ArrowExport.field("t", TimeDtype.of(TimeUnit.Seconds, false)).getType())
                .isEqualTo(new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.SECOND, 32));
        assertThat(ArrowExport.field("t", TimeDtype.of(TimeUnit.Milliseconds, false)).getType())
                .isEqualTo(new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.MILLISECOND, 32));
        assertThat(ArrowExport.field("t", TimeDtype.of(TimeUnit.Microseconds, false)).getType())
                .isEqualTo(new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.MICROSECOND, 64));
        assertThat(ArrowExport.field("t", TimeDtype.of(TimeUnit.Nanoseconds, false)).getType())
                .isEqualTo(new ArrowType.Time(org.apache.arrow.vector.types.TimeUnit.NANOSECOND, 64));
        assertThat(ArrowExport.field("ts", TimestampDtype.of(TimeUnit.Microseconds, ZoneId.of("Europe/Rome"), true))
                .getType()).isEqualTo(new ArrowType.Timestamp(org.apache.arrow.vector.types.TimeUnit.MICROSECOND,
                "Europe/Rome"));
        assertThat(ArrowExport.field("ts", TimestampDtype.of(TimeUnit.Seconds, null, false)).getType())
                .isEqualTo(new ArrowType.Timestamp(org.apache.arrow.vector.types.TimeUnit.SECOND, null));
        assertThat(ArrowExport.field("d", DurationDtype.of(TimeUnit.Nanoseconds, true)).getType())
                .isEqualTo(new ArrowType.Duration(org.apache.arrow.vector.types.TimeUnit.NANOSECOND));
    }

    @Test
    void temporalValuesExportAsTheirStorageIntegers() throws IOException {
        // Given: dates, times and timestamps with nulls, before and after the epoch
        ColumnName date = ColumnName.of("date");
        ColumnName time = ColumnName.of("time");
        ColumnName ts = ColumnName.of("ts");
        List<LocalDate> dates = new ArrayList<>();
        List<LocalTime> times = new ArrayList<>();
        List<Instant> instants = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            boolean isNull = i % 9 == 0;
            dates.add(isNull ? null : LocalDate.ofEpochDay(i * 7L - 10_000));
            times.add(isNull ? null : LocalTime.ofSecondOfDay(i * 13L % 86_400));
            instants.add(isNull ? null : Instant.ofEpochSecond(i * 3_600L - 1_000_000, i * 1_000L));
        }
        DType.Struct schema = DType.structBuilder()
                .field(date, date(TimeUnit.Days, true))
                .field(time, TimeDtype.of(TimeUnit.Milliseconds, true))
                .field(ts, TimestampDtype.of(TimeUnit.Microseconds, ZoneId.of("UTC"), true))
                .build();
        Path file = dir.resolve("temporal.vortex");
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             VortexWriter writer = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            writer.writeChunk(Map.of(date, dates, time, times, ts, instants));
        }
        List<Object> result = new ArrayList<>();

        // When
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.all(), allocator)) {
            while (arrow.loadNextBatch()) {
                VectorSchemaRoot root = arrow.getVectorSchemaRoot();
                for (int i = 0; i < root.getRowCount(); i++) {
                    // the raw integers: Arrow's getObject turns a time into a LocalDateTime
                    DateDayVector days = (DateDayVector) root.getVector("date");
                    TimeMilliVector millis = (TimeMilliVector) root.getVector("time");
                    TimeStampMicroTZVector micros = (TimeStampMicroTZVector) root.getVector("ts");
                    if (days.isNull(i)) {
                        assertThat(millis.isNull(i)).isTrue();
                        assertThat(micros.isNull(i)).isTrue();
                        result.add(Arrays.asList(null, null, null));
                    } else {
                        result.add(Arrays.asList(days.get(i), millis.get(i), micros.get(i)));
                    }
                }
            }
        }

        // Then: days since the epoch, milliseconds of the day, microseconds since the epoch
        List<Object> expected = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            if (dates.get(i) == null) {
                expected.add(Arrays.asList(null, null, null));
            } else {
                Instant instant = instants.get(i);
                expected.add(Arrays.asList((int) dates.get(i).toEpochDay(),
                        (int) (times.get(i).toNanoOfDay() / 1_000_000),
                        instant.getEpochSecond() * 1_000_000 + instant.getNano() / 1_000));
            }
        }
        assertThat(result).isEqualTo(expected);
    }

    @Test
    void mapsNestedTypesAsRustDoes() {
        // Given
        DType list = new DType.List(new DType.Primitive(PType.I32, true), true);
        DType fixed = new DType.FixedSizeList(DTypes.F32, 3, false);
        DType struct = DType.structBuilder().field(ColumnName.of("x"), DTypes.I64).build();

        // When
        var listField = ArrowExport.field("l", list);
        var fixedField = ArrowExport.field("f", fixed);
        var structField = ArrowExport.field("s", struct);

        // Then: a list's element field is Rust's default "item"
        assertThat(listField.getType()).isEqualTo(ArrowType.List.INSTANCE);
        assertThat(listField.getChildren()).singleElement().satisfies(item -> {
            assertThat(item.getName()).isEqualTo("item");
            assertThat(item.isNullable()).isTrue();
            assertThat(item.getType()).isEqualTo(new ArrowType.Int(32, true));
        });
        assertThat(fixedField.getType()).isEqualTo(new ArrowType.FixedSizeList(3));
        assertThat(fixedField.getChildren()).extracting(f -> f.getName()).containsExactly("item");
        assertThat(structField.getType()).isEqualTo(ArrowType.Struct.INSTANCE);
        assertThat(structField.getChildren()).extracting(f -> f.getName()).containsExactly("x");
    }

    @Test
    void mapsANullableStructToANullableField() {
        // Given
        DType nullable = new DType.Struct(List.of(ColumnName.of("x")), List.of(DTypes.I64), true);

        // When
        var result = ArrowExport.field("s", nullable);

        // Then
        assertThat(result.getType()).isEqualTo(ArrowType.Struct.INSTANCE);
        assertThat(result.isNullable()).isTrue();
    }

    @Test
    void mapsExtensionsWithAnArrowPluginAsVortexJniDoes() {
        // Given: the plugins vortex-jni's session registers, as its Arrow schema names them (#832)
        DType point = new DType.Struct(List.of(ColumnName.of("x"), ColumnName.of("y")),
                List.of(DTypes.F64, DTypes.F64), false);

        // When
        Field json = ArrowExport.field("j", extension(ExtensionId.VORTEX_JSON, DTypes.UTF8));
        Field wkb = ArrowExport.field("g", extension(ExtensionId.VORTEX_ST_WKB, DTypes.BINARY));
        Field geo = ArrowExport.field("p", extension(ExtensionId.VORTEX_ST_POINT, point));
        Field uuid = ArrowExport.field("u", extension(ExtensionId.VORTEX_UUID,
                new DType.FixedSizeList(DTypes.U8, 16, true)));

        // Then: the storage type under the plugin's Arrow name, and uuid as Arrow Java's arrow.uuid
        assertThat(json.getType()).isEqualTo(ArrowType.Utf8View.INSTANCE);
        assertThat(json.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "arrow.json",
                "ARROW:extension:metadata", ""));
        assertThat(wkb.getType()).isEqualTo(ArrowType.BinaryView.INSTANCE);
        assertThat(wkb.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "geoarrow.wkb"));
        assertThat(geo.getType()).isEqualTo(ArrowType.Struct.INSTANCE);
        assertThat(geo.getChildren()).extracting(Field::getName).containsExactly("x", "y");
        assertThat(geo.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "geoarrow.point"));
        assertThat(uuid.getType()).isEqualTo(UuidType.INSTANCE);
        assertThat(uuid.isNullable()).isTrue();
        assertThat(uuid.getChildren()).isEmpty();
    }

    @Test
    void exportsAnExtensionWithoutAPluginAsItsStorageNamingTheVortexId() {
        // Given: an id no Arrow plugin knows, read with allowUnknown, carrying metadata bytes
        DType dtype = new DType.Extension(ExtensionId.parse("acme.money"), DTypes.I64,
                new OpaqueMetadata(MemorySegment.ofArray(new byte[]{1, 2, 3})), false);

        // When
        Field result = ArrowExport.field("m", dtype);

        // Then: Rust's to_arrow_storage_field, the metadata in base64 so an import can restore it
        assertThat(result.getType()).isEqualTo(new ArrowType.Int(64, true));
        assertThat(result.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "acme.money",
                "ARROW:extension:metadata", "AQID", "vortex:extension:metadata:encoding", "base64"));
    }

    @Test
    void writesAGeometryCrsAsGeoArrowJson() {
        // Given: Rust's SpatialMetadataProto, field 1 the CRS, with a quote and a non-ASCII letter
        byte[] crs = "EPSG:4326 \"q\" é".getBytes(StandardCharsets.UTF_8);
        byte[] proto = new byte[crs.length + 2];
        proto[0] = 0x0a;
        proto[1] = (byte) crs.length;
        System.arraycopy(crs, 0, proto, 2, crs.length);
        DType dtype = new DType.Extension(ExtensionId.VORTEX_ST_WKB, DTypes.BINARY,
                new OpaqueMetadata(MemorySegment.ofArray(proto)), false);

        // When
        Field result = ArrowExport.field("g", dtype);

        // Then: GeoArrow's JSON as vortex-jni writes it, the CRS a JSON string escaped by serde_json
        assertThat(result.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "geoarrow.wkb",
                "ARROW:extension:metadata", "{\"crs\":\"EPSG:4326 \\\"q\\\" é\"}"));
    }

    @Test
    void rejectsMalformedGeometryMetadata() {
        // Given: field 1 declares nine bytes of CRS and holds none, as a crafted file can
        DType dtype = new DType.Extension(ExtensionId.VORTEX_ST_WKB, DTypes.BINARY,
                new OpaqueMetadata(MemorySegment.ofArray(new byte[]{10, 9})), false);

        // When / Then
        assertThatThrownBy(() -> ArrowExport.field("g", dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("malformed vortex.st.wkb metadata");
    }

    @Test
    void namesGeometryListsAsGeoArrowDoes() {
        // Given: a multipolygon, three lists over the coordinate struct
        DType xy = new DType.Struct(List.of(ColumnName.of("x"), ColumnName.of("y")), List.of(DTypes.F64, DTypes.F64),
                false);
        DType storage = new DType.List(new DType.List(new DType.List(xy, false), false), true);

        // When
        Field result = ArrowExport.field("mp", extension(ExtensionId.VORTEX_ST_MULTIPOLYGON, storage));

        // Then: GeoArrow's child names, not Arrow's default item, or the schema differs from vortex-jni's
        Field polygons = result.getChildren().getFirst();
        Field rings = polygons.getChildren().getFirst();
        Field vertices = rings.getChildren().getFirst();
        assertThat(List.of(polygons.getName(), rings.getName(), vertices.getName()))
                .isEqualTo(List.of("polygons", "rings", "vertices"));
        assertThat(vertices.getChildren()).extracting(Field::getName).containsExactly("x", "y");
        assertThat(result.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "geoarrow.multipolygon"));
    }

    @Test
    void mapsAMapAndAVariantAsRustDoes() {
        // Given
        DType map = new DType.Map(DTypes.UTF8, DTypes.I64.asNullable(), true, true);

        // When
        Field mapField = ArrowExport.field("m", map);
        Field variantField = ArrowExport.field("v", new DType.Variant(true));

        // Then: a non-null entries struct of key and value; the Parquet Variant binaries
        assertThat(mapField.getType()).isEqualTo(new ArrowType.Map(true));
        Field entries = mapField.getChildren().getFirst();
        assertThat(entries.getName()).isEqualTo("entries");
        assertThat(entries.isNullable()).isFalse();
        assertThat(entries.getChildren()).extracting(Field::getName).containsExactly("key", "value");
        assertThat(variantField.getType()).isEqualTo(ArrowType.Struct.INSTANCE);
        assertThat(variantField.getMetadata()).isEqualTo(Map.of("ARROW:extension:name", "arrow.parquet.variant"));
        assertThat(variantField.getChildren()).extracting(Field::getName).containsExactly("metadata", "value");
        assertThat(variantField.getChildren()).allMatch(f -> f.getType().equals(ArrowType.BinaryView.INSTANCE)
                && f.isNullable());
    }

    @Test
    void rejectsAUnionAsRustDoes() {
        // Given: Rust's to_data_type_naive bails on a union too
        DType union = new DType.Union(List.of(ColumnName.of("a")), List.of(DTypes.I64), List.of(0), false);

        // When / Then
        assertThatThrownBy(() -> ArrowExport.field("u", union))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no Arrow export");
    }

    @ParameterizedTest
    @EnumSource(PType.class)
    void primitiveValuesKeepTheirBytes(PType ptype) throws IOException {
        // Given: a seeded mix of small, negative and large values, so the writer picks bit-packing,
        // frame-of-reference or ALP depending on the type, and the export has to decode them
        Object values = primitives(ptype, new Random(ptype.ordinal()));
        Path file = write(new DType.Primitive(ptype, false), values);

        // When
        byte[] result = exportedBytes(file, ptype.byteSize());

        // Then
        assertThat(result).isEqualTo(littleEndian(values));
    }

    @Test
    void nullableLongsKeepTheirNulls() throws IOException {
        // Given: nulls at both ends and in the middle, where an off-by-one in the bitmap would show
        Long[] values = new Long[ROWS];
        for (int i = 0; i < ROWS; i++) {
            values[i] = i % 7 == 0 || i == ROWS - 1 ? null : (long) i * 31;
        }
        Path file = write(new DType.Primitive(PType.I64, true), values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).isEqualTo(Arrays.asList((Object[]) values));
    }

    @Test
    void nullableBoolsKeepTheirValuesAndNulls() throws IOException {
        // Given
        Boolean[] values = new Boolean[ROWS];
        for (int i = 0; i < ROWS; i++) {
            values[i] = i % 5 == 0 ? null : i % 3 == 0;
        }
        Path file = write(new DType.Bool(true), values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).isEqualTo(Arrays.asList((Object[]) values));
    }

    @Test
    void lowCardinalityStringsExportAsViews() throws IOException {
        // Given: few distinct values, so the writer dictionary-encodes the column; one is longer than
        // 12 bytes, so it lives in a data buffer rather than inline in its view
        String[] symbols = {"AAPL", "", "a symbol longer than twelve bytes"};
        String[] values = new String[ROWS];
        for (int i = 0; i < ROWS; i++) {
            values[i] = symbols[i % symbols.length];
        }
        Path file = write(DTypes.UTF8, values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).isEqualTo(Arrays.asList((Object[]) values));
    }

    @Test
    void uniqueStringsWithNullsExportAsViews() throws IOException {
        // Given: distinct values of every length around the 12-byte inline limit, and nulls
        String[] values = new String[ROWS];
        for (int i = 0; i < ROWS; i++) {
            values[i] = i % 11 == 0 ? null : "v".repeat(i % 20) + i;
        }
        Path file = write(new DType.Utf8(true), values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).isEqualTo(Arrays.asList((Object[]) values));
    }

    @Test
    void binaryExportsAsViews() throws IOException {
        // Given
        byte[][] values = new byte[ROWS][];
        for (int i = 0; i < ROWS; i++) {
            values[i] = new byte[i % 30];
            Arrays.fill(values[i], (byte) i);
        }
        Path file = write(DTypes.BINARY, values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).hasSize(ROWS);
        for (int i = 0; i < ROWS; i++) {
            assertThat((byte[]) result.get(i)).isEqualTo(values[i]);
        }
    }

    @Test
    void readerStreamsTheProjectedColumnsOfEveryChunk() throws IOException {
        // Given: three batches, two columns, and a scan projecting one of them
        ColumnName id = ColumnName.of("id");
        ColumnName name = ColumnName.of("name");
        DType.Struct schema = DType.structBuilder().field(id, DTypes.I64).field(name, DTypes.UTF8).build();
        Path file = dir.resolve("multi.vortex");
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             VortexWriter writer = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            for (int batch = 0; batch < 3; batch++) {
                long[] ids = new long[ROWS];
                String[] names = new String[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    ids[i] = (long) batch * ROWS + i;
                    names[i] = "n" + i;
                }
                writer.writeChunk(Map.of(id, ids, name, names));
            }
        }
        long total = 0;
        long last = -1;

        // When
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader result = ArrowExport.reader(reader, ScanOptions.columns(id), allocator)) {
            VectorSchemaRoot root = result.getVectorSchemaRoot();
            assertThat(root.getSchema().getFields()).extracting(f -> f.getName()).containsExactly("id");
            while (result.loadNextBatch()) {
                BigIntVector ids = (BigIntVector) root.getVector("id");
                for (int i = 0; i < root.getRowCount(); i++) {
                    assertThat(ids.get(i)).isEqualTo(last + 1);
                    last = ids.get(i);
                }
                total += root.getRowCount();
            }
        }

        // Then
        assertThat(total).isEqualTo(3L * ROWS);
    }

    @Test
    void readerSendsOnlyRowsTheFilterKeeps() throws IOException {
        // Given: ascending ids, so a range filter prunes whole zones before anything reaches Arrow
        long[] ids = new long[ROWS * 4];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = i;
        }
        Path file = write(DTypes.I64, ids);
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.gte(COL, (long) ROWS * 3));
        long rows = 0;

        // When
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader result = ArrowExport.reader(reader, options, allocator)) {
            while (result.loadNextBatch()) {
                BigIntVector col = (BigIntVector) result.getVectorSchemaRoot().getVector("c");
                for (int i = 0; i < col.getValueCount(); i++) {
                    assertThat(col.get(i)).isGreaterThanOrEqualTo((long) ROWS * 3);
                }
                rows += col.getValueCount();
            }
        }

        // Then
        assertThat(rows).isEqualTo(ROWS);
    }

    @Test
    void constantColumnExportsEveryRow() throws IOException {
        // Given: one value repeated, which the writer stores as a single constant, not per row
        long[] values = new long[ROWS];
        Arrays.fill(values, 42L);
        Path file = write(DTypes.I64, values);

        // When
        byte[] result = exportedBytes(file, Long.BYTES);

        // Then
        assertThat(result).isEqualTo(littleEndian(values));
    }

    @Test
    void allNullColumnExportsOnlyNulls() throws IOException {
        // Given
        String[] values = new String[ROWS];
        Path file = write(new DType.Utf8(true), values);

        // When
        List<Object> result = exportedValues(file);

        // Then
        assertThat(result).hasSize(ROWS).containsOnlyNulls();
    }

    @Test
    void scanKeepingNoRowsGivesTheSchemaAndNoBatch() throws IOException {
        // Given
        Path file = write(DTypes.I64, new long[]{1, 2, 3});
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.gte(COL, 100L));

        // When
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader result = ArrowExport.reader(reader, options, allocator)) {

            // Then
            assertThat(result.getVectorSchemaRoot().getSchema().getFields()).hasSize(1);
            assertThat(result.loadNextBatch()).isFalse();
        }
    }

    @Test
    void exportOfOneChunkLeavesTheChunkUsable() throws IOException {
        // Given
        Path file = write(DTypes.I32, new int[]{1, 2, 3});

        // When
        try (VortexReader reader = VortexReader.open(file);
             var chunks = reader.scan(ScanOptions.all());
             var chunk = chunks.next()) {
            try (VectorSchemaRoot result = ArrowExport.export(chunk, allocator)) {
                // Then
                assertThat(result.getRowCount()).isEqualTo(3);
                assertThat(result.getVector("c").getObject(2)).isEqualTo(3);
            }
            assertThat(chunk.isClosed()).isFalse();
        }
    }

    /// An extension with no metadata over `storage`, nullable as `storage` is.
    private static DType.Extension extension(ExtensionId id, DType storage) {
        return new DType.Extension(id, storage, OpaqueMetadata.EMPTY, storage.nullable());
    }

    private static DType.Extension date(TimeUnit unit, boolean nullable) {
        PType storage = unit == TimeUnit.Days ? PType.I32 : PType.I64;
        return new DType.Extension(ExtensionId.VORTEX_DATE, new DType.Primitive(storage, nullable),
                new TimeUnitMetadata(unit), nullable);
    }

    private Path write(DType dtype, Object values) throws IOException {
        Path file = dir.resolve("data.vortex");
        DType.Struct schema = DType.structBuilder().field(COL, dtype).build();
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
             VortexWriter writer = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            writer.writeChunk(Map.of(COL, values));
        }
        return file;
    }

    /// Every value of the file's one column, through the Arrow stream, as Arrow's `getObject` gives it.
    private List<Object> exportedValues(Path file) throws IOException {
        List<Object> values = new ArrayList<>();
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.all(), allocator)) {
            while (arrow.loadNextBatch()) {
                FieldVector vector = arrow.getVectorSchemaRoot().getVector("c");
                for (int i = 0; i < vector.getValueCount(); i++) {
                    values.add(plain(vector, i));
                }
            }
        }
        return values;
    }

    /// The raw data-buffer bytes of the file's one fixed-width column, across every batch.
    private byte[] exportedBytes(Path file, int width) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.all(), allocator)) {
            while (arrow.loadNextBatch()) {
                BaseFixedWidthVector vector = (BaseFixedWidthVector) arrow.getVectorSchemaRoot().getVector("c");
                ArrowBuf data = vector.getDataBuffer();
                byte[] batch = new byte[vector.getValueCount() * width];
                data.getBytes(0, batch);
                bytes.writeBytes(batch);
            }
        }
        return bytes.toByteArray();
    }

    /// Arrow's value at `i`, with view strings as `String` so they compare to the input.
    private static Object plain(FieldVector vector, int i) {
        if (vector.isNull(i)) {
            return null;
        }
        return switch (vector) {
            case ViewVarCharVector v -> new String(v.get(i), java.nio.charset.StandardCharsets.UTF_8);
            case ViewVarBinaryVector v -> v.get(i);
            case BitVector v -> v.get(i) == 1;
            default -> vector.getObject(i);
        };
    }

    private static Object primitives(PType ptype, Random rng) {
        return switch (ptype) {
            case I8, U8 -> {
                byte[] a = new byte[ROWS];
                rng.nextBytes(a);
                yield a;
            }
            case I16, U16 -> {
                short[] a = new short[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    a[i] = (short) (rng.nextInt(1 << 12) - 100);
                }
                yield a;
            }
            case F16 -> {
                short[] a = new short[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    a[i] = Float.floatToFloat16(rng.nextInt(2_000) / 8f);
                }
                yield a;
            }
            case I32, U32 -> rng.ints(ROWS, -1_000, 1_000_000).toArray();
            case I64, U64 -> rng.longs(ROWS, -1_000L, 1L << 40).toArray();
            case F32 -> {
                float[] a = new float[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    a[i] = rng.nextInt(100_000) / 100f;
                }
                yield a;
            }
            case F64 -> rng.doubles(ROWS).map(d -> Math.round(d * 1e6) / 100.0).toArray();
        };
    }

    private static byte[] littleEndian(Object values) {
        return switch (values) {
            case byte[] a -> a;
            case short[] a -> {
                ByteBuffer b = ByteBuffer.allocate(a.length * 2).order(ByteOrder.LITTLE_ENDIAN);
                b.asShortBuffer().put(a);
                yield b.array();
            }
            case int[] a -> {
                ByteBuffer b = ByteBuffer.allocate(a.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                b.asIntBuffer().put(a);
                yield b.array();
            }
            case long[] a -> {
                ByteBuffer b = ByteBuffer.allocate(a.length * 8).order(ByteOrder.LITTLE_ENDIAN);
                b.asLongBuffer().put(a);
                yield b.array();
            }
            case float[] a -> {
                ByteBuffer b = ByteBuffer.allocate(a.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                b.asFloatBuffer().put(a);
                yield b.array();
            }
            case double[] a -> {
                ByteBuffer b = ByteBuffer.allocate(a.length * 8).order(ByteOrder.LITTLE_ENDIAN);
                b.asDoubleBuffer().put(a);
                yield b.array();
            }
            default -> throw new IllegalArgumentException(values.getClass().getName());
        };
    }
}
