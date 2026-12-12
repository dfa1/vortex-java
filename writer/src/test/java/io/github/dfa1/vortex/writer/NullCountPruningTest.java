package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies IS NULL / IS NOT NULL chunk pruning via per-chunk null_count in the ArrayNode stats.
class NullCountPruningTest {

    @TempDir
    Path tmp;

    private static final DType.Struct SCHEMA = new DType.Struct(
            List.of(ColumnName.of("v")), List.of(new DType.Primitive(PType.I64, true)), false);
    // Three batches of distinct sizes and null patterns, one legacy zone each: 3 rows / 0 nulls,
    // 2 rows / 1 null, 4 rows / all null.
    private Path write() {
        return LegacyStatsFixtures.path("nullable-i64-null-patterns.vortex");
    }

    private List<Long> scanRowCounts(Path file, ScanFilter filter) throws IOException {
        var opts = filter == null ? ScanOptions.all() : ScanOptions.all().withFilter(filter);
        // the scan returns only the matching rows, so the pruning decision is read from its plan
        var counts = new ArrayList<Long>();
        try (VortexReader reader = VortexReader.open(file);
             var iter = reader.scan(opts)) {
            long[] chunkRows = iter.chunkRowCounts();
            for (int i = 0; i < chunkRows.length; i++) {
                if (!iter.isChunkPruned(i)) {
                    counts.add(chunkRows[i]);
                }
            }
        }
        return counts;
    }

    @Test
    void isNull_prunesZeroNullChunks() throws IOException {
        // Given the 3-row chunk has zero nulls → pruned; the 1-null and all-null chunks survive
        Path file = write();

        // When / Then surviving chunk sizes are 2 (1-null) and 4 (all-null)
        assertThat(scanRowCounts(file, ScanFilter.isNull(ColumnName.of("v")))).containsExactly(2L, 4L);
    }

    @Test
    void isNotNull_prunesAllNullChunks() throws IOException {
        // Given the 4-row chunk is all null → pruned; the 0-null and 1-null chunks survive
        Path file = write();

        // When / Then surviving chunk sizes are 3 (0-null) and 2 (1-null)
        assertThat(scanRowCounts(file, ScanFilter.isNotNull(ColumnName.of("v")))).containsExactly(3L, 2L);
    }

    @Test
    void noFilter_keepsAllChunks() throws IOException {
        // Given / When / Then all three chunks survive
        assertThat(scanRowCounts(write(), null)).containsExactly(3L, 2L, 4L);
    }

    @Test
    void columnStats_sumsNullCountAcrossChunks() throws IOException {
        // Given chunks carry 0, 1 and 4 nulls; every chunk records a null count so the
        // column total is known (0 + 1 + 4 = 5) rather than dropped to unknown
        Path file = write();

        // When
        Long result;
        try (VortexReader reader = VortexReader.open(file)) {
            result = reader.columnStats().get(ColumnName.of("v")).nullCount();
        }

        // Then
        assertThat(result).isEqualTo(5L);
    }
}
