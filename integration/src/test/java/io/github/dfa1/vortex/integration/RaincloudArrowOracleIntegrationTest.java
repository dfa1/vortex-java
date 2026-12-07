package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Real-world read parity over the Raincloud corpus
/// ([issue #205](https://github.com/dfa1/vortex-java/issues/205)): every hydrated `.vortex` file,
/// read by vortex-java through its Arrow export and by vortex-jni through its own, the two Arrow
/// streams compared by [ArrowOracle] (#824).
///
/// Where `RaincloudConformanceIntegrationTest` takes the dataset's `.parquet` sibling as the oracle,
/// this one takes vortex-jni: it needs no parquet file, so a slug whose sibling is missing, or whose
/// parquet hardwood cannot read, is still triaged. Both are cross-implementation checks over the same
/// files written by the Vortex Python bindings, and neither replaces the other.
///
/// Every file under `<corpus>/outputs` is a dynamic test, named by its file. A file whose columns the
/// Arrow export does not all map skips visibly, naming them — an export gap, not a read difference —
/// and so does one above `-Dvortex.raincloud.max-mb` (512 by default): the oracle streams, so the cap
/// is about wall time, and a gigabyte of embeddings takes minutes.
///
/// Tagged `raincloud` and excluded from the default `./mvnw verify`, as the conformance test is. Run
/// it with the corpus hydrated (`scripts/hydrate-raincloud-corpus.sh`) and the tag cleared:
/// `-Dvortex.it.excludedGroups= -Dit.test=RaincloudArrowOracleIntegrationTest`.
@Tag("raincloud")
class RaincloudArrowOracleIntegrationTest {

    @Test
    @SuppressWarnings("java:S2699") // assumeTrue IS this test's check: a visible skip marker,
                                     // not a pass/fail assertion — there is nothing else to assert
    void corpusIsHydrated() throws IOException {
        // Given / When / Then — a visible skip when the corpus is absent; the factory below yields
        // zero tests in that case, which would otherwise pass silently
        assumeTrue(!corpusFiles().isEmpty(),
                "raincloud corpus not hydrated — run scripts/hydrate-raincloud-corpus.sh");
    }

    @TestFactory
    @Execution(ExecutionMode.CONCURRENT)
    Stream<DynamicTest> readParityPerFile() throws IOException {
        return corpusFiles().stream()
                .map(file -> DynamicTest.dynamicTest(fileName(file), () -> assertReadParity(file)));
    }

    private static void assertReadParity(Path file) throws IOException {
        // Given: a file over the cap is not compared. The oracle streams, so the cap is about wall
        // time and not memory, and a gigabyte of embeddings takes minutes; it skips visibly rather
        // than dropping out of the report.
        assumeTrue(size(file) <= maxBytes(),
                () -> fileName(file) + " is over the " + maxBytes() / (1024 * 1024) + " MB cap");
        // And: every column, which the Arrow export must map. A column it does not is an export gap,
        // not a read difference, and skips visibly rather than comparing a subset silently.
        List<String> missed = uncoveredColumns(file);
        assumeTrue(missed.isEmpty(),
                () -> "the Arrow export does not cover " + missed + " of " + fileName(file));

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all());

        // Then: every row the file holds, which two readers that both come up empty fail; a file of
        // no rows (appian-order-item-novelty-update) is one, so the count is the footer's, not > 0
        assertThat(rows).as("the rows of %s", fileName(file)).isEqualTo(fileRows(file));
    }

    private static long fileRows(Path file) throws IOException {
        try (VortexReader reader = VortexReader.open(file)) {
            return reader.layout().rowCount();
        }
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            throw new UncheckedIOException(file + " cannot be sized", e);
        }
    }

    /// The columns of `file` whose dtype the Arrow export has no mapping for.
    private static List<String> uncoveredColumns(Path file) throws IOException {
        try (VortexReader reader = VortexReader.open(file)) {
            DType.Struct dtype = (DType.Struct) reader.dtype();
            List<String> missed = new ArrayList<>();
            for (int i = 0; i < dtype.fieldNames().size(); i++) {
                try {
                    ArrowExport.field(dtype.fieldNames().get(i).value(), dtype.fieldTypes().get(i));
                } catch (IllegalArgumentException e) {
                    missed.add(dtype.fieldNames().get(i).value() + " " + dtype.fieldTypes().get(i));
                }
            }
            return missed;
        }
    }

    /// Every `.vortex` file under the corpus root's `outputs`, hydrated or not by the manifest: the
    /// manifest lists the last hydration run only, and a verified slug's files are deleted to free
    /// the disk (#205), so the directory is what says what is there to check.
    private static List<Path> corpusFiles() throws IOException {
        Path outputs = corpusRoot();
        if (outputs == null) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(outputs)) {
            return walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".vortex"))
                    .sorted()
                    .toList();
        }
    }

    /// The corpus root's `outputs`: `RAINCLOUD_HOME` as `scripts/hydrate-raincloud-corpus.sh` takes
    /// it, else `~/.cache/raincloud`, or `null` when neither holds one.
    private static Path corpusRoot() {
        String home = System.getenv("RAINCLOUD_HOME");
        Path root;
        if (home == null) {
            root = Path.of(System.getProperty("user.home"), ".cache", "raincloud");
        } else {
            root = Path.of(home);
        }
        Path outputs = root.resolve("outputs");
        if (!Files.isDirectory(outputs)) {
            return null;
        }
        return outputs;
    }

    private static long maxBytes() {
        return Long.parseLong(System.getProperty("vortex.raincloud.max-mb", "512")) * 1024 * 1024;
    }

    private static String fileName(Path file) {
        return file.getFileName().toString();
    }
}
