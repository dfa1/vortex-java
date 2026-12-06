package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanLimit;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// A filtered scan returns exactly the rows that match, and a limit counts those rows, as Rust's
/// `ScanBuilder` does ("maximal number of rows to read after filtering"). Java's filter only pruned
/// zones: the scan returned every row of the chunks it kept, and a limit cut those rows, matching
/// or not, so `withFilter(qty >= 25).withLimit(10)` returned rows Rust leaves out. [ArrowOracle]
/// compares the two readers' Arrow rows; the chunks the scan cuts, which an Arrow comparison cannot
/// see, are checked separately.
class ScanFilterLimitInteropIntegrationTest {

    /// Rows per batch: more than a zone (8192), so filters cross chunk and zone boundaries.
    private static final int ROWS = 10_000;
    private static final int BATCHES = 3;
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName QTY = ColumnName.of("qty");
    private static final ColumnName NAME = ColumnName.of("name");

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void writeFile() throws IOException {
        // id ascending, qty = id % 50 with every 7th row null, name "n<id>"
        file = tmp.resolve("filter-limit.vtx");
        DType.Struct schema = DType.structBuilder()
                .field(ID, DTypes.I64).field(QTY, DTypes.I64.asNullable()).field(NAME, DTypes.UTF8).build();
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, WriteOptions.defaults())) {
            for (int b = 0; b < BATCHES; b++) {
                long[] ids = new long[ROWS];
                Long[] qty = new Long[ROWS];
                String[] names = new String[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    long id = (long) b * ROWS + i;
                    ids[i] = id;
                    qty[i] = id % 7 == 3 ? null : id % 50;
                    names[i] = "n" + id;
                }
                writer.writeChunk(chunk -> chunk.put(ID, ids).put(QTY, qty).put(NAME, names));
            }
        }
    }

    /// `empty` says the case is built around a result with no rows in it, so [#assertRows] can tell
    /// an empty scan from one that came up empty by mistake.
    record Case(String name, ScanFilter filter, Long limit, boolean empty) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Arguments> cases() {
        ScanFilter qtyAtLeast25 = ScanFilter.gte(QTY, 25L);
        ScanFilter idAndQty = ScanFilter.gte(ID, 12_000L).and(ScanFilter.lt(QTY, 5L));
        ScanFilter none = ScanFilter.gt(QTY, 1_000L);
        return Stream.of(
                new Case("qty >= 25", qtyAtLeast25, null, false),
                new Case("qty >= 25 limit 10", qtyAtLeast25, 10L, false),
                new Case("qty >= 25 limit 15000, across chunks", qtyAtLeast25, 15_000L, false),
                new Case("id >= 12000 and qty < 5 limit 100", idAndQty, 100L, false),
                new Case("no row matches", none, 10L, true),
                new Case("limit 0", qtyAtLeast25, 0L, true)
        ).map(Arguments::of);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void javaScanReturnsTheRowsVortexJniReturns(Case c) throws IOException {
        // When
        long rows = ArrowOracle.assertSameRead(file, options(c, List.of(ID, QTY, NAME)));

        // Then
        assertRows(c, rows);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void aFilterOnAColumnNotProjectedStillSelectsRows(Case c) throws IOException {
        // Given: only name is projected, so the scan decodes qty and id to test rows, then drops them
        // When
        long rows = ArrowOracle.assertSameRead(file, options(c, List.of(NAME)));

        // Then: projecting changes which columns come back, not which rows match
        assertRows(c, rows);
    }

    /// What the row count says that the two readers agreeing does not: a limit caps the rows, and the
    /// two cases built around an empty result return none at all. Two readers that both come up empty
    /// agree too, so only a count tells them from a scan that found nothing by mistake.
    private static void assertRows(Case c, long rows) {
        if (c.limit() != null) {
            assertThat(rows).as("the limit caps the rows").isLessThanOrEqualTo(c.limit());
        }
        if (c.empty()) {
            assertThat(rows).as("no row matches").isZero();
        } else {
            assertThat(rows).as("the filter keeps rows").isPositive();
        }
    }

    /// The chunks vortex-java's scan cuts, which an Arrow comparison cannot see: the projection, in
    /// order, and none of them empty, as Rust returns no empty batch.
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void chunksKeepTheProjectionAndAreNeverEmpty(Case c) throws IOException {
        // Given
        List<ColumnName> columns = List.of(ID, QTY, NAME);
        List<Long> rowCounts = new ArrayList<>();

        // When
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator chunks = reader.scan(options(c, columns))) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next()) {
                    rowCounts.add(chunk.rowCount());
                    assertThat(List.copyOf(chunk.columns().keySet())).as("the projected columns, in order")
                            .isEqualTo(columns);
                }
            }
        }

        // Then: no empty chunk, as Rust returns no empty batch, and the two cases built around an
        // empty result yield no chunk at all
        assertThat(rowCounts).noneMatch(count -> count == 0);
        assertThat(rowCounts.isEmpty()).as("an empty case yields no chunk").isEqualTo(c.empty());
    }

    /// vortex-jni takes no limit of its own — the bundled version refuses a scan with both a filter
    /// and a limit ("Vortex doesn't support scans with both a filter and a limit") — so [ArrowOracle]
    /// cuts the rows past the limit instead, as Rust's ordered scan does.
    private static ScanOptions options(Case c, List<ColumnName> columns) {
        ScanOptions options = ScanOptions.columns(columns.toArray(ColumnName[]::new)).withFilter(c.filter());
        if (c.limit() != null) {
            options = options.withLimit(ScanLimit.of(c.limit()));
        }
        return options;
    }
}
