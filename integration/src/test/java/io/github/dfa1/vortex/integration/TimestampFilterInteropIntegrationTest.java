package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimestampDtype;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.writer.ColumnEncoding;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.DateTimePartsData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// A filter on a timestamp column selects the rows vortex-jni selects, whether the column is stored
/// as `vortex.datetimeparts` or as plain `i64` storage. The comparison reads the values once per
/// chunk instead of per row; this checks the rows it keeps, chunks whose min/max span the filter
/// without matching (out-of-order outliers, as real trip data has) included.
class TimestampFilterInteropIntegrationTest {

    /// Rows per batch: more than a zone (8192), so filters cross chunk and zone boundaries.
    private static final int ROWS = 10_000;
    private static final int BATCHES = 3;
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName TS = ColumnName.of("ts");
    private static final Instant START = Instant.parse("2024-01-01T00:00:00Z");
    private static final long MICROS_PER_SECOND = 1_000_000L;
    /// Moves the data 60 years back, 2024 to 1964 and the outliers to 1949: every timestamp before
    /// the epoch, where Rust's `split_with_divisor` truncates toward zero and gives negative seconds
    /// and subseconds. Java's split used to floor instead, and vortex-jni, which compares the parts
    /// as Rust splits them, filtered such a file wrongly (#634).
    private static final long PRE_EPOCH_SHIFT = micros(START) - micros(Instant.parse("1964-01-01T00:00:00Z"));

    @TempDir
    static Path tmp;
    private static Path partsFile;
    private static Path flatFile;
    private static Path preEpochFile;
    /// The timestamp written at row 12,345, so `eq` has exactly one match to find.
    private static long exactTimestamp;

    @BeforeAll
    static void writeFiles() throws IOException {
        // ts roughly ascending in whole seconds (one row every ~90 s, jittered), as trip records
        // are, and every 2,500th row an outlier from 2009, so most chunks' min/max span any window.
        long[][] ids = new long[BATCHES][ROWS];
        long[][] ts = new long[BATCHES][ROWS];
        var rng = new Random(2024);
        for (int b = 0; b < BATCHES; b++) {
            for (int i = 0; i < ROWS; i++) {
                long id = (long) b * ROWS + i;
                ids[b][i] = id;
                if (id % 2_500 == 7) {
                    ts[b][i] = micros(Instant.parse("2009-01-01T00:00:00Z").plusSeconds(id));
                } else {
                    ts[b][i] = micros(START.plusSeconds(id * 90 + rng.nextInt(600)));
                }
            }
        }
        exactTimestamp = ts[1][2_345];
        // As the Parquet importer writes a timestamp column without nulls: a nullable column
        // handed over as DateTimePartsData, which the writer stores as datetimeparts.
        partsFile = write("timestamp-parts.vtx", WriteOptions.defaults(), ids,
                b -> new DateTimePartsData(ts[b], true));
        // The same values as i64 storage under the extension: the default cascade would pick
        // datetimeparts for them too, as Rust's does, so the column is limited to FoR + bit-packing.
        flatFile = write("timestamp-flat.vtx", WriteOptions.defaults().withColumnEncoding(TS,
                ColumnEncoding.candidates(EncodingId.FASTLANES_FOR, EncodingId.FASTLANES_BITPACKED)), ids, b -> ts[b]);
        preEpochFile = write("timestamp-pre-epoch.vtx", WriteOptions.defaults(), ids, b -> {
            long[] shifted = new long[ROWS];
            for (int i = 0; i < ROWS; i++) {
                shifted[i] = ts[b][i] - PRE_EPOCH_SHIFT;
            }
            return shifted;
        });
    }

