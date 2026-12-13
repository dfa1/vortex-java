package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.arrow.ArrowImport;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.ColumnEncoding;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Sparse integer and boolean columns read by vortex-java and vortex-jni alike through
/// [ArrowOracle] (#901). vortex-java materializes them with a fill pass and a patch scatter instead
/// of a callback per row, so the patches have to land on the same rows on every scan: the whole
/// file, row ranges that start and end inside a chunk (where a patch's absolute position and its
/// output row differ by the slice offset), and a filtered scan. Two files cover the two fills:
///
/// - vortex-jni writes null-dominated integer and boolean columns as `vortex.sparse` with a null
///   fill, whose row validity is itself a sparse bitmap;
/// - vortex-java writes non-null integer columns of one dominant value forced to `vortex.sparse`,
///   a valid fill with the other values as patches, signed and unsigned at every width.
class SparseIntegerColumnsInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final String SPARSE = EncodingId.VORTEX_SPARSE.toString();
    /// Two batches past a zone (8192), so the row ranges cut chunks.
    private static final int BATCH = 10_000;
    private static final int BATCHES = 2;
    private static final long ROWS = (long) BATCH * BATCHES;

    /// Null-dominated columns: Rust's own sparse case, a null fill.
    private static final Schema NULL_FILL = new Schema(List.of(
            Field.nullable("i8", new ArrowType.Int(8, true)),
            Field.nullable("i16", new ArrowType.Int(16, true)),
            Field.nullable("i32", new ArrowType.Int(32, true)),
            Field.nullable("i64", new ArrowType.Int(64, true)),
            Field.nullable("b", ArrowType.Bool.INSTANCE)));

    /// Non-null columns of one dominant value: a valid fill, forced to sparse on the Java side.
    private static final Schema VALUE_FILL = new Schema(List.of(
            Field.notNullable("i8", new ArrowType.Int(8, true)),
            Field.notNullable("u8", new ArrowType.Int(8, false)),
            Field.notNullable("i16", new ArrowType.Int(16, true)),
            Field.notNullable("u16", new ArrowType.Int(16, false)),
            Field.notNullable("i32", new ArrowType.Int(32, true)),
            Field.notNullable("u32", new ArrowType.Int(32, false)),
            Field.notNullable("i64", new ArrowType.Int(64, true)),
            Field.notNullable("u64", new ArrowType.Int(64, false))));

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static Path jniFile;
    private static Path javaFile;

    @BeforeAll
    static void writeFiles() throws IOException {
        jniFile = dir.resolve("sparse-null-fill.vortex");
        javaFile = dir.resolve("sparse-value-fill.vortex");
        List<VectorSchemaRoot> nullFill = batches(NULL_FILL, SparseIntegerColumnsInteropIntegrationTest::nullFillBatch);
        List<VectorSchemaRoot> valueFill = batches(VALUE_FILL, SparseIntegerColumnsInteropIntegrationTest::valueFillBatch);
        try {
            WriteParityOracle.writeWithJni(jniFile, nullFill);
            writeForcedSparse(javaFile, valueFill);
        } finally {
            nullFill.forEach(VectorSchemaRoot::close);
            valueFill.forEach(VectorSchemaRoot::close);
        }
    }

    static Stream<Arguments> scans() {
        List<Arguments> cases = new ArrayList<>();
        for (String file : List.of("null fill, written by vortex-jni", "value fill, written by vortex-java")) {
            cases.add(Arguments.of(file, "full", ScanOptions.all(), ROWS));
            cases.add(Arguments.of(file, "row range inside one chunk",
                    ScanOptions.all().withRowRange(ScanRowRange.of(1_234, 5_678)), 4_444L));
            cases.add(Arguments.of(file, "row range across chunks",
                    ScanOptions.all().withRowRange(ScanRowRange.of(BATCH - 777, BATCH + 3_333)), 4_110L));
            cases.add(Arguments.of(file, "tail", ScanOptions.all().withRowRange(ScanRowRange.of(ROWS - 5, ROWS)), 5L));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("scans")
    void bothReadersAgree(String file, String scan, ScanOptions options, long expectedRows) throws IOException {
        // Given: the files written in @BeforeAll
        Path path = file.startsWith("null") ? jniFile : javaFile;

        // When
        long rows = ArrowOracle.assertSameRead(path, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void bothReadersAgreeOnAFilteredScan() throws IOException {
        // Given: the value-fill file, filtered on a patch value so most chunks keep a few rows
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.gt(ColumnName.of("i32"), 0));

        // When
        long rows = ArrowOracle.assertSameRead(javaFile, options);

        // Then: some rows, not all: the filter really selected
        assertThat(rows).isPositive().isLessThan(ROWS);
    }

    @Test
    void everyColumnIsSparse() throws IOException {
        // Given: the files written in @BeforeAll
        // When
        Map<String, Set<String>> nullFill = encodingsByColumn(jniFile);
        Map<String, Set<String>> valueFill = encodingsByColumn(javaFile);

        // Then: each column hits the decoder this test is about, else it would pass vacuously
        assertThat(nullFill).hasSize(NULL_FILL.getFields().size())
                .allSatisfy((column, encodings) -> assertThat(encodings).as(column).contains(SPARSE));
        assertThat(valueFill).hasSize(VALUE_FILL.getFields().size())
                .allSatisfy((column, encodings) -> assertThat(encodings).as(column).contains(SPARSE));
    }

    private static Map<String, Set<String>> encodingsByColumn(Path file) throws IOException {
        Map<String, Set<String>> byColumn = new HashMap<>();
        try (VortexReader reader = VortexReader.open(file)) {
            for (InspectorTree.Node column : InspectorTree.build(reader).root().children()) {
                column.fieldName().ifPresent(name -> byColumn.put(name, column.usedEncodings()));
            }
        }
        return byColumn;
    }

    private static void writeForcedSparse(Path path, List<VectorSchemaRoot> batches) throws IOException {
        WriteOptions options = WriteOptions.defaults();
        for (Field field : VALUE_FILL.getFields()) {
            options = options.withColumnEncoding(ColumnName.of(field.getName()),
                    ColumnEncoding.candidates(EncodingId.VORTEX_SPARSE));
        }
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, ArrowImport.dtype(VALUE_FILL), options)) {
            for (VectorSchemaRoot batch : batches) {
                ArrowImport.write(writer, batch);
            }
        }
    }

    @FunctionalInterface
    private interface BatchFiller {
        void fill(VectorSchemaRoot root, Random rng);
    }

    private static List<VectorSchemaRoot> batches(Schema schema, BatchFiller filler) {
        var rng = new Random(901L);
        List<VectorSchemaRoot> batches = new ArrayList<>();
        for (int batch = 0; batch < BATCHES; batch++) {
            VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR);
            root.allocateNew();
            filler.fill(root, rng);
            root.setRowCount(BATCH);
            batches.add(root);
        }
        return batches;
    }

    /// Null but for one random row in 100; the boolean column's set rows mostly `false`.
    private static void nullFillBatch(VectorSchemaRoot root, Random rng) {
        var i8 = (TinyIntVector) root.getVector("i8");
        var i16 = (SmallIntVector) root.getVector("i16");
        var i32 = (IntVector) root.getVector("i32");
        var i64 = (BigIntVector) root.getVector("i64");
        var b = (BitVector) root.getVector("b");
        for (int i = 0; i < BATCH; i++) {
            if (rng.nextInt(100) == 0) {
                i8.setSafe(i, (byte) rng.nextInt());
                i16.setSafe(i, (short) rng.nextInt());
                i32.setSafe(i, rng.nextInt());
                i64.setSafe(i, rng.nextLong());
                b.setSafe(i, rng.nextInt(4) == 0 ? 1 : 0);
            } else {
                i8.setNull(i);
                i16.setNull(i);
                i32.setNull(i);
                i64.setNull(i);
                b.setNull(i);
            }
        }
    }

    /// One dominant value, negative where the type is signed, and one random row in 20 another
    /// value of the full range.
    private static void valueFillBatch(VectorSchemaRoot root, Random rng) {
        var i8 = (TinyIntVector) root.getVector("i8");
        var u8 = (UInt1Vector) root.getVector("u8");
        var i16 = (SmallIntVector) root.getVector("i16");
        var u16 = (UInt2Vector) root.getVector("u16");
        var i32 = (IntVector) root.getVector("i32");
        var u32 = (UInt4Vector) root.getVector("u32");
        var i64 = (BigIntVector) root.getVector("i64");
        var u64 = (UInt8Vector) root.getVector("u64");
        for (int i = 0; i < BATCH; i++) {
            boolean patch = rng.nextInt(20) == 0;
            long v = rng.nextLong();
            i8.setSafe(i, patch ? (byte) v : -3);
            u8.setSafe(i, patch ? (byte) v : (byte) 0xF0);
            i16.setSafe(i, patch ? (short) v : -300);
            u16.setSafe(i, patch ? (char) v : (char) 0xFF00);
            i32.setSafe(i, patch ? (int) v : -70_000);
            u32.setSafe(i, patch ? (int) v : 0xF000_0000);
            i64.setSafe(i, patch ? v : -5_000_000_000L);
            u64.setSafe(i, patch ? v : 0xF000_0000_0000_0000L);
        }
    }
}
