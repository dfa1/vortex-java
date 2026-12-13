package io.github.dfa1.vortex.integration;

import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Dictionaries whose values pool holds a null, read by vortex-java and vortex-jni alike through
/// [ArrowOracle] (#901). Rust before 0.96 kept a null row of a dictionary as a null pool entry, so a
/// row is null wherever a code selects it, on top of the codes' own nulls; vortex-java combines the
/// two a byte at a time (`DictValidity`), for the `vortex.dict` layout and the `vortex.dict`
/// encoding alike. Neither vortex-jni 0.97 nor vortex-java writes such a pool any more, so
/// `fixtures/dict_nullable_pool_0_86.vortex` is written by vortex-data 0.86.1
/// (`scripts/fixtures/dict-nullable-pool-0-86`): nullable `i32`/`i64`/`s50` columns as dict layouts,
/// and `s3000` as a dict encoding. The nulls have to land on the same rows on every scan: the whole
/// file, row ranges inside and across its two chunks, and a filter.
class DictNullablePoolInteropIntegrationTest {

    private static final long ROWS = 20_000;

    static {
        NativeLoader.loadJni();
    }

    private static Path file;

    @BeforeAll
    static void fixture() throws URISyntaxException {
        file = Path.of(Objects.requireNonNull(DictNullablePoolInteropIntegrationTest.class
                .getResource("/fixtures/dict_nullable_pool_0_86.vortex")).toURI());
    }

    static Stream<Arguments> scans() {
        return Stream.of(
                Arguments.of("full", ScanOptions.all(), ROWS),
                Arguments.of("row range inside one chunk",
                        ScanOptions.all().withRowRange(ScanRowRange.of(1_234, 5_678)), 4_444L),
                Arguments.of("row range across chunks",
                        ScanOptions.all().withRowRange(ScanRowRange.of(9_000, 13_000)), 4_000L),
                Arguments.of("tail", ScanOptions.all().withRowRange(ScanRowRange.of(ROWS - 5, ROWS)), 5L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void bothReadersAgree(String name, ScanOptions options, long expectedRows) throws IOException {
        // Given: the fixture vortex-data 0.86.1 wrote
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void bothReadersAgreeOnAFilteredScan() throws IOException {
        // Given: a filter on one column, so the others' nulls are read on the rows it keeps
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.lt(ColumnName.of("i32"), 1_000));

        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then: some rows, not all: the filter really selected
        assertThat(rows).isPositive().isLessThan(ROWS);
    }

    @Test
    void fixtureHoldsBothDictionaryForms() throws IOException {
        // Given: the fixture vortex-data 0.86.1 wrote
        // When
        Map<String, InspectorTree.Node> columns = new HashMap<>();
        try (VortexReader reader = VortexReader.open(file)) {
            for (InspectorTree.Node column : InspectorTree.build(reader).root().children()) {
                column.fieldName().ifPresent(name -> columns.put(name, column));
            }
        }

        // Then: a dict layout and a dict encoding, else the test would pass vacuously
        assertThat(layoutIds(columns.get("i32"))).as("i32 layouts").contains("vortex.dict");
        assertThat(layoutIds(columns.get("s3000"))).as("s3000 layouts").doesNotContain("vortex.dict");
        assertThat(columns.get("s3000").usedEncodings()).as("s3000 encodings").contains("vortex.dict");
    }

    private static Set<String> layoutIds(InspectorTree.Node node) {
        Set<String> ids = new HashSet<>();
        ids.add(node.layout().layoutId().toString());
        for (InspectorTree.Node child : node.children()) {
            ids.addAll(layoutIds(child));
        }
        return ids;
    }
}