    private static Path write(String name, WriteOptions options, long[][] ids, IntFunction<Object> ts)
            throws IOException {
        Path path = tmp.resolve(name);
        DType.Struct schema = DType.structBuilder()
                .field(ID, DTypes.I64)
                .field(TS, TimestampDtype.of(TimeUnit.Microseconds, null, true))
                .build();
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, options)) {
            for (int b = 0; b < BATCHES; b++) {
                int batch = b;
                writer.writeChunk(chunk -> chunk.put(ID, ids[batch]).put(TS, ts.apply(batch)));
            }
        }
        return path;
    }

    /// The two storages of the timestamp column, each case run against both.
    static Stream<Arguments> filesAndCases() {
        return Stream.concat(
                Stream.of(Named.of("datetimeparts", partsFile), Named.of("flat i64", flatFile))
                        .flatMap(f -> cases(0).map(c -> Arguments.of(f, c))),
                cases(PRE_EPOCH_SHIFT).map(c -> Arguments.of(Named.of("pre-epoch datetimeparts", preEpochFile), c)));
    }

    record Case(String name, ScanFilter filter) {
        @Override
        public String toString() {
            return name;
        }
    }

    /// The filter cases over a file whose timestamps were moved `shift` microseconds back.
    static Stream<Case> cases(long shift) {
        long from = micros(START.plusSeconds(1_000_000)) - shift;
        long to = micros(START.plusSeconds(1_003_600)) - shift;
        long exact = exactTimestamp - shift;
        long start = micros(START) - shift;
        long lastDay = micros(START.plusSeconds(2_690_000)) - shift;
        long future = micros(Instant.parse("2030-01-01T00:00:00Z")) - shift;
        return Stream.of(
                new Case("one-hour window", ScanFilter.and(ScanFilter.gte(TS, from), ScanFilter.lt(TS, to))),
                new Case("eq an existing timestamp", ScanFilter.eq(TS, exact)),
                new Case("neq an existing timestamp", ScanFilter.neq(TS, exact)),
                new Case("before the start (the outliers)", ScanFilter.lt(TS, start)),
                new Case("gt the last day", ScanFilter.gt(TS, lastDay)),
                new Case("no row matches", ScanFilter.gt(TS, future)));
    }

    @Test
    void timestampColumnsAreStoredAsPartsAndAsFlatLongs() throws IOException {
        // Given the files written above
        // When
        String partsData = tsDataEncoding(partsFile);
        String flatData = tsDataEncoding(flatFile);
        String preEpochData = tsDataEncoding(preEpochFile);

        // Then the filters run over both storages the fast path reads. Only the data column is
        // checked: the zone-stats table keeps its bounds as plain storage in both files.
        assertThat(partsData).isEqualTo(EncodingId.VORTEX_DATETIMEPARTS.id());
        assertThat(flatData).isEqualTo(EncodingId.VORTEX_EXT.id());
        assertThat(preEpochData).isEqualTo(EncodingId.VORTEX_DATETIMEPARTS.id());
    }

    /// The root encoding of the ts column's data: the array under the first flat of its zoned layout.
    private static String tsDataEncoding(Path file) throws IOException {
        List<String> tree = EncodingTrees.of(file);
        int tsZoned = tree.lastIndexOf("  vortex.zoned");
        assertThat(tsZoned).as("the ts column's zoned layout in %s", tree).isPositive();
        return tree.get(tree.subList(tsZoned, tree.size()).indexOf("    vortex.flat") + tsZoned + 1).strip();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("filesAndCases")
    void javaFilteredScanReturnsTheRowsVortexJniReturns(Path file, Case c) throws IOException {
        // Given
        ScanOptions options = ScanOptions.columns(ID, TS).withFilter(c.filter());

        // When / Then: the same rows through both readers, the filter's literal a vortex-jni
        // timestamp in the column's unit (#831)
        ArrowOracle.assertSameRead(file, options);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("filesAndCases")
    void filteredRowRange_matchesVortexJni(Path file, Case c) throws IOException {
        // Given a row range crossing the first chunk boundary and several zones (#830)
        ScanOptions options = ScanOptions.columns(ID, TS).withFilter(c.filter())
                .withRowRange(ScanRowRange.of(7_777, 23_333));

        // When / Then
        ArrowOracle.assertSameRead(file, options);
    }

    private static long micros(Instant instant) {
        return Math.multiplyExact(instant.getEpochSecond(), MICROS_PER_SECOND) + instant.getNano() / 1_000;
    }
}
