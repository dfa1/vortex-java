package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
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

/// Columns vortex-jni writes as `vortex.alp` and `vortex.zigzag` over `fastlanes.bitpacked`, read by
/// vortex-java and vortex-jni alike through [ArrowOracle] (#926). vortex-java decodes ZigZag and ALP
/// into the buffer their bit-packed child unpacked into, as Rust does when it owns that buffer,
/// instead of allocating a second one: the values must still match on the whole file, on row ranges
/// that cut a chunk, and on a filtered scan that prunes zones.
class InPlaceDecodeInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    /// Two batches past a zone (8192), so the row ranges cut chunks.
    private static final int BATCH = 10_000;
    private static final int BATCHES = 2;
    private static final Schema SCHEMA = new Schema(List.of(
            Field.notNullable("cents", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
            Field.notNullable("signed_cents", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
            Field.nullable("nullable_tenths_f32", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)),
            Field.notNullable("patched_cents", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
            Field.notNullable("signed_i64", new ArrowType.Int(64, true))));

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static Path file;

    @BeforeAll
    static void writeWithJni() throws IOException {
        file = dir.resolve("in-place.vortex");
        var rng = new Random(926L);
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
    void bothReadersAgreeOnAFilteredScan() throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll, filtered on a bit-packed ALP column
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.lt(ColumnName.of("cents"), 100.0));

        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then: about one row in a thousand
        assertThat(rows).isPositive().isLessThan(BATCH);
    }

    @Test
    void rustChoseTheChainsThisTestIsAbout() throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        List<String> tree = EncodingTrees.of(file);

        // Then: each in-place path is hit, else the test would pass vacuously
        assertThat(hasChain(tree, "vortex.alp", "fastlanes.bitpacked")).as("alp(bitpacked) in %s", tree).isTrue();
        assertThat(hasChain(tree, "vortex.alp", "vortex.zigzag", "fastlanes.bitpacked"))
                .as("alp(zigzag(bitpacked)) in %s", tree).isTrue();
        assertThat(hasChain(tree, "vortex.zigzag", "fastlanes.bitpacked")).as("zigzag(bitpacked) in %s", tree).isTrue();
    }

    /// Prices in cents, positive (ALP over bit-packed) and around zero (ALP over ZigZag); tenths of
    /// a float with one row in ten null; cents with one row in a hundred that ALP cannot scale, a
    /// patch; and signed integers around zero (ZigZag over bit-packed).
    private static VectorSchemaRoot batch(Random rng) {
        VectorSchemaRoot root = VectorSchemaRoot.create(SCHEMA, ALLOCATOR);
        root.allocateNew();
        var cents = (Float8Vector) root.getVector("cents");
        var signedCents = (Float8Vector) root.getVector("signed_cents");
        var tenths = (Float4Vector) root.getVector("nullable_tenths_f32");
        var patched = (Float8Vector) root.getVector("patched_cents");
        var signed = (BigIntVector) root.getVector("signed_i64");
        for (int i = 0; i < BATCH; i++) {
            cents.setSafe(i, rng.nextInt(10_000_000) / 100.0);
            signedCents.setSafe(i, Math.round(rng.nextGaussian() * 50_000) / 100.0);
            if (rng.nextInt(10) == 0) {
                tenths.setNull(i);
            } else {
                tenths.setSafe(i, rng.nextInt(100_000) / 10.0f);
            }
            double outlier = rng.nextDouble() * Math.PI;
            patched.setSafe(i, rng.nextInt(100) == 0 ? outlier : rng.nextInt(1_000_000) / 100.0);
            signed.setSafe(i, Math.round(rng.nextGaussian() * 100_000));
        }
        root.setRowCount(BATCH);
        return root;
    }

    /// Whether the indented tree holds `ids` as a chain, each id the first child of the one before.
    private static boolean hasChain(List<String> tree, String... ids) {
        for (int i = 0; i + ids.length <= tree.size(); i++) {
            int depth = indent(tree.get(i));
            boolean match = true;
            for (int k = 0; k < ids.length && match; k++) {
                String line = tree.get(i + k);
                match = indent(line) == depth + k && line.strip().equals(ids[k]);
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static int indent(String line) {
        return (line.length() - line.stripLeading().length()) / 2;
    }
}
