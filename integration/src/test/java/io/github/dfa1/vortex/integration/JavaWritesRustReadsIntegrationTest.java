package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.model.ColumnName;
import dev.vortex.api.DataSource;
import dev.vortex.api.Expression;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.ScanOptions;
import dev.vortex.api.Session;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.testing.OhlcData;
import io.github.dfa1.vortex.writer.encode.BoolEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.PcoEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.ByteBoolEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.ConstantEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.DateExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.DeltaEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.FsstEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.ListEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.ListViewData;
import io.github.dfa1.vortex.writer.encode.ListViewEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.EncodingEncoder;
import io.github.dfa1.vortex.writer.encode.NullEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.OnPairEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.RleEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.RunEndEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.SparseEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.TimeExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.TimestampExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.VarBinEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.VarBinViewEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.ZigZagEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.ZstdEncodingEncoder;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.Float2Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.TimeMilliVector;
import org.apache.arrow.vector.TimeStampMilliVector;
import org.apache.arrow.vector.ValueVector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ExtensionTypeRegistry;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Cross-compatibility: Java writer → Rust (JNI) reader.
///
/// Ordered second: its ~300 cases run one after another, 16-45 s on a CI runner.
@Order(2)
class JavaWritesRustReadsIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final DType.Struct SCHEMA = new DType.Struct(
            List.of(ColumnName.of("id"), ColumnName.of("value")),
            List.of(DTypes.I64,
                    DTypes.F64),
            false);

    private static final DType.Struct I32_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("v")),
            List.of(DTypes.I32),
            false);

    private static final DType.Struct STRING_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("s")),
            List.of(DTypes.UTF8),
            false);

    private static final DType.Struct TS_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("ts")),
            List.of(DTypes.I64),
            false);

    private static final DType.Struct F32_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("v")),
            List.of(DTypes.F32),
            false);

    private static final DType.Struct F64_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("v")),
            List.of(DTypes.F64),
            false);

    private static final DType.Struct F16_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("v")),
            List.of(DTypes.F16),
            false);

    private static final DType.Struct BOOL_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("b")),
            List.of(DTypes.BOOL),
            false);

    private static final DType.Struct NULL_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("n")),
            List.of(DTypes.NULL),
            false);

    private static final DType.Struct LIST_I64_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("items")),
            List.of(new DType.List(DTypes.I64, false)),
            false);

    private static final DType.Struct OHLC_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("date"), ColumnName.of("symbol"), ColumnName.of("open"), ColumnName.of("high"), ColumnName.of("low"), ColumnName.of("close"), ColumnName.of("volume")),
            List.of(
                    DTypes.I32,
                    DTypes.UTF8,
                    DTypes.F64,
                    DTypes.F64,
                    DTypes.F64,
                    DTypes.F64,
                    DTypes.I64),
            false);

    static {
        NativeLoader.loadJni();
    }

    private static long[] readLongColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var longs = new ArrayList<Long>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector vec = (BigIntVector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        longs.add(vec.get(i));
                    }
                }
            }
        }
        return longs.stream().mapToLong(Long::longValue).toArray();
    }

    private static long[] readLongColumnFiltered(Path file, String column, Expression filter) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .filter(filter)
                                   .build();
        var longs = new ArrayList<Long>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector vec = (BigIntVector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        longs.add(vec.get(i));
                    }
                }
            }
        }
        return longs.stream().mapToLong(Long::longValue).toArray();
    }

    private static double[] readDoubleColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var doubles = new ArrayList<Double>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    Float8Vector vec = (Float8Vector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        doubles.add(vec.get(i));
                    }
                }
            }
        }
        return doubles.stream().mapToDouble(Double::doubleValue).toArray();
    }

    @SuppressWarnings("SameParameterValue")
    private static float[] readFloatColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var floats = new ArrayList<Float>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    org.apache.arrow.vector.Float4Vector vec = (org.apache.arrow.vector.Float4Vector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        floats.add(vec.get(i));
                    }
                }
            }
        }
        float[] result = new float[floats.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = floats.get(i);
        }
        return result;
    }

    @SuppressWarnings("SameParameterValue")
    private static short[] readHalfColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var halfs = new ArrayList<Short>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    Float2Vector vec = (Float2Vector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        halfs.add(vec.get(i));
                    }
                }
            }
        }
        short[] result = new short[halfs.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = halfs.get(i);
        }
        return result;
    }

    @SuppressWarnings("SameParameterValue")
    private static int[] readIntColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var ints = new ArrayList<Integer>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    IntVector vec = (IntVector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        ints.add(vec.get(i));
                    }
                }
            }
        }
        return ints.stream().mapToInt(Integer::intValue).toArray();
    }

    @SuppressWarnings("SameParameterValue")
    private static String[] readStringColumn(Path file, String column) throws IOException {
        return readStringColumn(file, column, 0, Long.MAX_VALUE);
    }

    /// The `column` strings of rows `[begin, end)`; `Long.MAX_VALUE` as `end` reads to the last row.
    private static String[] readStringColumn(Path file, String column, long begin, long end) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        var builder = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()));
        if (end != Long.MAX_VALUE) {
            builder = builder.rowRangeBegin(begin).rowRangeEnd(end);
        }
        ScanOptions opts = builder.build();
        var strings = new ArrayList<String>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    ValueVector vec = root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        strings.add(vec.getObject(i).toString());
                    }
                }
            }
        }
        return strings.toArray(String[]::new);
    }

    // ── JNI read helpers ──────────────────────────────────────────────────────

    static Stream<Arguments> varBinViewStringArrayProvider() {
        return RandomArrays.varBinViewStringArrays(20).map(arr -> Arguments.of((Object) arr));
    }

    static Stream<Arguments> asciiStringArrayProvider() {
        return RandomArrays.asciiStringArrays(20).map(arr -> Arguments.of((Object) arr));
    }

    static Stream<Arguments> u16DictStringArrayProvider() {
        return RandomArrays.u16DictStringArrays(10).map(arr -> Arguments.of((Object) arr));
    }

    static Stream<Arguments> unicodeStringArrayProvider() {
        return RandomArrays.unicodeStringArrays(20).map(arr -> Arguments.of((Object) arr));
    }

    static Stream<long[]> i64ArrayProvider() {
        return RandomArrays.i64Arrays(30);
    }

    static Stream<double[]> f64ArrayProvider() {
        return RandomArrays.f64Arrays(30);
    }

    static Stream<float[]> f32ArrayProvider() {
        return RandomArrays.f32Arrays(30);
    }

    @SuppressWarnings("SameParameterValue")
    private static boolean[] readBoolColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var bools = new ArrayList<Boolean>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BitVector vec = (BitVector) root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        bools.add(!vec.isNull(i) && vec.get(i) == 1);
                    }
                }
            }
        }
        boolean[] result = new boolean[bools.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = bools.get(i);
        }
        return result;
    }

    private static long readRowCount(Path file) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        long count = 0;
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    count += reader.getVectorSchemaRoot().getRowCount();
                }
            }
        }
        return count;
    }

    @SuppressWarnings("SameParameterValue")
    private static long[] readListLongColumn(Path file, String column) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .build();
        var elements = new ArrayList<Long>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    ListVector vec = (ListVector) root.getVector(column);
                    BigIntVector child = (BigIntVector) vec.getDataVector();
                    for (int i = 0; i < root.getRowCount(); i++) {
                        int start = vec.getOffsetBuffer().getInt((long) i * ListVector.OFFSET_WIDTH);
                        int end = vec.getOffsetBuffer().getInt((long) (i + 1) * ListVector.OFFSET_WIDTH);
                        for (int j = start; j < end; j++) {
                            elements.add(child.get(j));
                        }
                    }
                }
            }
        }
        return elements.stream().mapToLong(Long::longValue).toArray();
    }

    private static void assertBitwiseEqualsF64(double[] actual, double[] expected) {
        assertThat(actual).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            assertThat(Double.doubleToRawLongBits(actual[i]))
                    .as("element %d", i)
                    .isEqualTo(Double.doubleToRawLongBits(expected[i]));
        }
    }

    private static void assertBitwiseEqualsF32(float[] actual, float[] expected) {
        assertThat(actual).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            assertThat(Float.floatToRawIntBits(actual[i]))
                    .as("element %d", i)
                    .isEqualTo(Float.floatToRawIntBits(expected[i]));
        }
    }

    private static void deleteDir(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    @Test
    void javaWriter_jniReader_cascading_ohlc(@TempDir Path tmp) throws IOException {
        // Given — OHLC data written with cascading(3): exercises ALP→FOR→bitpacked chain
        Path file = tmp.resolve("java_cascade_ohlc.vtx");
        List<OhlcData.Batch> batches = OhlcData.generate(10_000, 1_000);

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, OHLC_SCHEMA, WriteOptions.cascading(3))) {
            for (OhlcData.Batch b : batches) {
                sut.writeChunk(b.columns());
            }
        }

        // When
        long[] volumes = readLongColumn(file, "volume");
        double[] closes = readDoubleColumn(file, "close");

        // Then — JNI reader may return chunks in a different order for cascaded files;
        // verify all values round-trip correctly regardless of partition order.
        long[] expectedVolumes = batches.stream().flatMapToLong(b -> Arrays.stream(b.volume())).toArray();
        double[] expectedCloses = batches.stream().flatMapToDouble(b -> Arrays.stream(b.close())).toArray();
        assertThat(volumes).containsExactlyInAnyOrder(expectedVolumes);
        assertThat(closes).containsExactlyInAnyOrder(expectedCloses);
    }

    @Test
    void javaWriter_jniReader_cascading_ohlc_rowRangeSlicesEveryColumn(@TempDir Path tmp) throws IOException {
        // Given — the cascading compressor spreads these columns over its encodings (ALP, FoR,
        // bit-packing, dictionary, FSST, ...), and a row range starting and ending mid-chunk makes
        // vortex-jni slice every one of their buffers at a row offset. Rust keeps each buffer's
        // declared alignment and aborts on a slice off a multiple of it, so a buffer declared wider
        // than its element (as all were, at 64 bytes) crashes here; one declared narrower fails
        // array construction instead.
        Path file = tmp.resolve("java_cascade_ohlc_range.vtx");
        List<OhlcData.Batch> batches = OhlcData.generate(10_000, 1_000);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, OHLC_SCHEMA, WriteOptions.cascading(3))) {
            for (OhlcData.Batch b : batches) {
                sut.writeChunk(b.columns());
            }
        }
        int begin = 1_501;
        int end = 7_333;

        // When
        java.util.Map<String, List<Object>> result = new java.util.HashMap<>();
        for (String column : List.of("date", "symbol", "open", "high", "low", "close", "volume")) {
            result.put(column, readRowRange(file, column, begin, end));
        }

        // Then
        assertThat(result.get("date")).containsExactlyInAnyOrderElementsOf(
                slice(batches.stream().flatMapToInt(b -> Arrays.stream(b.date())).boxed(), begin, end));
        assertThat(result.get("symbol")).containsExactlyInAnyOrderElementsOf(
                slice(batches.stream().flatMap(b -> Arrays.stream(b.symbol())), begin, end));
        for (String column : List.of("open", "high", "low", "close")) {
            List<Object> expected = slice(batches.stream().flatMapToDouble(b -> Arrays.stream(switch (column) {
                case "open" -> b.open();
                case "high" -> b.high();
                case "low" -> b.low();
                default -> b.close();
            })).boxed(), begin, end);
            assertThat(result.get(column)).as(column).containsExactlyInAnyOrderElementsOf(expected);
        }
        assertThat(result.get("volume")).containsExactlyInAnyOrderElementsOf(
                slice(batches.stream().flatMapToLong(b -> Arrays.stream(b.volume())).boxed(), begin, end));
    }

    @Test
    void javaWriter_jniReader_sequence_fullFilteredAndRowRange(@TempDir Path tmp) throws IOException {
        // Given — a fixed-step timestamp column, which the cascade writes as vortex.sequence (two
        // scalars, no buffers). Rust must read it whole, with a filter (zone pruning plus a
        // sequence slice) and over a row range that starts and ends mid-chunk.
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("t")), List.of(DTypes.I64), false);
        long[] times = new long[100_000];
        for (int i = 0; i < times.length; i++) {
            times[i] = 1_704_067_200_000L + i * 60_000L;
        }
        Path file = tmp.resolve("java_sequence.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("t"), times));
        }
        long threshold = times[70_001];

        // When
        long[] full = readLongColumn(file, "t");
        long[] filtered = readLongColumnFiltered(file, "t", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("t"), Expression.literal(threshold)));
        List<Object> range = readRowRange(file, "t", 1_501, 70_333);

        // Then
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            assertThat(reader.footer().arraySpecs())
                    .contains(io.github.dfa1.vortex.core.model.EncodingId.VORTEX_SEQUENCE);
        }
        assertThat(full).containsExactly(times);
        assertThat(filtered).containsExactly(Arrays.copyOfRange(times, 70_001, times.length));
        assertThat(range).containsExactlyElementsOf(slice(Arrays.stream(times).boxed(), 1_501, 70_333));
    }

    @Test
    void javaWriter_jniReader_floatDictWithCompressedValues_fullFilteredAndRowRange(@TempDir Path tmp) throws IOException {
        // Given — 500 distinct full-precision prices over 100,000 rows: ALP cannot encode them, so
        // the cascade writes a dictionary. Its value pool is a cascade child too (Rust compresses
        // both the codes and the values), so vortex-jni must read a dictionary whose values are
        // not a plain primitive
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("p")), List.of(DTypes.F64), false);
        java.util.Random random = new java.util.Random(507);
        double[] pool = new double[500];
        for (int i = 0; i < pool.length; i++) {
            pool[i] = 1.0 + random.nextDouble() * 99.0;
        }
        double[] prices = new double[100_000];
        for (int i = 0; i < prices.length; i++) {
            prices[i] = pool[random.nextInt(pool.length)];
        }
        Path file = tmp.resolve("java_float_dict.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults().withGlobalDict(false))) {
            sut.writeChunk(Map.of(ColumnName.of("p"), prices));
        }
        double threshold = 50.0;

        // When
        double[] full = readDoubleColumn(file, "p");
        List<Object> filtered = readColumnFiltered(file, "p", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("p"), Expression.literal(threshold)));
        List<Object> range = readRowRange(file, "p", 1_501, 70_333);

        // Then
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            assertThat(reader.footer().arraySpecs())
                    .contains(io.github.dfa1.vortex.core.model.EncodingId.VORTEX_DICT);
        }
        assertBitwiseEqualsF64(full, prices);
        assertThat(filtered).containsExactlyElementsOf(
                Arrays.stream(prices).filter(price -> price >= threshold).boxed().map(Object.class::cast).toList());
        assertThat(range).containsExactlyElementsOf(slice(Arrays.stream(prices).boxed(), 1_501, 70_333));
    }

    @Test
    void javaWriter_jniReader_constantString_fullAndRowRange(@TempDir Path tmp) throws IOException {
        // Given — a string column of one repeated symbol, as the klines `symbol` chunks: the
        // cascade writes it as a vortex.constant holding a string scalar, as Rust does
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("s")), List.of(DTypes.UTF8), false);
        String[] symbols = new String[100_000];
        Arrays.fill(symbols, "ADAUSDT");
        Path file = tmp.resolve("java_constant_string.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults().withGlobalDict(false))) {
            sut.writeChunk(Map.of(ColumnName.of("s"), symbols));
        }

        // When
        String[] full = readStringColumn(file, "s");
        List<Object> range = readRowRange(file, "s", 1_501, 70_333);

        // Then
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            assertThat(reader.footer().arraySpecs())
                    .contains(io.github.dfa1.vortex.core.model.EncodingId.VORTEX_CONSTANT);
        }
        assertThat(full).containsExactly(symbols);
        assertThat(range).hasSize(70_333 - 1_501).containsOnly("ADAUSDT");
    }

    private static List<Object> slice(java.util.stream.Stream<?> values, int begin, int end) {
        return values.skip(begin).limit((long) end - begin).map(Object.class::cast).toList();
    }

    private static List<Object> readRowRange(Path file, String column, long begin, long end) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .rowRangeBegin(begin)
                                   .rowRangeEnd(end)
                                   .build();
        var values = new ArrayList<>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    var vector = root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        Object v = vector.getObject(i);
                        values.add(v instanceof org.apache.arrow.vector.util.Text t ? t.toString() : v);
                    }
                }
            }
        }
        return values;
    }

    // ── Parameterized random-data tests ─────────────────────────────────────

    @Test
    void javaWriter_jniReader_singleChunk(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_single.vtx");
        long[] ids = {1L, 2L, 3L};
        double[] vals = {1.1, 2.2, 3.3};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), vals));
        }

        // When
        long[] decodedIds = readLongColumn(file, "id");
        double[] decodedVals = readDoubleColumn(file, "value");

        // Then
        assertThat(decodedIds).containsExactly(1L, 2L, 3L);
        assertThat(decodedVals).containsExactly(1.1, 2.2, 3.3);
    }

    @Test
    void javaWriter_jniReader_multipleChunks(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_multi.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{1L, 2L}, ColumnName.of("value"), new double[]{1.1, 2.2}));
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{3L, 4L, 5L}, ColumnName.of("value"), new double[]{3.3, 4.4, 5.5}));
        }

        // When
        long[] decodedIds = readLongColumn(file, "id");

        // Then — JNI may merge chunks; verify all values present regardless of partition count
        assertThat(decodedIds).containsExactly(1L, 2L, 3L, 4L, 5L);
    }

    @Test
    void javaWriter_jniReader_zoneMapped_multipleZones(@TempDir Path tmp) throws IOException {
        // Given — a small chunkSize forces several chunks, so the writer emits a vortex.stats
        // zone-map with one zone per chunk. The Rust reader must parse that layout and still
        // return every value (zones are a transparent pruning aux).
        Path file = tmp.resolve("java_zoned.vtx");
        WriteOptions zoneMapped = WriteOptions.cascading(0).withZoneMaps(true).withGlobalDict(true).withoutEditions();
        long[] ids = new long[20];
        double[] vals = new double[20];
        for (int i = 0; i < 20; i++) {
            ids[i] = i;
            vals[i] = i * 0.5;
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, zoneMapped)) {
            for (int start = 0; start < 20; start += 4) {
                sut.writeChunk(Map.of(
                        ColumnName.of("id"), Arrays.copyOfRange(ids, start, start + 4),
                        ColumnName.of("value"), Arrays.copyOfRange(vals, start, start + 4)));
            }
        }

        // When
        long[] decodedIds = readLongColumn(file, "id");
        double[] decodedVals = readDoubleColumn(file, "value");

        // Then — all rows survive the Java zone-map -> Rust read round-trip
        assertThat(decodedIds).containsExactly(ids);
        assertThat(decodedVals).containsExactly(vals);
    }

    @Test
    void javaWriter_jniReader_zoneMapped_filteredScan_doesNotAbortAndKeepsEveryMatch(@TempDir Path tmp)
            throws IOException {
        // Given — a zone-mapped file read with a filter, so vortex-jni prunes against the zone-map
        // table and slices it by row. The writer used to declare 64-byte alignment on every array
        // buffer; Rust keeps a buffer's declared alignment and panics on any slice off a multiple
        // of it (an i64 zone field sliced at row 2 is byte 16), aborting the whole JVM. Chunks are
        // full-size here so zones line up with the stride Rust assumes and only alignment is tested.
        Path file = tmp.resolve("java_zoned_filtered.vtx");
        WriteOptions zoneMapped = WriteOptions.cascading(0).withZoneMaps(true).withGlobalDict(true).withoutEditions();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, zoneMapped)) {
            long next = 0;
            for (int size : new int[]{4, 4, 4, 2}) {
                long[] ids = new long[size];
                double[] vals = new double[size];
                for (int i = 0; i < size; i++) {
                    ids[i] = next++;
                }
                sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), vals));
            }
        }

        // When
        long[] result = readLongColumnFiltered(file, "id", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(10L)));

        // Then
        assertThat(result).containsExactly(10L, 11L, 12L, 13L);
    }

    static Stream<Arguments> floatFilters() {
        List<Arguments> cases = new ArrayList<>();
        for (String op : List.of("EQ", "NOT_EQ", "GT", "GTE", "LT", "LTE")) {
            for (double bound : new double[]{-0.0, 0.0, Double.NaN, 1.0}) {
                cases.add(Arguments.of(op, bound));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("floatFilters")
    void javaWriter_jniReader_filteredFloats_matchJni(String op, double bound, @TempDir Path tmp)
            throws IOException {
        // Given — one zone per chunk, holding the values where a total order and IEEE disagree:
        // -0.0 vs 0.0 and NaN (#518). Rust orders floats totally (-inf < -0.0 < 0.0 < inf < NaN, NaN == NaN),
        // so Java must keep exactly the rows vortex-jni keeps, in pruning and in row-level evaluation.
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("v")), List.of(DTypes.F64), false);
        Path file = tmp.resolve("java_float_filters.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema,
                     WriteOptions.defaults().withEdition(io.github.dfa1.vortex.core.model.Editions.CORE_2025_10_0))) {
            sut.writeChunk(Map.of(ColumnName.of("v"), new double[]{-1.0, -0.0, Double.NaN}));
            sut.writeChunk(Map.of(ColumnName.of("v"), new double[]{0.0, 1.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}));
        }
        ColumnName column = ColumnName.of("v");
        io.github.dfa1.vortex.reader.ScanFilter filter = switch (op) {
            case "EQ" -> io.github.dfa1.vortex.reader.ScanFilter.eq(column, bound);
            case "NOT_EQ" -> io.github.dfa1.vortex.reader.ScanFilter.neq(column, bound);
            case "GT" -> io.github.dfa1.vortex.reader.ScanFilter.gt(column, bound);
            case "GTE" -> io.github.dfa1.vortex.reader.ScanFilter.gte(column, bound);
            case "LT" -> io.github.dfa1.vortex.reader.ScanFilter.lt(column, bound);
            default -> io.github.dfa1.vortex.reader.ScanFilter.lte(column, bound);
        };

        // When
        List<Long> jni = readColumnFiltered(file, "v", Expression.binary(Expression.BinaryOp.valueOf(op),
                Expression.column("v"), Expression.literal(bound))).stream()
                .map(v -> Double.doubleToRawLongBits((Double) v)).sorted().toList();
        List<Long> result = new ArrayList<>();
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            reader.scan(io.github.dfa1.vortex.reader.ScanOptions.all().withFilter(filter)).forEachRemaining(chunk -> {
                io.github.dfa1.vortex.reader.array.DoubleArray values = chunk.column(column);
                for (long row = 0; row < chunk.rowCount(); row++) {
                    if (io.github.dfa1.vortex.reader.compute.Compute.matches(chunk, filter, row)) {
                        result.add(Double.doubleToRawLongBits(values.getDouble(row)));
                    }
                }
            });
        }
        result.sort(null);

        // Then
        assertThat(result).isEqualTo(jni);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("zoneMappedChunkShapes")
    void javaWriter_jniReader_zoneMapped_filterKeepsEveryMatch(String shape, int[] chunkSizes, long threshold,
            @TempDir Path tmp) throws IOException {
        // Given — one zone per chunk, but Rust reads the declared zone length as a uniform stride
        // (row r in zone r / len) and rejects a zone count other than ceil(rows / len). The writer
        // used to declare WriteOptions#chunkSize() however long the chunks really were, so a
        // filtered vortex-jni read pruned on the wrong zone's stats and dropped matching rows
        // (#418). Values equal their row number, so every row >= threshold must come back.
        Path file = tmp.resolve("java_zone_shape.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            long next = 0;
            for (int size : chunkSizes) {
                long[] ids = new long[size];
                for (int i = 0; i < size; i++) {
                    ids[i] = next++;
                }
                sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), new double[size]));
            }
        }
        long rows = Arrays.stream(chunkSizes).sum();

        // When
        long[] result = readLongColumnFiltered(file, "id", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(threshold)));

        // Then
        assertThat(result).containsExactlyInAnyOrder(java.util.stream.LongStream.range(threshold, rows).toArray());
    }

    static Stream<Arguments> zoneMappedChunkShapes() {
        return Stream.of(
                // a short chunk mid-file: no stride fits, so Rust must not prune at all
                Arguments.of("short middle chunk", new int[]{4, 4, 2, 4}, 10L),
                // fixed batches far below chunkSize (65 536): the stride is the batch length
                Arguments.of("fixed batches, short tail", new int[]{5, 5, 5, 3}, 7L),
                Arguments.of("one chunk", new int[]{9}, 4L),
                // vortex.zoned's 8192-row zones straddle uneven batches: a zone's stats must
                // cover rows from both batches it spans (#447)
                Arguments.of("8192-row zones across uneven batches", new int[]{5000, 5000, 7000}, 9000L),
                Arguments.of("tiny batch between zones", new int[]{20_000, 3, 20_000}, 16_384L));
    }

    @Test
    void javaWriter_jniReader_columnEncodingCandidates_readsAndFilters(@TempDir Path tmp) throws IOException {
        // Given — a column restricted to ALP/FoR/bitpacking (#461): the override must still write
        // a file vortex-jni reads and filters correctly, not just a smaller or faster one
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("p")), List.of(DTypes.F64), false);
        WriteOptions options = WriteOptions.defaults().withColumnEncoding(ColumnName.of("p"),
                io.github.dfa1.vortex.writer.ColumnEncoding.candidates(
                        io.github.dfa1.vortex.core.model.EncodingId.VORTEX_ALP,
                        io.github.dfa1.vortex.core.model.EncodingId.FASTLANES_FOR,
                        io.github.dfa1.vortex.core.model.EncodingId.FASTLANES_BITPACKED));
        int n = 30_000;
        double[] prices = new double[n];
        for (int i = 0; i < n; i++) {
            prices[i] = (5_000 + i) / 100.0;
        }
        Path file = tmp.resolve("java_column_encoding.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, options)) {
            sut.writeChunk(Map.of(ColumnName.of("p"), prices));
        }

        // When
        double[] all = readDoubleColumn(file, "p");
        List<Object> filtered = readColumnFiltered(file, "p", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("p"), Expression.literal(340.0)));

        // Then — prices run 50.00 .. 349.99 in 0.01 steps, so 340.00 .. 349.99 (1000 rows) match
        assertThat(all).containsExactly(prices);
        assertThat(filtered).hasSize(1000);
    }

    static Stream<Arguments> stringEncoders() {
        return Stream.of(
                Arguments.of(Named.of("varbin", new VarBinEncodingEncoder())),
                Arguments.of(Named.of("fsst", new FsstEncodingEncoder())),
                Arguments.of(Named.of("onpair", new OnPairEncodingEncoder())));
    }

    @ParameterizedTest
    @MethodSource("stringEncoders")
    void javaWriter_jniReader_utf8ChunkStats_inUtf8ByteOrder(EncodingEncoder encoder, @TempDir Path tmp)
            throws IOException {
        // Given — a string column's bounds live in the zone map (Rust keeps none in a flat segment's
        // array stats), and a filtered read prunes against them. The emoji is a surrogate pair: below U+E000 in UTF-16, above
        // it in UTF-8, the order Rust compares in, so a UTF-16 max (U+E000) would let a reader prune
        // the chunk holding it. The shared-prefix ids made the FSST table keep two symbols in one of
        // Rust's hash slots, and vortex-jni aborted the JVM rebuilding it to filter.
        String emoji = "\uD83D\uDE00";
        String[] keys = new String[1_000];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = String.format("EVT%010d", i);
        }
        keys[10] = emoji;
        keys[500] = "\uE000";
        Path file = tmp.resolve("java_utf8_chunk_stats.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(), List.of(encoder))) {
            sut.writeChunk(Map.of(ColumnName.of("s"), keys));
        }

        // When
        List<Object> result = readColumnFiltered(file, "s", Expression.binary(Expression.BinaryOp.EQ,
                Expression.column("s"), Expression.literal(emoji)));

        // Then
        assertThat(result).map(Object::toString).containsExactly(emoji);
    }

    @Test
    void javaWriter_jniReader_filteredUtf8_prunesOnTruncatedBounds(@TempDir Path tmp) throws IOException {
        // Given — sorted keys longer than the 64-byte bounded_max/bounded_min limit (#447), so
        // each zone stores a truncated lower bound and an incremented upper bound. A bound that
        // excluded its own zone's values would make vortex-jni drop the matching row.
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("k")), List.of(DTypes.UTF8), false);
        String prefix = "x".repeat(60);
        int batch = 7_000;
        Path file = tmp.resolve("java_long_keys.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            for (int b = 0; b < 3; b++) {
                String[] keys = new String[batch];
                for (int i = 0; i < batch; i++) {
                    keys[i] = prefix + String.format("%08d", b * batch + i);
                }
                sut.writeChunk(Map.of(ColumnName.of("k"), keys));
            }
        }
        String target = prefix + String.format("%08d", 12_345);

        // When
        List<Object> result = readColumnFiltered(file, "k", Expression.binary(Expression.BinaryOp.EQ,
                Expression.column("k"), Expression.literal(target)));
        io.github.dfa1.vortex.core.model.ArrayStats stats;
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file)) {
            stats = reader.columnStats().get(ColumnName.of("k"));
        }

        // Then — the matching row survives the truncated zone bounds. As in a Rust-written file, no
        // flat array stats hold a string bound, and the zone map's are truncated, so the column
        // reports no exact min/max.
        assertThat(result).extracting(Object::toString).containsExactly(target);
        assertThat(stats.min()).isNull();
        assertThat(stats.max()).isNull();
    }

    @Test
    void javaWriter_jniReader_zoneMapped_allNullChunkStillRoundTrips(@TempDir Path tmp) throws IOException {
        // Given — #378 regression: a nullable I64 column across 3 zone-mapped chunks where the
        // middle chunk is entirely null (no chunk-level min/max to record). Before the fix, one
        // stats-less chunk anywhere in the column dropped MIN/MAX from the zone-map for every
        // chunk, not just the offending one; Rust's own zoned schema always wraps MIN/MAX nullable
        // per zone (vortex-layout/src/layouts/zoned/schema.rs), so an all-or-nothing Java writer was
        // silently out of step with the format it claims to speak, even though every file it wrote
        // still parsed. This pins that the fixed writer round-trips through the real Rust reader:
        // it isn't enough that vortex-java's own reader tolerates the shape it now writes.
        Path file = tmp.resolve("java_zoned_null_chunk.vtx");
        DType.Struct schema = new DType.Struct(
                List.of(ColumnName.of("v")), List.of(new DType.Primitive(PType.I64, true)), false);
        WriteOptions zoneMapped = WriteOptions.cascading(0).withZoneMaps(true).withGlobalDict(false).withoutEditions();
        Long[] data = {
                0L, 1L, 2L, 3L,
                null, null, null, null,
                100L, 101L, 102L, 103L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, zoneMapped)) {
            for (int start = 0; start < data.length; start += 4) {
                sut.writeChunk(Map.of(ColumnName.of("v"), Arrays.copyOfRange(data, start, start + 4)));
            }
        }

        // Then — Rust parses the zone-map layout and returns every row, nulls included
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var values = new ArrayList<Long>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector vec = (BigIntVector) root.getVector("v");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        values.add(vec.isNull(i) ? null : vec.get(i));
                    }
                }
            }
        }
        assertThat(values).containsExactly(data);
    }

    /// Decimal columns written from `BigDecimal[]` (the writer accepted no decimal input before)
    /// must read back in vortex-jni at every storage width Rust picks from the precision (i8 … i256),
    /// nullable or not, flat or through the cascade (which may pick `vortex.decimal_byte_parts`).
    /// A full scan alone never slices; the row range and the zone-pruned filter on `id` slice the
    /// decimal buffers at row offsets, where a wrong declared alignment aborts the JVM.
    @ParameterizedTest(name = "decimal({0},{1}) nullable={2} cascading={3}")
    @MethodSource("decimalShapes")
    void javaWriter_jniReader_decimalColumn(int precision, int scale, boolean nullable, boolean cascading,
            @TempDir Path tmp) throws IOException {
        // Given — two equal 1000-row chunks (a shared zone stride), seeded random values including
        // the precision extremes and zero, every 7th row null when nullable
        DType.Struct schema = new DType.Struct(
                List.of(ColumnName.of("id"), ColumnName.of("v")),
                List.of(new DType.Primitive(PType.I64, false),
                        new DType.Decimal((byte) precision, (byte) scale, nullable)),
                false);
        java.util.Random random = new java.util.Random(precision * 31L + scale);
        java.math.BigInteger max = java.math.BigInteger.TEN.pow(precision).subtract(java.math.BigInteger.ONE);
        int rows = 2_000;
        java.math.BigDecimal[] expected = new java.math.BigDecimal[rows];
        for (int i = 0; i < rows; i++) {
            java.math.BigInteger unscaled = switch (i % 50) {
                case 0 -> max;
                case 1 -> max.negate();
                case 2 -> java.math.BigInteger.ZERO;
                default -> new java.math.BigInteger(max.bitLength(), random).mod(max.add(java.math.BigInteger.ONE))
                        .multiply(random.nextBoolean() ? java.math.BigInteger.ONE : java.math.BigInteger.ONE.negate());
            };
            expected[i] = nullable && i % 7 == 3 ? null : new java.math.BigDecimal(unscaled, scale);
        }
        Path file = tmp.resolve("java_decimal.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, cascading ? WriteOptions.cascading(3) : WriteOptions.defaults())) {
            for (int start = 0; start < rows; start += 1_000) {
                sut.writeChunk(Map.of(
                        ColumnName.of("id"), LongStream.range(start, start + 1_000L).toArray(),
                        ColumnName.of("v"), Arrays.copyOfRange(expected, start, start + 1_000)));
            }
        }

        // When
        List<Object> full = readRowRange(file, "v", 0, rows);
        List<Object> range = readRowRange(file, "v", 333, 1_777);
        List<Object> filtered = readColumnFiltered(file, "v", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(1_500L)));
        List<Object> java = readJavaDecimals(file, "v");

        // Then — same values, nulls included (vortex-jni may return partitions in a different order)
        assertThat(full).containsExactlyInAnyOrder((Object[]) expected);
        assertThat(range).containsExactlyInAnyOrder((Object[]) Arrays.copyOfRange(expected, 333, 1_777));
        assertThat(filtered).containsExactlyInAnyOrder((Object[]) Arrays.copyOfRange(expected, 1_500, rows));
        assertThat(java).as("vortex-java reader").containsExactly((Object[]) expected);
    }

    static Stream<Arguments> decimalShapes() {
        // precision picks Rust's storage width: <=2 i8, <=4 i16, <=9 i32, <=18 i64, <=38 i128, else i256
        int[][] widths = {{2, 0}, {4, 2}, {9, 2}, {18, 4}, {38, 10}, {50, 5}};
        return Arrays.stream(widths).flatMap(w -> Stream.of(
                Arguments.of(w[0], w[1], false, false),
                Arguments.of(w[0], w[1], true, false),
                Arguments.of(w[0], w[1], false, true),
                Arguments.of(w[0], w[1], true, true)));
    }

    private static List<Object> readJavaDecimals(Path file, String column) throws IOException {
        var values = new ArrayList<>();
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file);
             var chunks = reader.scan(io.github.dfa1.vortex.reader.ScanOptions.all())) {
            chunks.forEachRemaining(chunk -> {
                io.github.dfa1.vortex.reader.array.Array array = chunk.column(ColumnName.of(column));
                for (long i = 0; i < array.length(); i++) {
                    values.add(switch (array) {
                        case io.github.dfa1.vortex.reader.array.MaskedArray m -> m.isValid(i)
                                ? ((io.github.dfa1.vortex.reader.array.DecimalArray) m.inner()).getDecimal(i) : null;
                        case io.github.dfa1.vortex.reader.array.DecimalArray d -> d.getDecimal(i);
                        default -> throw new AssertionError("not a decimal: " + array);
                    });
                }
            });
        }
        return values;
    }

    private static List<Object> readColumnFiltered(Path file, String column, Expression filter) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        ScanOptions opts = ScanOptions.builder()
                                   .projection(Expression.select(new String[]{column}, Expression.root()))
                                   .filter(filter)
                                   .build();
        var values = new ArrayList<>();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    var vector = root.getVector(column);
                    for (int i = 0; i < root.getRowCount(); i++) {
                        values.add(vector.getObject(i));
                    }
                }
            }
        }
        return values;
    }

    @Test
    void javaWriter_jniReader_i32Column(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_i32.vtx");
        int[] data = {-100, 0, 1, 127, Integer.MAX_VALUE, Integer.MIN_VALUE};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_utf8Column(@TempDir Path tmp) throws IOException {
        // Given — VarBin encoding (raw bytes + offsets, no dictionary)
        Path file = tmp.resolve("java_utf8.vtx");
        String[] data = {"apple", "banana", "cherry", "date", "elderberry"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new VarBinEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_fsstUtf8Column(@TempDir Path tmp) throws IOException {
        // Given — FSST encoding: trained variable-length symbol table, escape fallback for unmatched bytes
        Path file = tmp.resolve("java_fsst_utf8.vtx");
        String[] data = {"apple", "banana", "cherry", "apricot", "avocado", "almond"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new FsstEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_fsstUtf8Column_emptySymbolTable(@TempDir Path tmp) throws IOException {
        // Given — single-byte distinct strings train no FSST symbols. The empty symbol table used to
        // be written as a 1-byte buffer declared as U64, and vortex-jni panicked ("Buffer length 1
        // must be a multiple of the scalar type's size 8"), aborting the JVM. The cascade hits this
        // on ordinary data too: a global dict's values pool of short strings.
        Path file = tmp.resolve("java_fsst_empty_symbols.vtx");
        String[] data = {"x", "y", "z"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new FsstEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_varBinViewUtf8Column_inlined(@TempDir Path tmp) throws IOException {
        // Given — VarBinView, all strings ≤12 bytes: inlined path (no data buffer)
        Path file = tmp.resolve("java_varbinview_inlined.vtx");
        String[] data = {"hi", "yo", "ok", "abc", "short", "exactly12ok!"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new VarBinViewEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_varBinViewUtf8Column_referenced(@TempDir Path tmp) throws IOException {
        // Given — VarBinView, all strings >12 bytes: reference path (data buffer present)
        Path file = tmp.resolve("java_varbinview_referenced.vtx");
        String[] data = {"this is long text", "another long string", "yet another long one", "thirteenchars!"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new VarBinViewEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_varBinViewUtf8Column_mixed(@TempDir Path tmp) throws IOException {
        // Given — VarBinView, mix of inlined (≤12) and referenced (>12) strings
        Path file = tmp.resolve("java_varbinview_mixed.vtx");
        String[] data = {"short", "this is a longer string", "hi", "medium length ok", "x", "another longer string here"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new VarBinViewEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    /// VarBinView utf8 with arbitrary strings — exercises both inlined and referenced views.
    @ParameterizedTest
    @MethodSource("varBinViewStringArrayProvider")
    void prop_varBinView_utf8_roundTripsViaRust(String[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-varbinview");
        try {
            Path file = tmp.resolve("pbt_varbinview_utf8.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                         List.of(new VarBinViewEncodingEncoder()))) {
                sut.writeChunk(Map.of(ColumnName.of("s"), data));
            }
            String[] decoded = readStringColumn(file, "s");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    @Test
    void javaWriter_jniReader_dictEncodedUtf8Column(@TempDir Path tmp) throws IOException {
        // Given — DictEncoding (DictLayoutMetadata proto + children[0]=codes, children[1]=VarBin values)
        Path file = tmp.resolve("java_dict_utf8.vtx");
        String[] data = {"apple", "banana", "cherry", "date", "elderberry"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults())) {
            // When — default pipeline selects DictEncoding for Utf8
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_jniReader_largeChunk_twoFastLanesBlocks(@TempDir Path tmp) throws IOException {
        // Given — 2048 rows = exactly 2 full 1024-element FastLanes blocks
        Path file = tmp.resolve("java_large.vtx");
        int n = 2048;
        long[] ids = new long[n];
        double[] vals = new double[n];
        for (int i = 0; i < n; i++) {
            ids[i] = i;
            vals[i] = i * 0.5;
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), vals));
        }

        // Then
        long[] decodedIds = readLongColumn(file, "id");
        assertThat(decodedIds).containsExactly(ids);
    }

    @Test
    void javaWriter_jniReader_monotonic_i64_cascading(@TempDir Path tmp) throws IOException {
        // Given — monotonic timestamps: FOR reduces to constant delta, bitpacked to ~10 bits
        Path file = tmp.resolve("java_ts.vtx");
        int n = 5_000;
        long[] ts = new long[n];
        for (int i = 0; i < n; i++) {
            ts[i] = 1_700_000_000L + (long) i * 1_000;
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.cascading(3))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), ts));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(ts);
    }

    @Test
    void javaWriter_jniReader_cascading_ohlc_columnProjection(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_cascade_proj.vtx");
        List<OhlcData.Batch> batches = OhlcData.generate(2_000, 1_000);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, OHLC_SCHEMA, WriteOptions.cascading(3))) {
            for (OhlcData.Batch b : batches) {
                sut.writeChunk(b.columns());
            }
        }

        // When — project only volume
        long[] volumes = readLongColumn(file, "volume");

        // Then
        long[] expected = batches.stream().flatMapToLong(b -> Arrays.stream(b.volume())).toArray();
        assertThat(volumes).containsExactlyInAnyOrder(expected);
    }

    /// Dict utf8 with arbitrary strings (small dict → U8 codes).
    /// Validates that random string data survives Java dict-encode → Rust JNI read.
    @ParameterizedTest
    @MethodSource("asciiStringArrayProvider")
    void prop_dictUtf8_ascii_roundTripsViaRust(String[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-ascii");
        try {
            Path file = tmp.resolve("pbt_dict_utf8_ascii.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults())) {
                sut.writeChunk(Map.of(ColumnName.of("s"), data));
            }
            String[] decoded = readStringColumn(file, "s");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    /// Dict utf8 with 257+ unique strings → forces U16 codes (crosses U8→U16 boundary at 256).
    @ParameterizedTest
    @MethodSource("u16DictStringArrayProvider")
    void prop_dictUtf8_u16Codes_roundTripsViaRust(String[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-u16");
        try {
            Path file = tmp.resolve("pbt_dict_utf8_u16.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults())) {
                sut.writeChunk(Map.of(ColumnName.of("s"), data));
            }
            String[] decoded = readStringColumn(file, "s");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    /// Dict utf8 with unicode strings (multi-byte UTF-8, CJK).
    @ParameterizedTest
    @MethodSource("unicodeStringArrayProvider")
    void prop_dictUtf8_unicode_roundTripsViaRust(String[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-unicode");
        try {
            Path file = tmp.resolve("pbt_dict_utf8_unicode.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults())) {
                sut.writeChunk(Map.of(ColumnName.of("s"), data));
            }
            String[] decoded = readStringColumn(file, "s");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    /// I64 column: full Long range (MIN_VALUE, MAX_VALUE, negatives), empty and large arrays.
    @ParameterizedTest
    @MethodSource("i64ArrayProvider")
    void prop_i64_roundTripsViaRust(long[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-i64");
        try {
            Path file = tmp.resolve("pbt_i64.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults())) {
                sut.writeChunk(Map.of(ColumnName.of("ts"), data));
            }
            long[] decoded = readLongColumn(file, "ts");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    /// F64 column: finite doubles (ALP encoding), empty and large arrays.
    @ParameterizedTest
    @MethodSource("f64ArrayProvider")
    void prop_f64_roundTripsViaRust(double[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-f64");
        try {
            Path file = tmp.resolve("pbt_f64.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, F64_SCHEMA, WriteOptions.defaults())) {
                sut.writeChunk(Map.of(ColumnName.of("v"), data));
            }
            double[] decoded = readDoubleColumn(file, "v");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    /// F32 column: finite floats, empty and large arrays.
    @ParameterizedTest
    @MethodSource("f32ArrayProvider")
    void prop_f32_roundTripsViaRust(float[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-f32");
        try {
            Path file = tmp.resolve("pbt_f32.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, F32_SCHEMA, WriteOptions.defaults())) {
                sut.writeChunk(Map.of(ColumnName.of("v"), data));
            }
            float[] decoded = readFloatColumn(file, "v");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }

    /// F64: NaN and Inf go to ALP patches (raw bits). containsExactly fails for NaN — use bitwise comparison.
    @Test
    void javaWriter_jniReader_f64_nanAndInf(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("f64_nan_inf.vtx");
        double[] data = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, 1.5, -1.5};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F64_SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        double[] decoded = readDoubleColumn(file, "v");
        assertBitwiseEqualsF64(decoded, data);
    }

    /// F32: same as F64 — NaN and Inf go to ALP patches, require bitwise comparison.
    @Test
    void javaWriter_jniReader_f32_nanAndInf(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("f32_nan_inf.vtx");
        float[] data = {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0.0f, 1.5f, -1.5f};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F32_SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        float[] decoded = readFloatColumn(file, "v");
        assertBitwiseEqualsF32(decoded, data);
    }

    /// F16: PrimitiveEncoding stores raw short bits — NaN and Inf are just bit patterns.
    /// Failed until #515: Java wrote F16 min/max statistics as f32 scalars, which Rust rejects.
    @Test
    void javaWriter_jniReader_f16_nanAndInf(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("f16_nan_inf.vtx");
        // Half-precision: +Inf=0x7C00, -Inf=0xFC00, quiet NaN=0x7E00, 1.0=0x3C00, 0.0=0x0000
        short[] data = {(short) 0x7E00, (short) 0x7C00, (short) 0xFC00, (short) 0x3C00, (short) 0x0000};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F16_SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        short[] decoded = readHalfColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_zigzag_i32(@TempDir Path tmp) throws IOException {
        // Given — ZigZag: signed integers with negatives exercise both encode paths
        Path file = tmp.resolve("java_zigzag_i32.vtx");
        int[] data = {-1000, -1, 0, 1, 127, -127, Integer.MIN_VALUE / 2, Integer.MAX_VALUE / 2};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults(),
                     List.of(new ZigZagEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_zigzag_i64(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_zigzag_i64.vtx");
        long[] data = {Long.MIN_VALUE / 2, -1L, 0L, 1L, Long.MAX_VALUE / 2};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new ZigZagEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_runEnd_i32(@TempDir Path tmp) throws IOException {
        // Given — RunEnd: runs of same value exercise the run-length proto serialization
        Path file = tmp.resolve("java_runend_i32.vtx");
        int[] data = {10, 10, 10, 20, 20, 30, 30, 30, 30};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults(),
                     List.of(new RunEndEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_runEnd_i64(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_runend_i64.vtx");
        long[] data = {100L, 100L, 200L, 200L, 200L, 300L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new RunEndEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    /// Cascaded delta (outside the default core edition, so editions disabled; Rust's DeltaScheme, issue #410): bases and deltas go through
    /// the cascade (FoR / bit-packing) instead of raw buffers. vortex-jni must read the column back on
    /// a full scan, a mid-chunk row range, and a zone-pruned filter, which slice the delta children.
    @Test
    void javaWriter_jniReader_delta_cascading_withoutEditions(@TempDir Path tmp) throws IOException {
        // Given — 2 equal chunks of ~1s jittered timestamps (delta wins over FoR here)
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("id"), ColumnName.of("ts")),
                List.of(DTypes.I64, DTypes.I64), false);
        java.util.Random random = new java.util.Random(7);
        int rows = 16_384;
        long[] ts = new long[rows];
        for (int i = 0; i < rows; i++) {
            ts[i] = 1_700_000_000_000L + i * 1_000L + random.nextInt(1_000);
        }
        Path file = tmp.resolve("java_delta_cascade.vtx");
        WriteOptions options = WriteOptions.cascading(3).withoutEditions();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, options)) {
            for (int start = 0; start < rows; start += 8_192) {
                sut.writeChunk(Map.of(
                        ColumnName.of("id"), LongStream.range(start, start + 8_192L).toArray(),
                        ColumnName.of("ts"), Arrays.copyOfRange(ts, start, start + 8_192)));
            }
        }

        // When
        List<Object> full = readRowRange(file, "ts", 0, rows);
        List<Object> range = readRowRange(file, "ts", 1_501, 12_345);
        List<Object> filtered = readColumnFiltered(file, "ts", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(12_000L)));

        // Then
        assertThat(full).containsExactlyInAnyOrderElementsOf(slice(Arrays.stream(ts).boxed(), 0, rows));
        assertThat(range).containsExactlyInAnyOrderElementsOf(slice(Arrays.stream(ts).boxed(), 1_501, 12_345));
        assertThat(filtered).containsExactlyInAnyOrderElementsOf(slice(Arrays.stream(ts).boxed(), 12_000, rows));
    }

    /// Float RLE (Rust's FloatRLEScheme): the writer used to refuse floats outright. Rust must read
    /// the raw-bit runs back losslessly, -0.0 and a NaN payload included.
    @Test
    void javaWriter_rustReader_rle_f64(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_rle_f64.vtx");
        double nanPayload = Double.longBitsToDouble(0x7ff8_0000_0000_0042L);
        double[] data = new double[3_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = switch (i / 500) {
                case 0 -> 1.25;
                case 1 -> -0.0;
                case 2 -> 0.0;
                case 3 -> nanPayload;
                default -> -7.5;
            };
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F64_SCHEMA, WriteOptions.defaults(),
                     List.of(new RleEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        double[] decoded = readDoubleColumn(file, "v");
        assertThat(Arrays.stream(decoded).mapToLong(Double::doubleToRawLongBits).toArray())
                .containsExactly(Arrays.stream(data).mapToLong(Double::doubleToRawLongBits).toArray());
    }

    /// Float RLE through the cascade: its values child is a double[] the compressor may hand to
    /// ALP; whatever wins, vortex-jni must read the column back exactly.
    @Test
    void javaWriter_jniReader_rle_f64_cascading(@TempDir Path tmp) throws IOException {
        // Given — long runs of a few prices: RLE territory
        Path file = tmp.resolve("java_rle_f64_cascade.vtx");
        double[] prices = {19.99, 24.5, 7.25};
        double[] data = new double[20_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = prices[(i / 700) % prices.length];
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F64_SCHEMA, WriteOptions.cascading(3))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        assertThat(readDoubleColumn(file, "v")).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_rle_i32(@TempDir Path tmp) throws IOException {
        // Given — FastLanes RLE: chunk-based RLE with offset; exercises chunk boundary proto fields
        Path file = tmp.resolve("java_rle_i32.vtx");
        int[] data = {5, 5, 5, 7, 7, 5, 5, 5, 5, 9};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults(),
                     List.of(new RleEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_rle_i64(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_rle_i64.vtx");
        long[] data = {1L, 1L, 1L, 2L, 2L, 2L, 3L, 3L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new RleEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_constant_i32(@TempDir Path tmp) throws IOException {
        // Given — Constant: scalar proto serialization and row count metadata
        Path file = tmp.resolve("java_constant_i32.vtx");
        int[] data = {42, 42, 42, 42, 42};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults(),
                     List.of(new ConstantEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_sparse_i32(@TempDir Path tmp) throws IOException {
        // Given — Sparse: mostly-zero data; exercises patch indices + endianness of offset field
        Path file = tmp.resolve("java_sparse_i32.vtx");
        int[] data = {0, 0, 7, 0, 0, 0, 13, 0, 0, 0};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults(),
                     List.of(new SparseEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_delta_i64(@TempDir Path tmp) throws IOException {
        // Given — FastLanes delta: monotonic data with varied positive steps. The encoder pads to a
        // 1024-element chunk and stores per-lane bases + deltas; Rust must trim back to n rows.
        Path file = tmp.resolve("java_delta_i64.vtx");
        long[] data = new long[50];
        long acc = 1_000L;
        for (int i = 0; i < data.length; i++) {
            acc += 1 + (i % 7);
            data[i] = acc;
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults().withoutEditions(),
                     List.of(new DeltaEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_masked_nullableI64(@TempDir Path tmp) throws IOException {
        // Given — nullable primitive I64 with interleaved nulls. The default write path wraps a
        // nullable column as MaskedEncoding → PrimitiveEncoding (values + validity bool child).
        // This is the direct Masked-over-primitive layout; nullable_date only covers Masked → Ext.
        Path file = tmp.resolve("java_masked_i64.vtx");
        DType.Struct schema = new DType.Struct(
                List.of(ColumnName.of("v")),
                List.of(new DType.Primitive(PType.I64, true)),
                false);
        Long[] data = {10L, null, 30L, null, 50L, 60L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When — boxed Long[] via the map entry point routes through the nullable → masked path
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then — Rust reads a nullable BigInt vector; null positions survive, values round-trip
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var values = new ArrayList<Long>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector vec = (BigIntVector) root.getVector("v");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        values.add(vec.isNull(i) ? null : vec.get(i));
                    }
                }
            }
        }
        assertThat(values).containsExactly(10L, null, 30L, null, 50L, 60L);
    }

    @Test
    void javaWriter_rustReader_masked_nullableUtf8(@TempDir Path tmp) throws IOException {
        // Given — nullable Utf8 via the default write path. Nullable utf8 now unifies on the
        // NullableData carrier, so it routes through MaskedEncoding → VarBin (values + validity)
        // like nullable primitives. Regression guard: this path used to NPE in VarBin on the null
        // element because no masked wrapper was inserted for String[]-with-nulls.
        Path file = tmp.resolve("java_masked_utf8.vtx");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("s")), List.of(new DType.Utf8(true)), false);
        String[] data = {"alpha", null, "gamma", null, "epsilon"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then — Rust reads the nullable Utf8 vector; null positions survive, values round-trip
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var values = new ArrayList<String>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    ValueVector vec = root.getVector("s");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        values.add(vec.isNull(i) ? null : vec.getObject(i).toString());
                    }
                }
            }
        }
        assertThat(values).containsExactly("alpha", null, "gamma", null, "epsilon");
    }

    @Test
    void javaWriter_rustReader_nullableLowCardUtf8_nullAsDictEntry(@TempDir Path tmp) throws IOException {
        // Given — a nullable low-cardinality Utf8 column dict-encoded per chunk (global dict off,
        // as for a column demoted from it). Like Rust's dict builder, the writer now
        // stores null as one more dictionary entry, invalid in the pool's own validity, with
        // non-nullable codes and no row-level vortex.masked bitmap. Rust reads the codes'
        // nullability from DictMetadata.is_nullable_codes, so the metadata must say `false`
        // explicitly or the codes child would be read as nullable.
        Path file = tmp.resolve("java_nullable_lowcard_utf8.vtx");
        ColumnName id = ColumnName.of("id");
        ColumnName s = ColumnName.of("s");
        DType.Struct schema = new DType.Struct(List.of(id, s), List.of(DTypes.I64, new DType.Utf8(true)), false);
        String[] categories = {"alpha", "beta", "gamma", "delta"};
        int n = 4_000;
        long[] ids = new long[n];
        String[] data = new String[n];
        for (int i = 0; i < n; i++) {
            ids[i] = i;
            data[i] = (i % 7 == 0) ? null : categories[i % categories.length];
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.cascading(3).withGlobalDict(false))) {
            // When
            sut.writeChunk(Map.of(id, ids, s, data));
        }

        // Then — the column is a dict whose pool carries the null, not a masked wrapper
        try (var vf = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            var tree = io.github.dfa1.vortex.inspect.InspectorTree.build(vf);
            assertThat(tree.segmentEncodings().values()).contains("vortex.dict").doesNotContain("vortex.masked");
        }
        // And vortex-jni reads every row back, full scan and filtered
        List<Object> full = readColumnFiltered(file, "s", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(0L)));
        assertThat(full).map(v -> v == null ? null : v.toString()).containsExactly(data);
        List<Object> filtered = readColumnFiltered(file, "s", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(3_000L)));
        assertThat(filtered).map(v -> v == null ? null : v.toString())
                .containsExactly(Arrays.copyOfRange(data, 3_000, n));
        // And the Java reader agrees
        var javaRead = new ArrayList<String>();
        try (var vf = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll());
             var iter = vf.scan(io.github.dfa1.vortex.reader.ScanOptions.columns(ColumnName.of("s")))) {
            iter.forEachRemaining(c -> {
                io.github.dfa1.vortex.reader.array.Array arr = c.column(ColumnName.of("s"));
                for (long i = 0; i < arr.length(); i++) {
                    javaRead.add(arr instanceof io.github.dfa1.vortex.reader.array.MaskedArray m
                            ? (m.isValid(i) ? ((io.github.dfa1.vortex.reader.array.VarBinArray) m.inner()).getString(i) : null)
                            : ((io.github.dfa1.vortex.reader.array.VarBinArray) arr).getString(i));
                }
            });
        }
        assertThat(javaRead).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_bool_boolEncoding(@TempDir Path tmp) throws IOException {
        // Given — BoolEncoding: bit-packed boolean column
        Path file = tmp.resolve("java_bool.vtx");
        boolean[] data = {true, false, true, true, false, false, true};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, BOOL_SCHEMA, WriteOptions.defaults(),
                     List.of(new BoolEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("b"), data));
        }

        // Then
        boolean[] decoded = readBoolColumn(file, "b");
        assertThat(decoded).containsExactly(data[0], data[1], data[2], data[3], data[4], data[5], data[6]);
    }

    // ── new reader helpers ────────────────────────────────────────────────────

    @Test
    void javaWriter_rustReader_bool_byteBoolEncoding(@TempDir Path tmp) throws IOException {
        // Given — ByteBoolEncoding: one byte per bool (uncompressed), exercises different wire format
        Path file = tmp.resolve("java_bytebool.vtx");
        boolean[] data = {false, true, false, true, true};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, BOOL_SCHEMA, WriteOptions.defaults(),
                     List.of(new ByteBoolEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("b"), data));
        }

        // Then
        boolean[] decoded = readBoolColumn(file, "b");
        assertThat(decoded).containsExactly(data[0], data[1], data[2], data[3], data[4]);
    }

    @Test
    void javaWriter_rustReader_nullColumn(@TempDir Path tmp) throws IOException {
        // Given — NullEncoding: entire column is null; exercises Null DType + empty EncodeNode
        Path file = tmp.resolve("java_null.vtx");
        long rowCount = 7L;
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, NULL_SCHEMA, WriteOptions.defaults(),
                     List.of(new NullEncodingEncoder()))) {
            // When — data is ignored by NullEncoding; pass long[] to satisfy arrayLength
            sut.writeChunk(Map.of(ColumnName.of("n"), new long[(int) rowCount]));
        }

        // Then
        long count = readRowCount(file);
        assertThat(count).isEqualTo(rowCount);
    }

    @Test
    void javaWriter_rustReader_zstd_i64(@TempDir Path tmp) throws IOException {
        // Given — ZstdEncoding: compressed primitive; exercises zstd frame magic + frame header
        Path file = tmp.resolve("java_zstd_i64.vtx");
        long[] data = {1L, 2L, 3L, 4L, 1000L, 9999L, Long.MAX_VALUE};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new ZstdEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_zstd_utf8(@TempDir Path tmp) throws IOException {
        // Given — ZstdEncoding: compressed Utf8; exercises length-prefix framing + zstd magic
        Path file = tmp.resolve("java_zstd_utf8.vtx");
        String[] data = {"hello", "world", "from", "zstd"};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(new ZstdEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        String[] decoded = readStringColumn(file, "s");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_zstdTextFrames_fullAndRowRange(@TempDir Path tmp) throws IOException {
        // Given — the compact preset's text Zstd writes 8192 values per frame as Rust does (#636):
        // 20,000 strings are three frames, and the row range below starts in the second frame and
        // ends in the third, so Rust must decompress the frames it overlaps and slice them
        Path file = tmp.resolve("java_zstd_text_frames.vtx");
        String[] data = new String[20_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = "value-" + i + "/" + (i % 97);
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, STRING_SCHEMA, WriteOptions.defaults(),
                     List.of(ZstdEncodingEncoder.forText()))) {
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // When
        String[] full = readStringColumn(file, "s");
        String[] range = readStringColumn(file, "s", 9_000, 17_000);

        // Then
        assertThat(full).containsExactly(data);
        assertThat(range).containsExactly(java.util.Arrays.copyOfRange(data, 9_000, 17_000));
    }

    @Test
    void javaWriter_rustReader_zstd_multiFrameI64(@TempDir Path tmp) throws IOException {
        // Given — ZstdEncoding split into frames of 3 values: 7 values -> 3 frames (3, 3, 1), each
        // an independently compressed zstd frame with its own ZstdFrameMetadata. Verifies the
        // multi-frame wire layout against the Rust reader.
        Path file = tmp.resolve("java_zstd_multiframe_i64.vtx");
        long[] data = {1L, 2L, 3L, 4L, 5L, 6L, 7L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new ZstdEncodingEncoder(3)))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_zstd_nullableI64(@TempDir Path tmp) throws IOException {
        // Given — nullable primitive I64 written with ZstdEncoding. A configured zstd encoder
        // declares acceptsNullable, so the writer routes the NullableData straight to it instead
        // of masked-wrapping: zstd strips nulls before compression and emits validity as child[0].
        // Verifies that nullable-zstd layout against the Rust reader.
        Path file = tmp.resolve("java_zstd_nullable_i64.vtx");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("v")), List.of(new DType.Primitive(PType.I64, true)), false);
        Long[] data = {10L, null, 30L, null, 50L, 60L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults(),
                     List.of(new ZstdEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then — Rust reads a nullable BigInt vector; null positions survive, values round-trip
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var values = new ArrayList<Long>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector vec = (BigIntVector) root.getVector("v");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        values.add(vec.isNull(i) ? null : vec.get(i));
                    }
                }
            }
        }
        assertThat(values).containsExactly(10L, null, 30L, null, 50L, 60L);
    }

    @Test
    void javaWriter_rustReader_zstd_nullableUtf8(@TempDir Path tmp) throws IOException {
        // Given — nullable Utf8 written with ZstdEncoding. Nullable string columns reach the zstd
        // encoder directly (a String[] carrying nulls is not the NullableData shape that
        // writeSegment masked-wraps), so this exercises the encoder's nullable varbin path against
        // the Rust reader: nulls stripped before compression, validity emitted as child[0].
        Path file = tmp.resolve("java_zstd_nullable_utf8.vtx");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("s")), List.of(new DType.Utf8(true)), false);
        String[] data = {"hello", null, "world", null};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults(),
                     List.of(new ZstdEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then — Rust reads the nullable Utf8 vector; null positions survive, values round-trip
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var values = new ArrayList<String>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    ValueVector vec = root.getVector("s");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        values.add(vec.isNull(i) ? null : vec.getObject(i).toString());
                    }
                }
            }
        }
        assertThat(values).containsExactly("hello", null, "world", null);
    }

    @Test
    void javaWriter_rustReader_list_i64(@TempDir Path tmp) throws IOException {
        // Given — ListEncoding: exercises elements_len + offset_ptype proto fields (byte-order risk)
        Path file = tmp.resolve("java_list_i64.vtx");
        long[] elements = {10L, 20L, 30L, 40L, 50L, 60L};
        long[] offsets = {0L, 2L, 2L, 5L, 6L};  // lists: [10,20], [], [30,40,50], [60]
        ListData data = new ListData(elements, offsets, 4L);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, LIST_I64_SCHEMA, WriteOptions.defaults(),
                     List.of(new ListEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("items"), data));
        }

        // Then
        long[] flatElements = readListLongColumn(file, "items");
        assertThat(flatElements).containsExactly(elements);
    }

    @Test
    void javaWriter_rustReader_listView_i64(@TempDir Path tmp) throws IOException {
        // Given — ListViewEncoding: offset+size pairs in proto; exercises U16 vs U32 ptype risk
        Path file = tmp.resolve("java_listview_i64.vtx");
        long[] elements = {1L, 2L, 3L, 4L, 5L};
        int[] offsets = {0, 2, 2, 4};    // lists start at these positions
        int[] sizes = {2, 0, 2, 1};       // list lengths: [1,2], [], [3,4], [5]
        ListViewData data = new ListViewData(elements, offsets, sizes, 4L);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, LIST_I64_SCHEMA, WriteOptions.defaults(),
                     List.of(new ListViewEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("items"), data));
        }

        // Then — Rust normalizes ListView to List on read; verify flattened elements
        long[] flatElements = readListLongColumn(file, "items");
        assertThat(flatElements).containsExactly(elements);
    }

    @Test
    void javaWriter_rustReader_cascading_withCompact_f64(@TempDir Path tmp) throws IOException {
        // Given — compact lets Pco compete for high-cardinality F64; Rust must decode vortex.pco
        Path file = tmp.resolve("java_compact_cascade_f64.vtx");
        int n = 2_000;
        double[] data = new double[n];
        for (int i = 0; i < n; i++) {
            data[i] = i * 1.37 + 3.14;
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F64_SCHEMA, WriteOptions.cascading(3).withCompact(true))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then — Rust reader must decode the file (whether via ALP or Pco, value-equal)
        double[] decoded = readDoubleColumn(file, "v");
        assertBitwiseEqualsF64(decoded, data);
    }

    @Test
    void javaWriter_rustReader_primitiveDictEncoding_i64(@TempDir Path tmp) throws IOException {
        // Given — the `vortex.dict` ENCODING on a primitive column, which is a different path from
        // the global-dict LAYOUT exercised by javaWriter_rustReader_globalDict_i64 below. Global
        // dict is off so the cascade competition picks the encoding itself, and the values are few
        // but far apart so dict beats FoR + bitpacking (a narrow range would let bitpacking win and
        // silently stop testing dict at all).
        //
        // This path used to write a 1-byte metadata holding only the code ptype, with children
        // ordered [values, codes]. Our own reader still accepts that shape, so every Java-only
        // round-trip passed while the Rust reader rejected the file outright with
        // "failed to decode Protobuf message: invalid tag value: 0".
        Path file = tmp.resolve("java_dict_encoding_i64.vtx");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("v")), List.of(DTypes.I64), false);
        long[] pool = {-8_000_000_000_000L, 77L, 4_100_000_000_000L, -3L, 9_000_000_000_000L, 12345L, -7_777_777_777L};
        long[] data = new long[4096];
        for (int i = 0; i < data.length; i++) {
            data[i] = pool[i % pool.length];
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.cascading(3).withGlobalDict(false))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        assertThat(readLongColumn(file, "v")).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_globalDict_i64(@TempDir Path tmp) throws IOException {
        // Given — low-cardinality I64 column triggers global dict across two chunks
        Path file = tmp.resolve("java_globaldict_i64.vtx");
        DType.Struct schema = new DType.Struct(
                List.of(ColumnName.of("v")),
                List.of(DTypes.I64),
                false);
        long[] chunk1 = {1L, 2L, 3L, 1L, 2L, 3L, 1L, 2L};
        long[] chunk2 = {3L, 1L, 2L, 3L, 1L, 2L, 3L, 1L};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), chunk1));
            sut.writeChunk(Map.of(ColumnName.of("v"), chunk2));
        }

        // Then — Rust must decode the DictLayout and return original values
        long[] all = new long[chunk1.length + chunk2.length];
        System.arraycopy(chunk1, 0, all, 0, chunk1.length);
        System.arraycopy(chunk2, 0, all, chunk1.length, chunk2.length);
        long[] decoded = readLongColumn(file, "v");
        assertThat(decoded).containsExactly(all);
    }

    @Test
    void javaWriter_rustReader_globalDict_f64(@TempDir Path tmp) throws IOException {
        // Given — low-cardinality F64 column (e.g. a status field stored as float) triggers global dict
        Path file = tmp.resolve("java_globaldict_f64.vtx");
        DType.Struct schema = new DType.Struct(
                List.of(ColumnName.of("v")),
                List.of(DTypes.F64),
                false);
        double[] chunk1 = {1.0, 2.0, 3.0, 1.0, 2.0, 3.0, 1.0, 2.0};
        double[] chunk2 = {3.0, 1.0, 2.0, 3.0, 1.0, 2.0, 3.0, 1.0};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), chunk1));
            sut.writeChunk(Map.of(ColumnName.of("v"), chunk2));
        }

        // Then
        double[] all = new double[chunk1.length + chunk2.length];
        System.arraycopy(chunk1, 0, all, 0, chunk1.length);
        System.arraycopy(chunk2, 0, all, chunk1.length, chunk2.length);
        double[] decoded = readDoubleColumn(file, "v");
        assertThat(decoded).containsExactly(all);
    }

    @Test
    void javaWriter_rustReader_globalDict_nullableBinary(@TempDir Path tmp) throws IOException {
        // Given — a low-cardinality nullable Binary column over two chunks. Rust's dict layout admits
        // Primitive | Utf8 | Binary; the Java writer left Binary out, so this column was never
        // dict-encoded. Equal values arrive as distinct byte[] instances, so the dedup must compare
        // content; the empty value and nulls sit on the edges of the VarBin pool and the codes mask.
        Path file = tmp.resolve("java_globaldict_binary.vtx");
        ColumnName id = ColumnName.of("id");
        ColumnName b = ColumnName.of("b");
        DType.Struct schema = new DType.Struct(List.of(id, b), List.of(DTypes.I64, new DType.Binary(true)), false);
        int rowsPerChunk = 1_000;
        List<byte[]> expected = new ArrayList<>();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            for (int c = 0; c < 2; c++) {
                long[] ids = new long[rowsPerChunk];
                byte[][] values = new byte[rowsPerChunk][];
                for (int i = 0; i < rowsPerChunk; i++) {
                    int row = c * rowsPerChunk + i;
                    ids[i] = row;
                    values[i] = switch (row % 4) {
                        case 0 -> null;
                        case 1 -> new byte[0];
                        case 2 -> new byte[]{1, 2, 3};
                        default -> new byte[]{(byte) 0xFF};
                    };
                    expected.add(values[i]);
                }
                sut.writeChunk(Map.of(id, ids, b, values));
            }
        }

        // Then — the column is a global dict layout, and vortex-jni reads every row back, full scan
        // and filtered (zone pruning over the dict column's per-chunk stats)
        try (var vf = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            var tree = io.github.dfa1.vortex.inspect.InspectorTree.build(vf);
            assertThat(tree.root().children())
                    .filteredOn(n -> n.fieldName().equals(java.util.Optional.of("b")))
                    .singleElement()
                    .satisfies(n -> assertThat(hasDictLayout(n)).as("Binary column is a dict layout").isTrue());
        }
        List<Object> full = readColumnFiltered(file, "b", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(0L)));
        assertThat(full).containsExactlyElementsOf(expected);
        List<Object> filtered = readColumnFiltered(file, "b", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(1_500L)));
        assertThat(filtered).containsExactlyElementsOf(expected.subList(1_500, expected.size()));
    }

    @Test
    void javaWriter_rustReader_globalDict_nullableF64_nullAsDictEntry(@TempDir Path tmp) throws IOException {
        // Given — a nullable low-cardinality F64 column (taxi Airport_fee's shape: one dominant value,
        // two rare ones, nulls) over two chunks. Its global dict now stores null as an invalid pool
        // entry with non-nullable codes and declares is_nullable_codes = false, as Rust's dict
        // layout writer does; the null rows must come back null through that pool entry alone.
        Path file = tmp.resolve("java_globaldict_nullable_f64.vtx");
        ColumnName id = ColumnName.of("id");
        ColumnName fee = ColumnName.of("fee");
        DType.Struct schema = new DType.Struct(List.of(id, fee),
                List.of(DTypes.I64, new DType.Primitive(PType.F64, true)), false);
        int rowsPerChunk = 1_000;
        List<Object> expected = new ArrayList<>();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            for (int c = 0; c < 2; c++) {
                long[] ids = new long[rowsPerChunk];
                Double[] values = new Double[rowsPerChunk];
                for (int i = 0; i < rowsPerChunk; i++) {
                    int row = c * rowsPerChunk + i;
                    ids[i] = row;
                    values[i] = row % 10 == 3 ? null : row % 17 == 0 ? 1.75 : row % 101 == 0 ? -1.75 : 0.0;
                    expected.add(values[i]);
                }
                sut.writeChunk(Map.of(id, ids, fee, values));
            }
        }

        // Then — a dict layout, and vortex-jni reads every row back, full scan and filtered
        try (var vf = io.github.dfa1.vortex.reader.VortexReader.open(file,
                io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
            var tree = io.github.dfa1.vortex.inspect.InspectorTree.build(vf);
            assertThat(tree.root().children())
                    .filteredOn(n -> n.fieldName().equals(java.util.Optional.of("fee")))
                    .singleElement()
                    .satisfies(n -> assertThat(dictLayoutMetadata(n))
                            .as("vortex-jni's Airport_fee dict metadata: U16 codes, non-nullable, all_values_referenced=false (#473)")
                            .containsExactly(0x08, 0x01, 0x10, 0x00, 0x18, 0x00));
        }
        List<Object> full = readColumnFiltered(file, "fee", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(0L)));
        assertThat(full).containsExactlyElementsOf(expected);
        List<Object> filtered = readColumnFiltered(file, "fee", Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(1_500L)));
        assertThat(filtered).containsExactlyElementsOf(expected.subList(1_500, expected.size()));
    }

    private static byte[] dictLayoutMetadata(io.github.dfa1.vortex.inspect.InspectorTree.Node node) {
        if (node.layout().isDict()) {
            return node.layout().metadata().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
        }
        for (var child : node.children()) {
            byte[] meta = dictLayoutMetadata(child);
            if (meta != null) {
                return meta;
            }
        }
        return null;
    }

    private static boolean hasDictLayout(io.github.dfa1.vortex.inspect.InspectorTree.Node node) {
        if (node.layout().isDict()) {
            return true;
        }
        for (var child : node.children()) {
            if (hasDictLayout(child)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void javaWriter_rustReader_extensionWithNullMetadata(@TempDir Path tmp) throws IOException {
        // Given — an extension dtype with no metadata, here vortex.json (Utf8 storage), which the
        // vortex-jni session registers. The writer used to omit the metadata field when there was
        // none, and Rust refuses an absent field ("failed to parse extension metadata") for the
        // whole file, even when only a sibling column is projected.
        Path file = tmp.resolve("java_json_null_metadata.vtx");
        DType.Extension json = new DType.Extension(ExtensionId.VORTEX_JSON, DTypes.UTF8,
                io.github.dfa1.vortex.core.model.OpaqueMetadata.EMPTY, false);
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("id"), ColumnName.of("j")),
                List.of(DTypes.I64, json), false);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{7L, 8L},
                    ColumnName.of("j"), new String[]{"{\"a\":1}", "[]"}));
        }

        // Then — vortex-jni opens the file and reads the sibling column
        Scan scan = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString())
                .scan(ScanOptions.builder()
                        .projection(Expression.select(new String[]{"id"}, Expression.root()))
                        .ordered(true)
                        .build());
        var ids = new ArrayList<Long>();
        while (scan.hasNext()) {
            try (ArrowReader reader = scan.next().scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    BigIntVector vec = (BigIntVector) reader.getVectorSchemaRoot().getVector("id");
                    for (int i = 0; i < vec.getValueCount(); i++) {
                        ids.add(vec.get(i));
                    }
                }
            }
        }
        assertThat(ids).containsExactly(7L, 8L);
    }

    @Test
    void invalidBuiltInExtensionDtype_refusedByJavaAndRust(@TempDir Path tmp) throws IOException {
        // Given — vortex.timestamp over I32 storage, which Rust's validate_dtype refuses ("vortex.timestamp
        // storage must be i64, got i32" since 0.95). Java used to write and read it.
        DType.Extension invalid = new DType.Extension(ExtensionId.VORTEX_TIMESTAMP, DTypes.I32,
                new io.github.dfa1.vortex.core.model.TimestampMetadata(io.github.dfa1.vortex.core.model.TimeUnit.Milliseconds, null),
                false);
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("ts")), List.of(invalid), false);
        Path file = tmp.resolve("timestamp_i32.vtx");

        // When / Then — the default writer refuses it at create
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> VortexWriter.create(ch, schema, WriteOptions.defaults()))
                    .isInstanceOf(io.github.dfa1.vortex.core.error.VortexException.class)
                    .hasMessageContaining("storage dtype must be I64");
        }

        // And — such a file, from another writer, is refused on read by both Java and vortex-jni.
        // No Java write path emits it any more, so write the column under a custom id of the same
        // length and rename it in place: a FlatBuffer string is stored verbatim, once.
        DType.Struct disguised = new DType.Struct(List.of(ColumnName.of("ts")), List.of(new DType.Extension(
                ExtensionId.parse("vortex.timestamq"), DTypes.I32,
                new io.github.dfa1.vortex.core.model.OpaqueMetadata(MemorySegment.ofArray(new byte[]{2, 0, 0})), false)),
                false);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
             var writer = VortexWriter.create(ch, disguised, WriteOptions.defaults())) {
            writer.writeChunk(Map.of(ColumnName.of("ts"), new int[]{1, 2}));
        }
        String bytes = Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(bytes.indexOf("vortex.timestamq")).isEqualTo(bytes.lastIndexOf("vortex.timestamq")).isNotNegative();
        Files.writeString(file, bytes.replace("vortex.timestamq", "vortex.timestamp"), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThatThrownBy(() -> io.github.dfa1.vortex.reader.VortexReader.open(file))
                .isInstanceOf(io.github.dfa1.vortex.core.error.VortexException.class)
                .hasMessageContaining("storage dtype must be I64");
        String uri = file.toAbsolutePath().toUri().toString();
        assertThatThrownBy(() -> DataSource.open(SESSION, uri).scan(ScanOptions.of()))
                .hasMessageContaining("vortex.timestamp storage must be i64");
    }

    @Test
    void javaWriter_rustReader_nullable_date(@TempDir Path tmp) throws IOException {
        // Given — nullable vortex.date column; row 1 is null.
        // Validates MaskedEncoding → ExtEncoding → PrimitiveEncoding layout survives Java→Rust read.
        Path file = tmp.resolve("java_nullable_date.vtx");
        LocalDate d0 = LocalDate.of(1996, 2, 12);
        LocalDate d2 = LocalDate.of(2026, 6, 10);
        DType.Extension dateDtype = DateExtensionEncoder.INSTANCE.dtype(true);
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("d")), List.of(dateDtype), false);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("d"), Arrays.asList(d0, null, d2)));
        }

        // Then — Rust reads Date32 vector; row 1 null, rows 0/2 round-trip as epoch-day
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var dates = new ArrayList<LocalDate>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    DateDayVector vec = (DateDayVector) root.getVector("d");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        dates.add(vec.isNull(i) ? null : LocalDate.ofEpochDay(vec.get(i)));
                    }
                }
            }
        }
        assertThat(dates).containsExactly(d0, null, d2);
    }

    @Test
    void javaWriter_rustReader_nullable_time(@TempDir Path tmp) throws IOException {
        // Given — nullable vortex.time(ms) column; row 1 is null.
        // Default unit is milliseconds → int32 storage → Arrow Time32(ms) on read.
        Path file = tmp.resolve("java_nullable_time.vtx");
        LocalTime t0 = LocalTime.of(1, 1, 1);
        LocalTime t2 = LocalTime.of(12, 30, 0);
        DType.Extension timeDtype = TimeExtensionEncoder.INSTANCE.dtype(true);
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("t")), List.of(timeDtype), false);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("t"), Arrays.asList(t0, null, t2)));
        }

        // Then — Rust reads Time32(ms) vector; row 1 null, rows 0/2 round-trip as millis-of-day
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var times = new ArrayList<LocalTime>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    TimeMilliVector vec = (TimeMilliVector) root.getVector("t");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        times.add(vec.isNull(i) ? null : LocalTime.ofNanoOfDay((long) vec.get(i) * 1_000_000L));
                    }
                }
            }
        }
        assertThat(times).containsExactly(t0, null, t2);
    }

    @Test
    void javaWriter_rustReader_nullable_timestamp(@TempDir Path tmp) throws IOException {
        // Given — nullable vortex.timestamp(ms, no tz) column; row 1 is null.
        // Default unit is milliseconds → int64 storage → Arrow Timestamp(ms) on read.
        Path file = tmp.resolve("java_nullable_timestamp.vtx");
        Instant ts0 = Instant.ofEpochMilli(1_749_538_800_000L);
        Instant ts2 = Instant.ofEpochMilli(0L);
        DType.Extension tsDtype = TimestampExtensionEncoder.INSTANCE.dtype(true);
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("ts")), List.of(tsDtype), false);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), Arrays.asList(ts0, null, ts2)));
        }

        // Then — Rust reads Timestamp(ms) vector; row 1 null, rows 0/2 round-trip as epoch millis
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var timestamps = new ArrayList<Instant>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    TimeStampMilliVector vec = (TimeStampMilliVector) root.getVector("ts");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        timestamps.add(vec.isNull(i) ? null : Instant.ofEpochMilli(vec.get(i)));
                    }
                }
            }
        }
        assertThat(timestamps).containsExactly(ts0, null, ts2);
    }

    @Test
    void javaWriter_rustReader_nullable_uuid(@TempDir Path tmp) throws IOException {
        // Given — nullable vortex.uuid column; row 1 is null. Rust exports vortex.uuid as Arrow's
        // arrow.uuid extension (vortex-data/vortex#11224; before 0.92 it could not export it at all).
        Path file = tmp.resolve("java_nullable_uuid.vtx");
        UUID u0 = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        UUID u2 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        DType.Extension uuidDtype = UuidExtensionEncoder.INSTANCE.dtype(true);
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("u")), List.of(uuidDtype), false);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("u"), Arrays.asList(u0, null, u2)));
        }

        // Then — Rust reads an arrow.uuid vector; row 1 null, rows 0/2 round-trip.
        // Arrow Java adds arrow.uuid to its registry only when UuidType is initialized; without
        // this the import yields a plain FixedSizeBinaryVector unless an earlier test in the same
        // JVM happened to touch UuidType, so the test passed or failed by test order.
        ExtensionTypeRegistry.register(UuidType.INSTANCE);
        String uri = file.toAbsolutePath().toUri().toString();
        DataSource ds = DataSource.open(SESSION, uri);
        Scan scan = ds.scan(JniScans.ordered(ScanOptions.of()));
        var uuids = new ArrayList<UUID>();
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    UuidVector vec = (UuidVector) root.getVector("u");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        uuids.add(vec.getObject(i));
                    }
                }
            }
        }
        assertThat(uuids).containsExactly(u0, null, u2);
    }

    // ── PCO (vortex.pco) Java→Rust tests ─────────────────────────────────────

    @Test
    void javaWriter_rustReader_pco_i64_noOp(@TempDir Path tmp) throws IOException {
        // Given — non-sequential I64: NoOp delta wins (range compression only)
        Path file = tmp.resolve("java_pco_i64_noop.vtx");
        long[] data = {Long.MIN_VALUE, -1_000_000L, -1L, 0L, 1L, 1_000_000L, Long.MAX_VALUE};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_pco_i64_consecutive(@TempDir Path tmp) throws IOException {
        // Given — sequential I64: Consecutive delta wins (constant stride → 0 bits/element after moment)
        Path file = tmp.resolve("java_pco_i64_consecutive.vtx");
        long[] data = LongStream.range(1_700_000_000_000L, 1_700_000_001_000L).toArray();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_pco_i64_largeChunkWithClusteredJumps(@TempDir Path tmp) throws IOException {
        // Given — 100k positions that mostly step a little and jump far every 40th row: big enough
        // for the radix sort (the other Pco tests are below its 512-value threshold), and with
        // a bimodal delta so both the plain and the delta histograms are built from sorted keys
        Path file = tmp.resolve("java_pco_i64_clustered.vtx");
        long[] data = new long[100_000];
        long position = 1_000_000L;
        long state = 12345L;
        for (int i = 0; i < data.length; i++) {
            state = state * 6364136223846793005L + 1442695040888963407L;
            position += i % 40 == 0 ? 50_000_000L + (state >>> 40) % 1_000 : (state >>> 40) % 500;
            data[i] = position;
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 5})
    void javaWriter_jniReader_pco_i64_higherDeltaOrder_fullAndRowRange(int degree, @TempDir Path tmp) throws IOException {
        // Given — a sequence integrated `degree` times from small random steps, so Rust's delta
        // search settles on that consecutive order, not 1. 20k rows span three pages, each storing
        // its own `degree` delta moments; a row range starting mid-page makes vortex-jni decode
        // pages whose moments Java wrote, which a wrong moment layout would corrupt.
        Path file = tmp.resolve("java_pco_i64_order" + degree + ".vtx");
        long[] data = new long[20_000];
        long[] levels = new long[degree];
        Random random = new Random(degree);
        for (int i = 0; i < data.length; i++) {
            levels[degree - 1] += random.nextInt(5) - 2;
            for (int d = degree - 2; d >= 0; d--) {
                levels[d] += levels[d + 1];
            }
            data[i] = levels[0];
        }
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        assertThat(readLongColumn(file, "ts")).containsExactly(data);
        assertThat(readRowRange(file, "ts", 5_001, 17_333))
                .containsExactlyElementsOf(slice(Arrays.stream(data).boxed(), 5_001, 17_333));
    }

    @Test
    void javaWriter_rustReader_pco_i32(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_pco_i32.vtx");
        int[] data = {Integer.MIN_VALUE, -1_000, -1, 0, 1, 1_000, Integer.MAX_VALUE};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I32_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        int[] decoded = readIntColumn(file, "v");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_pco_f64(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_pco_f64.vtx");
        double[] data = {-1.5, -1.0, -0.5, 0.0, 0.5, 1.0, 1.5, Math.PI, Math.E};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F64_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        double[] decoded = readDoubleColumn(file, "v");
        assertBitwiseEqualsF64(decoded, data);
    }

    @Test
    void javaWriter_rustReader_pco_f32(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("java_pco_f32.vtx");
        float[] data = {-1.5f, -1.0f, -0.5f, 0.0f, 0.5f, 1.0f, 1.5f, (float) Math.PI};
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, F32_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        float[] decoded = readFloatColumn(file, "v");
        assertBitwiseEqualsF32(decoded, data);
    }

    @Tag("slow") // ~2 s
    @Test
    void javaWriter_rustReader_pco_i64_twoChunks(@TempDir Path tmp) throws IOException {
        // Given — 150K sequential I64 values: crosses the 64K chunk boundary twice
        Path file = tmp.resolve("java_pco_i64_twochunks.vtx");
        long[] data = LongStream.range(0, 150_000).toArray();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Tag("slow") // ~2.5 s
    @Test
    void javaWriter_rustReader_pco_i64_multiChunk(@TempDir Path tmp) throws IOException {
        // Given — 200K sequential I64 values: crosses the 64K chunk boundary three times
        Path file = tmp.resolve("java_pco_i64_multichunk.vtx");
        long[] data = LongStream.range(0, 200_000).toArray();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    @Test
    void javaWriter_rustReader_pco_i64_intMult(@TempDir Path tmp) throws IOException {
        // Given — values × 1000: triple-GCD detection picks base=1000 → mode=1
        Path file = tmp.resolve("java_pco_i64_intmult.vtx");
        long[] data = LongStream.range(0, 2000).map(i -> i * 1000L).toArray();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                     List.of(new PcoEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        long[] decoded = readLongColumn(file, "ts");
        assertThat(decoded).containsExactly(data);
    }

    static Stream<long[]> pcoSequentialI64ArrayProvider() {
        // Sequential arrays exercise the Consecutive delta path (stride-1 and stride-N)
        return Stream.of(
                LongStream.range(0, 500).toArray(),
                LongStream.range(-250, 250).toArray(),
                LongStream.range(0, 500).map(i -> i * 4).toArray(),
                LongStream.range(1_700_000_000_000L, 1_700_000_000_500L).toArray()
        );
    }

    /// PCO I64 consecutive delta: Java-encoded sequential arrays round-trip via Rust decoder.
    @ParameterizedTest
    @MethodSource("pcoSequentialI64ArrayProvider")
    void prop_pco_i64_consecutive_roundTripsViaRust(long[] data) throws IOException {
        Path tmp = Files.createTempDirectory("vortex-pbt-pco-i64");
        try {
            Path file = tmp.resolve("pbt_pco_i64.vtx");
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, TS_SCHEMA, WriteOptions.defaults(),
                         List.of(new PcoEncodingEncoder()))) {
                sut.writeChunk(Map.of(ColumnName.of("ts"), data));
            }
            long[] decoded = readLongColumn(file, "ts");
            assertThat(decoded).containsExactly(data);
        } finally {
            deleteDir(tmp);
        }
    }
}
