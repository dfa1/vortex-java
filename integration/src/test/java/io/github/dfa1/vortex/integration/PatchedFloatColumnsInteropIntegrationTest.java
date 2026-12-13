package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.FloatingPointPrecision;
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Float columns vortex-jni writes as `vortex.alprd` with patches and as `vortex.sparse`, read by
/// vortex-java and vortex-jni alike through [ArrowOracle] (#905). vortex-java decodes both with a
/// fill pass and a patch scatter instead of a patch search per row, so the patches have to land on
/// the same rows on every scan: the whole file, and row ranges that start and end inside a chunk,
/// where a patch's absolute position and its output row differ by the slice offset.
class PatchedFloatColumnsInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    /// Two batches past a zone (8192), so the row ranges cut chunks.
    private static final int BATCH = 10_000;
    private static final int BATCHES = 2;
    private static final Schema SCHEMA = new Schema(List.of(
            Field.notNullable("alprd_f64", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
            Field.notNullable("alprd_f32", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)),
            Field.nullable("sparse_f64", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
            Field.nullable("sparse_f32", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE))));

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static Path file;

    @BeforeAll
    static void writeWithJni() throws IOException {
        file = dir.resolve("patched-floats.vortex");
        var rng = new Random(905L);
        List<VectorSchemaRoot> batches = new ArrayList<>();
        try {
            for (int batch = 0; batch < BATCHES; batch++) {
                batches.add(batch(rng));
            }
            WriteParityOracle.writeWithJni(file, batches);
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    static Stream<Arguments> scans() {
        long rows = (long) BATCH * BATCHES;
        return Stream.of(
                Arguments.of("full", ScanOptions.all(), rows),
                Arguments.of("row range inside one chunk", ScanOptions.all()
                        .withRowRange(ScanRowRange.of(1_234, 5_678)), 4_444L),
                Arguments.of("row range across chunks", ScanOptions.all()
                        .withRowRange(ScanRowRange.of(BATCH - 777, BATCH + 3_333)), 4_110L),
                Arguments.of("tail", ScanOptions.all().withRowRange(ScanRowRange.of(rows - 5, rows)), 5L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void bothReadersAgree(String name, ScanOptions options, long expectedRows) throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void rustChoseAlpRdAndSparse() throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        InspectorTree tree;
        try (VortexReader reader = VortexReader.open(file)) {
            tree = InspectorTree.build(reader);
        }

        // Then: the shapes hit the encodings this test is about, else it would pass vacuously
        assertThat(tree.usedEncodings()).contains("vortex.alprd", "vortex.sparse");
    }

    /// High-precision doubles that ALP cannot scale go to ALP-RD; one row in 200 gets a far
    /// exponent whose left bits miss the dictionary and become a patch. The sparse columns are
    /// null but for one random row in 100: Rust encodes a null-dominated float column as
    /// `vortex.sparse` (a float column of one repeated value it encodes as ALP instead).
    private static VectorSchemaRoot batch(Random rng) {
        VectorSchemaRoot root = VectorSchemaRoot.create(SCHEMA, ALLOCATOR);
        root.allocateNew();
        var alprd64 = (Float8Vector) root.getVector("alprd_f64");
        var alprd32 = (Float4Vector) root.getVector("alprd_f32");
        var sparse64 = (Float8Vector) root.getVector("sparse_f64");
        var sparse32 = (Float4Vector) root.getVector("sparse_f32");
        for (int i = 0; i < BATCH; i++) {
            boolean outlier = rng.nextInt(200) == 0;
            double scale = outlier ? Math.scalb(1.0, 200 + rng.nextInt(400)) : 1.0;
            alprd64.setSafe(i, (1.0 + rng.nextDouble()) * scale);
            float fscale = outlier ? Math.scalb(1.0f, 60 + rng.nextInt(40)) : 1.0f;
            alprd32.setSafe(i, (1.0f + rng.nextFloat()) * fscale);
            if (rng.nextInt(100) == 0) {
                sparse64.setSafe(i, rng.nextDouble() * 1_000);
                sparse32.setSafe(i, rng.nextFloat() * 1_000);
            } else {
                sparse64.setNull(i);
                sparse32.setNull(i);
            }
        }
        root.setRowCount(BATCH);
        return root;
    }
}
