package io.github.dfa1.vortex.integration;

import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.writer.ColumnEncoding;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// `vortex.zstd` string columns written by vortex-java and read by vortex-java and vortex-jni alike
/// through [ArrowOracle] (#924). vortex-java builds the rows as views over the decompressed
/// records, as Rust does: a value of up to 12 bytes inline in its view, a longer one referenced in
/// place, and a null row an empty view with no record. Every one of those has to read as vortex-jni
/// reads it, on full, row-range and filtered scans.
///
/// The columns mix lengths around the 12-byte inline limit, URL-like long values, and empty
/// strings; the nullable ones have one row in five null. 20,011 rows in two batches.
class ZstdStringsInteropIntegrationTest {

    private static final int FIRST_BATCH = 10_000;
    private static final int ROWS = 20_011;
    private static final ColumnName SHORT = ColumnName.of("short");
    private static final ColumnName URL = ColumnName.of("url");
    private static final ColumnName SHORT_NULLABLE = ColumnName.of("short_nullable");
    private static final ColumnName URL_NULLABLE = ColumnName.of("url_nullable");
    private static final List<ColumnName> COLUMNS = List.of(SHORT, URL, SHORT_NULLABLE, URL_NULLABLE);

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static Path file;

    @BeforeAll
    static void writeFile() throws IOException {
        file = dir.resolve("zstd-strings.vortex");
        Random rng = new Random(924L);
        Map<ColumnName, String[]> all = new LinkedHashMap<>();
        all.put(SHORT, shortValues(rng, false));
        all.put(URL, urls(rng, false));
        all.put(SHORT_NULLABLE, shortValues(rng, true));
        all.put(URL_NULLABLE, urls(rng, true));
        WriteOptions options = WriteOptions.defaults();
        List<DType> types = new ArrayList<>();
        for (ColumnName column : COLUMNS) {
            options = options.withColumnEncoding(column, ColumnEncoding.candidates(EncodingId.VORTEX_ZSTD));
            types.add(new DType.Utf8(column.toString().endsWith("nullable")));
        }
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, new DType.Struct(COLUMNS, types, false), options)) {
            writer.writeChunk(slice(all, 0, FIRST_BATCH));
            writer.writeChunk(slice(all, FIRST_BATCH, ROWS));
        }
    }

    static Stream<Arguments> scans() {
        return Stream.of(
                Arguments.of("full", ScanOptions.all(), (long) ROWS),
                Arguments.of("row range inside one chunk", ScanOptions.all().withRowRange(ScanRowRange.of(1_234, 5_678)), 4_444L),
                Arguments.of("row range across chunks",
                        ScanOptions.all().withRowRange(ScanRowRange.of(FIRST_BATCH - 777, FIRST_BATCH + 3_333)), 4_110L),
                Arguments.of("tail", ScanOptions.all().withRowRange(ScanRowRange.of(ROWS - 5, ROWS)), 5L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void bothReadersAgree(String scan, ScanOptions options, long expectedRows) throws IOException {
        // Given: the file written in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void bothReadersAgreeOnAFilteredScan() throws IOException {
        // Given: filtered on one column, so every other is read on the rows it keeps
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.gt(URL, "https://m"));

        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then: some rows, not all: the filter really selected
        assertThat(rows).isPositive().isLessThan(ROWS);
    }

    @Test
    void everyColumnIsZstd() throws IOException {
        // Given: the file written in @BeforeAll
        // When
        Map<String, Set<String>> encodings = UsedEncodings.byColumn(file);

        // Then: each column hits the decoder this test is about, else it would pass vacuously
        assertThat(encodings).hasSize(COLUMNS.size())
                .allSatisfy((name, used) -> assertThat(used).as(name).contains(EncodingId.VORTEX_ZSTD.toString()));
    }

    // 0 to 16 bytes, so values sit on both sides of the 12-byte inline limit.
    private static String[] shortValues(Random rng, boolean nullable) {
        String[] values = new String[ROWS];
        for (int i = 0; i < ROWS; i++) {
            if (nullable && rng.nextInt(5) == 0) {
                continue;
            }
            int len = rng.nextInt(17);
            StringBuilder value = new StringBuilder(len);
            for (int c = 0; c < len; c++) {
                value.append((char) ('a' + rng.nextInt(26)));
            }
            values[i] = value.toString();
        }
        return values;
    }

    private static String[] urls(Random rng, boolean nullable) {
        String[] hosts = {"example.com", "vortex.dev", "github.com", "en.wikipedia.org", "a.io"};
        String[] values = new String[ROWS];
        for (int i = 0; i < ROWS; i++) {
            if (nullable && rng.nextInt(5) == 0) {
                continue;
            }
            values[i] = "https://" + hosts[rng.nextInt(hosts.length)] + "/" + Long.toString(rng.nextLong() >>> 30, 36);
        }
        return values;
    }

    private static Map<ColumnName, Object> slice(Map<ColumnName, String[]> all, int from, int to) {
        Map<ColumnName, Object> batch = new LinkedHashMap<>();
        for (Map.Entry<ColumnName, String[]> column : all.entrySet()) {
            batch.put(column.getKey(), Arrays.copyOfRange(column.getValue(), from, to));
        }
        return batch;
    }
}
