package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.Zone;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Round-trip tests for [io.github.dfa1.vortex.reader.ScanIterator#columnZoneStats] — the read-side
/// surface for ADR 0013 §6 aggregate push-down. One zone per written chunk; each carries the
/// min/max/sum/null-count the writer embedded in the chunk's `ArrayStats`, read without decoding any
/// data segment.
class ColumnZoneStatsTest {

    private static final DType.Struct SCHEMA = new DType.Struct(
            List.of(ColumnName.of("id")),
            List.of(DTypes.I64),
            false);

    private static final DType.Struct F64_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("v")),
            List.of(DTypes.F64),
            false);

    private static long[] range(long from, long to) {
        long[] arr = new long[(int) (to - from + 1)];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = from + i;
        }
        return arr;
    }

    private static ReadRegistry registry() {
        return ReadRegistry.builder().registerDefaults().build();
    }

    private static List<ArrayStats> zoneStats(Path file, String column) throws IOException {
        try (VortexReader vf = VortexReader.open(file, registry());
             var iter = vf.scan(ScanOptions.all())) {
            return iter.columnZoneStats(ColumnName.of(column));
        }
    }

    @Test
    void perZoneMinMaxSumNullCount(@TempDir Path tmp) throws IOException {
        // Given — three I64 chunks with known min/max/sum per zone
        Path file = LegacyStatsFixtures.path("i64-three-batches.vortex");

        // When
        List<ArrayStats> result = zoneStats(file, "id");

        // Then — one zone per chunk, each carrying that chunk's stats (no data decoded)
        assertThat(result).hasSize(3);
        assertThat(result.getFirst().min()).isEqualTo(1L);
        assertThat(result.getFirst().max()).isEqualTo(50L);
        assertThat(result.get(0).sum()).isEqualTo(1275L);   // 1+..+50
        assertThat(result.get(0).nullCount()).isZero();
        assertThat(result.get(1).min()).isEqualTo(51L);
        assertThat(result.get(1).max()).isEqualTo(100L);
        assertThat(result.get(1).sum()).isEqualTo(3775L);   // 51+..+100
        assertThat(result.get(2).min()).isEqualTo(101L);
        assertThat(result.get(2).max()).isEqualTo(150L);
        assertThat(result.get(2).sum()).isEqualTo(6275L);   // 101+..+150
    }

    @Test
    void summingPerZoneSumsEqualsFileTotal(@TempDir Path tmp) throws IOException {
        // Given — the whole-zone tier of an aggregate: SUM(id) folds per-zone sums, no data decode
        Path file = LegacyStatsFixtures.path("i64-three-batches.vortex");

        // When
        long total = zoneStats(file, "id").stream()
                .mapToLong(s -> (Long) s.sum())
                .sum();

        // Then — equals 1+..+150
        assertThat(total).isEqualTo(11325L);
    }

    @Test
    void floatColumnZoneSumsAreDoubles(@TempDir Path tmp) throws IOException {
        // Given — a float column so the sum stat decodes as Double, not Long
        Path file = LegacyStatsFixtures.path("f64-one-batch.vortex");

        // When
        List<ArrayStats> result = zoneStats(file, "v");

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.getFirst().sum()).isEqualTo(7.0);
    }

    @Test
    void floatColumnZoneSumSkipsNaN(@TempDir Path tmp) throws IOException {
        // Given — Rust binds the zoned Sum with skip_nans, so NaN must not poison the stored sum (#523).
        // The second chunk is all NaN: Rust sums it to 0.0, not NaN.
        Path file = LegacyStatsFixtures.path("f64-nan.vortex");

        // When
        List<ArrayStats> result = zoneStats(file, "v");

        // Then
        assertThat(result).extracting(ArrayStats::sum).containsExactly(6.0, 0.0);
    }

    @Test
    void missingColumnYieldsEmptyStatsPerZone(@TempDir Path tmp) throws IOException {
        // Given
        Path file = LegacyStatsFixtures.path("i64-three-batches.vortex");

        // When — a column that does not exist still returns one entry per zone, all empty
        List<ArrayStats> result = zoneStats(file, "does_not_exist");

        // Then — aligned with chunk count, no stats
        assertThat(result).hasSize(3).allSatisfy(s -> assertThat(s).isEqualTo(ArrayStats.empty()));
    }

    /// vortex-java before 0.15.1 declared its chunk-size cap as the zone length whatever the
    /// batches: a stride that can fit the zone count but not the rows. Its 5-byte metadata (Rust's
    /// bitset takes 2 bytes) says the zones follow the chunks, not the declared stride.
    @Test
    void columnZones_olderJavaLegacyLayout_ignoresADeclaredLengthThatIsNoStride(@TempDir Path tmp) throws IOException {
        // Given — the three 50-row batches, their declared zone length patched to 64: three
        // 64-row strides also cover the 150 rows
        byte[] bytes = Files.readAllBytes(LegacyStatsFixtures.path("i64-three-batches.vortex"));
        byte[] declared = {0x32, 0, 0, 0, 0x78};
        int at = indexOf(bytes, declared);
        bytes[at] = 0x40;
        Path file = tmp.resolve("pre-0.15.1.vortex");
        Files.write(file, bytes);

        // When
        List<Zone> result;
        try (VortexReader vf = VortexReader.open(file, registry());
             var iter = vf.scan(ScanOptions.all())) {
            result = iter.columnZones(ColumnName.of("id"));
        }

        // Then — on the batches' rows, not 0, 64, 128
        assertThat(result).extracting(Zone::firstRow).containsExactly(0L, 50L, 100L);
        assertThat(result).extracting(z -> z.stats().min()).containsExactly(1L, 51L, 101L);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
                return i;
            }
        }
        throw new IllegalStateException("pattern not found");
    }

    @Test
    void columnZones_legacyLayout_placesOneZonePerChunkOnItsRows(@TempDir Path tmp) throws IOException {
        // Given — this writer's vortex.stats layout: one zone per physical chunk, so each zone's
        // row range must be exactly its chunk's (the inspector's per-chunk min/max and the scan's
        // pruning both read these ranges).
        Path file = LegacyStatsFixtures.path("i64-three-batches.vortex");

        // When
        List<Zone> result;
        try (VortexReader vf = VortexReader.open(file, registry());
             var iter = vf.scan(ScanOptions.all())) {
            result = iter.columnZones(ColumnName.of("id"));
        }

        // Then
        assertThat(result).extracting(Zone::firstRow).containsExactly(0L, 50L, 100L);
        assertThat(result).extracting(Zone::rowCount).containsExactly(50L, 50L, 50L);
        assertThat(result).extracting(z -> z.stats().min()).containsExactly(1L, 51L, 101L);
    }

    @Test
    void columnZones_unknownColumn_isEmpty(@TempDir Path tmp) throws IOException {
        // Given — unlike columnZoneStats, columnZones has no per-chunk fallback, so a column with
        // no zone map must come back empty rather than as fabricated zones.
        Path file = LegacyStatsFixtures.path("i64-three-batches.vortex");

        // When
        List<Zone> result;
        try (VortexReader vf = VortexReader.open(file, registry());
             var iter = vf.scan(ScanOptions.all())) {
            result = iter.columnZones(ColumnName.of("missing"));
        }

        // Then
        assertThat(result).isEmpty();
    }
}
