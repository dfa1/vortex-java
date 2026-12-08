package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.arrow.ArrowImport;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DateMilliVector;
import org.apache.arrow.vector.Decimal256Vector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.NullVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeMicroVector;
import org.apache.arrow.vector.TimeMilliVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ViewVarCharVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.LargeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.ListViewVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.dictionary.DictionaryEncoder;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Arrow import (#840) against vortex-jni: the same Arrow batches through both writers must give
/// the same encoding trees and the same data ([WriteParityOracle]), and a file exported to Arrow and
/// imported back must hold what it held.
///
/// The batch has a column of every Arrow layout the import maps and vortex-jni's writer takes,
/// several layouts of one Vortex dtype side by side (`Utf8`, `LargeUtf8`, `Utf8View`; `List`,
/// `LargeList`), each nullable with a null every seventh row, so the validity path runs everywhere.
class ArrowImportInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 3_000;
    private static final int BATCHES = 2;

    /// Columns the oracle found writing another encoding tree than vortex-jni (#840):
    /// - `bool`, `fsl`: a nullable bool or fixed-size list is wrapped in `vortex.masked` where Rust
    ///   gives the array its own validity child; `fsl`'s elements also stay `vortex.primitive`
    ///   where Rust picks ALP. Their validity bitmaps themselves match since #828;
    /// - `date64`, `time_ms`, `time_us`, `ts`: the zone table's min and max of a temporal column,
    ///   wrapped in `vortex.ext` (a timestamp's split by `vortex.datetimeparts`) where Rust stores
    ///   them bare;
    /// - `utf8_view`, `bin`, `map`: other string, binary and map-key schemes than Rust picks;
    /// - `list_view`: offsets and sizes left `vortex.primitive` where Rust bit-packs them, the
    ///   elements masked;
    /// - `null`: zoned and chunked `vortex.null` flats where Rust writes one `vortex.constant` flat.
    private static final List<String> DIVERGING = List.of("bool", "utf8_view", "bin", "date64", "time_ms",
            "time_us", "ts", "list_view", "null", "fsl", "map");

    static final Schema SCHEMA = new Schema(List.of(
            Field.notNullable("id", new ArrowType.Int(64, true)),
            Field.nullable("i8", new ArrowType.Int(8, true)),
            Field.nullable("i16", new ArrowType.Int(16, true)),
            Field.nullable("i32", new ArrowType.Int(32, true)),
            Field.nullable("u8", new ArrowType.Int(8, false)),
            Field.nullable("u16", new ArrowType.Int(16, false)),
            Field.nullable("u32", new ArrowType.Int(32, false)),
            Field.nullable("u64", new ArrowType.Int(64, false)),
            Field.nullable("f32", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)),
            Field.nullable("f64", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
            Field.nullable("bool", ArrowType.Bool.INSTANCE),
            Field.nullable("dec", new ArrowType.Decimal(10, 2, 128)),
            Field.nullable("dec256", new ArrowType.Decimal(50, 3, 256)),
            Field.nullable("utf8", ArrowType.Utf8.INSTANCE),
            Field.nullable("large_utf8", ArrowType.LargeUtf8.INSTANCE),
            Field.nullable("utf8_view", ArrowType.Utf8View.INSTANCE),
            Field.nullable("bin", ArrowType.Binary.INSTANCE),
            Field.nullable("date32", new ArrowType.Date(DateUnit.DAY)),
            Field.nullable("date64", new ArrowType.Date(DateUnit.MILLISECOND)),
            Field.nullable("time_ms", new ArrowType.Time(TimeUnit.MILLISECOND, 32)),
            Field.nullable("time_us", new ArrowType.Time(TimeUnit.MICROSECOND, 64)),
            Field.nullable("ts", new ArrowType.Timestamp(TimeUnit.MICROSECOND, "UTC")),
            new Field("list", FieldType.nullable(ArrowType.List.INSTANCE),
                    List.of(Field.nullable("item", new ArrowType.Int(32, true)))),
            new Field("list_view", FieldType.nullable(ArrowType.ListView.INSTANCE),
                    List.of(Field.nullable("item", new ArrowType.Int(32, true)))),
            Field.nullable("null", ArrowType.Null.INSTANCE),
            new Field("large_list", FieldType.nullable(ArrowType.LargeList.INSTANCE),
                    List.of(Field.nullable("item", ArrowType.Utf8.INSTANCE))),
            new Field("fsl", FieldType.nullable(new ArrowType.FixedSizeList(3)),
                    List.of(Field.notNullable("item", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)))),
            new Field("struct", FieldType.nullable(ArrowType.Struct.INSTANCE), List.of(
                    Field.nullable("a", new ArrowType.Int(32, true)),
                    Field.nullable("b", ArrowType.Utf8.INSTANCE))),
            new Field("map", FieldType.nullable(new ArrowType.Map(false)), List.of(
                    new Field("entries", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                            Field.notNullable("key", ArrowType.Utf8.INSTANCE),
                            Field.nullable("value", new ArrowType.Int(64, true))))))));

    /// The columns whose vortex-java encoding tree is vortex-jni's.
    static Stream<String> columns() {
        return SCHEMA.getFields().stream().map(Field::getName).filter(name -> !DIVERGING.contains(name));
    }

    /// One column at a time, so a divergence names its column and leaves the rest checked.
    @ParameterizedTest(name = "{0}")
    @MethodSource("columns")
    void bothWritersWriteTheSameFile(String column, @TempDir Path tmp) throws IOException {
        // Given
        List<VectorSchemaRoot> batches = batches(new Schema(List.of(SCHEMA.findField(column))));
        try {
            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, batches, WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    /// The columns whose encoding tree still differs from vortex-jni's: their data must agree all
    /// the same. A column leaves this list when its tree matches.
    @ParameterizedTest(name = "{0}")
    @MethodSource("divergingColumns")
    void divergingColumnsStillHoldTheSameData(String column, @TempDir Path tmp) throws IOException {
        // Given
        List<VectorSchemaRoot> batches = batches(new Schema(List.of(SCHEMA.findField(column))));
        try {
            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, batches, WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameData(result);
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    static Stream<String> divergingColumns() {
        return DIVERGING.stream();
    }

    @Test
    void exportThenImportGivesTheSameFile(@TempDir Path tmp) throws IOException {
        // Given: vortex-jni's file of the batch, exported back to Arrow (views, lists)
        List<VectorSchemaRoot> batches = batches(SCHEMA);
        Path original = tmp.resolve("jni.vortex");
        try {
            WriteParityOracle.writeWithJni(original, batches);
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
        Path reimported = tmp.resolve("reimported.vortex");

        // When
        try (VortexReader reader = VortexReader.open(original);
             ArrowReader stream = ArrowExport.reader(reader, ScanOptions.all(), ALLOCATOR);
             FileChannel out = FileChannel.open(reimported, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            ArrowImport.write(stream, out, WriteOptions.defaults());
        }

        // Then
        long rows = ArrowOracle.assertSameContent(original, reimported);
        assertThat(rows).isEqualTo((long) ROWS * BATCHES);
    }

    /// The extension plugins, through both writers' Arrow import: vortex-jni's plugins and
    /// [ArrowImport]'s must read the same field as the same Vortex type, or the two files' Arrow
    /// schemas (the CRS included) would differ.
    @Test
    void extensionColumnsImportAsVortexJniImportsThem(@TempDir Path tmp) throws IOException {
        // Given
        String crs = "{\"crs\":\"EPSG:4326\"}";
        Schema schema = new Schema(List.of(
                Field.nullable("u", UuidType.INSTANCE),
                new Field("j", new FieldType(true, ArrowType.Utf8.INSTANCE, null,
                        Map.of("ARROW:extension:name", "arrow.json", "ARROW:extension:metadata", "")), null),
                new Field("pt", new FieldType(true, ArrowType.Struct.INSTANCE, null,
                        Map.of("ARROW:extension:name", "geoarrow.point", "ARROW:extension:metadata", crs)),
                        List.of(Field.notNullable("x", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                                Field.notNullable("y", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)))),
                new Field("wkb", new FieldType(true, ArrowType.Binary.INSTANCE, null,
                        Map.of("ARROW:extension:name", "geoarrow.wkb")), null)));
        List<VectorSchemaRoot> batches = batches(schema);
        try {
            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, batches, WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameData(result);
            try (VortexReader reader = VortexReader.open(result.java())) {
                assertThat(reader.dtype()).isEqualTo(ArrowImport.dtype(schema));
            }
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    /// vortex-jni cannot write a `vortex.duration` (its session lacks the unstable edition), so the
    /// Rust fixture goes out to Arrow and back in under the edition that admits it.
    @Test
    void durationRoundTripsUnderTheUnstableEdition(@TempDir Path tmp) throws Exception {
        // Given
        Path original = Path.of(Objects.requireNonNull(
                getClass().getResource("/fixtures/duration_0_96.vortex")).toURI());
        Path reimported = tmp.resolve("duration.vortex");

        // When
        try (VortexReader reader = VortexReader.open(original);
             ArrowReader stream = ArrowExport.reader(reader, ScanOptions.all(), ALLOCATOR);
             FileChannel out = FileChannel.open(reimported, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            ArrowImport.write(stream, out, WriteOptions.defaults().withEdition(Editions.UNSTABLE_2026_10_0));
        }

        // Then
        assertThat(ArrowOracle.assertSameContent(original, reimported)).isEqualTo(20_000L);
    }

    /// Rust imports a dictionary as a `DictArray`, vortex-java as its values; the data must agree
    /// whichever start the compressor gets.
    @Test
    void dictionaryColumnImportsAsItsValues(@TempDir Path tmp) throws IOException {
        // Given: the same strings, plain for vortex-jni and dictionary-encoded for the import
        Schema plain = new Schema(List.of(Field.nullable("s", ArrowType.Utf8.INSTANCE)));
        List<VectorSchemaRoot> batches = batches(plain);
        DictionaryEncoding encoding = new DictionaryEncoding(1L, false, new ArrowType.Int(32, true));
        Path java = tmp.resolve("dict.vortex");
        try (VarCharVector values = new VarCharVector("s", ALLOCATOR)) {
            for (int i = 0; i < 7; i++) {
                values.setSafe(i, word(i).getBytes(StandardCharsets.UTF_8));
            }
            values.setValueCount(7);
            Dictionary dictionary = new Dictionary(values, encoding);
            DictionaryProvider provider = new DictionaryProvider.MapDictionaryProvider(dictionary);
            Path jni = tmp.resolve("jni.vortex");
            WriteParityOracle.writeWithJni(jni, batches);
            Field field = new Field("s", new FieldType(true, encoding.getIndexType(), encoding), null);
            try (FileChannel out = FileChannel.open(java, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var writer = io.github.dfa1.vortex.writer.VortexWriter.create(out,
                         ArrowImport.dtype(new Schema(List.of(field)), provider), WriteOptions.defaults())) {
                // When
                for (VectorSchemaRoot batch : batches) {
                    try (FieldVector indices = (FieldVector) DictionaryEncoder.encode(batch.getVector("s"), dictionary);
                         VectorSchemaRoot root = new VectorSchemaRoot(List.of(field), List.of(indices), ROWS)) {
                        ArrowImport.write(writer, root, provider);
                    }
                }
            }

            // Then
            assertThat(ArrowOracle.assertSameContent(jni, java)).isEqualTo((long) ROWS * BATCHES);
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    static List<VectorSchemaRoot> batches(Schema schema) {
        List<VectorSchemaRoot> batches = new ArrayList<>(BATCHES);
        for (int b = 0; b < BATCHES; b++) {
            VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR);
            root.allocateNew();
            for (FieldVector vector : root.getFieldVectors()) {
                for (int i = 0; i < ROWS; i++) {
                    set(vector, i, b * ROWS + i);
                }
                vector.setValueCount(ROWS);
            }
            root.setRowCount(ROWS);
            batches.add(root);
        }
        return batches;
    }

    /// Distinct small words, so string columns have a dictionary worth taking.
    private static String word(long id) {
        return "w" + (id % 7);
    }

    private static void set(FieldVector vector, int i, long id) {
        if (vector instanceof NullVector) {
            return;
        }
        if (vector.getField().isNullable() && id % 7 == 3) {
            vector.setNull(i);
            return;
        }
        switch (vector) {
            case BigIntVector v -> v.setSafe(i, id * 1_000_003L);
            case TinyIntVector v -> v.setSafe(i, (byte) id);
            case SmallIntVector v -> v.setSafe(i, (short) (id * 3));
            case IntVector v -> v.setSafe(i, (int) (id * 31));
            case UInt1Vector v -> v.setSafe(i, (int) (id & 0xff));
            case UInt2Vector v -> v.setSafe(i, (char) (id * 5));
            case UInt4Vector v -> v.setSafe(i, (int) (id * 7));
            case UInt8Vector v -> v.setSafe(i, id << 20);
            case Float4Vector v -> v.setSafe(i, id * 0.5f);
            case Float8Vector v -> v.setSafe(i, id * 0.25);
            case BitVector v -> v.setSafe(i, id % 3 == 0 ? 1 : 0);
            case DecimalVector v -> v.setSafe(i, BigDecimal.valueOf(id * 101, 2));
            case Decimal256Vector v -> v.setSafe(i, BigDecimal.valueOf(id * 1_000_000_007L, 3));
            case DateDayVector v -> v.setSafe(i, (int) (19_000 + id));
            case DateMilliVector v -> v.setSafe(i, 1_700_000_000_000L + id * 86_400_000L);
            case TimeMilliVector v -> v.setSafe(i, (int) (id * 1_000 % 86_400_000));
            case TimeMicroVector v -> v.setSafe(i, id * 1_000_000 % 86_400_000_000L);
            case TimeStampMicroTZVector v -> v.setSafe(i, 1_700_000_000_000_000L + id * 1_000);
            case VarCharVector v -> v.setSafe(i, text(vector, id));
            case LargeVarCharVector v -> v.setSafe(i, text(vector, id));
            case ViewVarCharVector v -> v.setSafe(i, text(vector, id));
            case VarBinaryVector v when "wkb".equals(v.getName()) -> v.setSafe(i, wkbPoint(id, -id));
            case VarBinaryVector v -> v.setSafe(i, new byte[]{(byte) id, (byte) (id >> 8), 0});
            case MapVector v -> {
                StructVector entries = (StructVector) v.getDataVector();
                int start = v.startNewValue(i);
                int size = (int) (id % 3);
                for (int k = 0; k < size; k++) {
                    ((VarCharVector) entries.getChild("key")).setSafe(start + k, ("k" + k).getBytes(StandardCharsets.UTF_8));
                    ((BigIntVector) entries.getChild("value")).setSafe(start + k, id + k);
                    entries.setIndexDefined(start + k);
                }
                v.endValue(i, size);
            }
            case ListVector v -> {
                IntVector items = (IntVector) v.getDataVector();
                int start = v.startNewValue(i);
                int size = (int) (id % 4);
                for (int k = 0; k < size; k++) {
                    items.setSafe(start + k, (int) (id + k));
                }
                v.endValue(i, size);
            }
            case ListViewVector v -> {
                IntVector items = (IntVector) v.getDataVector();
                int start = v.startNewValue(i);
                int size = (int) (id % 4);
                for (int k = 0; k < size; k++) {
                    items.setSafe(start + k, (int) (id - k));
                }
                v.endValue(i, size);
            }
            case LargeListVector v -> {
                VarCharVector items = (VarCharVector) v.getDataVector();
                long start = v.startNewValue(i);
                int size = (int) (id % 3);
                for (int k = 0; k < size; k++) {
                    items.setSafe(Math.toIntExact(start + k), word(id + k).getBytes(StandardCharsets.UTF_8));
                }
                v.endValue(i, size);
            }
            case FixedSizeListVector v -> {
                Float8Vector items = (Float8Vector) v.getDataVector();
                int start = v.startNewValue(i);
                for (int k = 0; k < 3; k++) {
                    items.setSafe(start + k, id + k * 0.5);
                }
            }
            case StructVector v -> {
                List<FieldVector> children = v.getChildrenFromFields();
                for (int c = 0; c < children.size(); c++) {
                    set(children.get(c), i, id + c);
                }
                v.setIndexDefined(i);
            }
            case UuidVector v -> v.setSafe(i, new UUID(id, ~id));
            default -> throw new IllegalStateException("no test value for " + vector.getClass().getSimpleName());
        }
    }

    /// A WKB point, which vortex-jni's `geoarrow.wkb` import parses: little-endian, type 1, x, y.
    private static byte[] wkbPoint(double x, double y) {
        return ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN).put((byte) 1).putInt(1).putDouble(x).putDouble(y)
                .array();
    }

    private static byte[] text(FieldVector vector, long id) {
        // the view column gets strings past the 12-byte inline limit too
        String s = vector instanceof ViewVarCharVector && id % 2 == 0 ? word(id) + " a longer value " + id : word(id);
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
