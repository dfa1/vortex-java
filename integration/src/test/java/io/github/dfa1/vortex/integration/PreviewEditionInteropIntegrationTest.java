package io.github.dfa1.vortex.integration;

import dev.vortex.api.DataSource;
import dev.vortex.api.ImmutableScanOptions;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.Session;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.DecimalArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/// Reads `fixtures/preview_2026_11.vortex`, written by Rust 0.95's own encoders under the opt-in
/// `preview2026.11.0` edition (`scripts/fixtures/preview-2026-11`): vortex-jni enables only `core`
/// for writing, so it cannot emit `vortex.widen` or `vortex.decimal_byte_parts.v2`, and a
/// checked-in fixture stands in for a jni-written file (#662). vortex-jni reads it, so Java must
/// read what vortex-jni reads.
///
/// The columns: an integer widen over an `i16` child with nulls, byte parts with one lower part
/// (decimal(38, 2), values past `i64`) and with three (decimal(76, 0), values past `i128`), and a
/// decimal widen over a decimal(18, 2) byte-parts child.
///
/// [ArrowOracle] compares the two readers' Arrow streams over the fixture; the generator's values stay
/// as the ground truth they must agree on. The row-range read stays on vortex-jni alone: vortex-java's
/// `ScanOptions` has no row range (#830).
class PreviewEditionInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 1_000;
    private static final List<String> COLUMNS = List.of("narrow", "wide", "huge", "widened");

    static {
        NativeLoader.loadJni();
    }

    @Test
    void rustWritesPreviewEncodings_javaReadsWhatJniReads() throws Exception {
        // Given
        Path file = fixture();

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all());
        List<String> java = readWithJava(file, null);

        // Then — the fixture's generator documents these values, and the preview encodings are in it
        try (var vf = VortexReader.open(file)) {
            assertThat(InspectorTree.build(vf).usedEncodings())
                    .contains("vortex.widen", "vortex.decimal_byte_parts.v2");
        }
        assertThat(rows).isEqualTo(ROWS);
        assertThat(java).isEqualTo(expected(0, ROWS));
    }

    @Test
    void filteredRead_javaKeepsTheRowsJniKeeps() throws Exception {
        // Given — every 7th `narrow` row is null, so the filter selects rows out of each array
        Path file = fixture();
        ScanFilter filter = ScanFilter.isNotNull(ColumnName.of("narrow"));

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all().withFilter(filter));
        List<String> java = readWithJava(file, filter);

        // Then
        assertThat(rows).as("the filter keeps rows out of every chunk").isPositive();
        assertThat(java).isEqualTo(expected(0, ROWS).stream().filter(row -> !row.startsWith("null|")).toList());
    }

    @Test
    void rowRangeRead_jniSlicesTheChildren() throws Exception {
        // Given
        Path file = fixture();

        // When: vortex-jni's own row range, which vortex-java's ScanOptions has no counterpart for (#830)
        List<String> result = readWithJni(file,
                dev.vortex.api.ScanOptions.builder().rowRangeBegin(123).rowRangeEnd(877));

        // Then
        assertThat(result).isEqualTo(expected(123, 877));
    }

    private Path fixture() throws Exception {
        return Path.of(Objects.requireNonNull(getClass().getResource("/fixtures/preview_2026_11.vortex")).toURI());
    }

    /// The rows `from` to `to`, as `scripts/fixtures/preview-2026-11` writes them.
    private static List<String> expected(int from, int to) {
        List<String> rows = new ArrayList<>();
        for (int i = from; i < to; i++) {
            String narrow = i % 7 == 0 ? "null" : String.valueOf(i % 201);
            BigInteger wideUnscaled = BigInteger.valueOf(i - 500L).multiply(BigInteger.TEN.pow(20))
                    .add(BigInteger.valueOf(i * 7L));
            String wide = i % 5 == 0 ? "null" : new BigDecimal(wideUnscaled, 2).toPlainString();
            String huge = BigInteger.valueOf(i - 500L).shiftLeft(200).add(BigInteger.valueOf(i)).toString();
            String widened = i % 3 == 0 ? "null" : BigDecimal.valueOf(i * 1_000_003L - 7_000, 2).toPlainString();
            rows.add(String.join("|", narrow, wide, huge, widened));
        }
        return rows;
    }

    /// The rows through vortex-java's per-row API, as the generator writes them. [ArrowOracle] makes
    /// the two readers agree; this is the ground truth they must agree *on*, which a comparison between
    /// them cannot give — a file both read the same wrong way compares equal too.
    private static List<String> readWithJava(Path file, ScanFilter filter) throws Exception {
        List<String> rows = new ArrayList<>();
        ScanOptions options = ScanOptions.all();
        if (filter != null) {
            options = options.withFilter(filter);
        }
        try (var reader = VortexReader.open(file); var scan = reader.scan(options)) {
            while (scan.hasNext()) {
                try (Chunk chunk = scan.next()) {
                    for (long i = 0; i < chunk.rowCount(); i++) {
                        List<String> cells = new ArrayList<>(COLUMNS.size());
                        for (String column : COLUMNS) {
                            cells.add(render(chunk.column(ColumnName.of(column)), i));
                        }
                        rows.add(String.join("|", cells));
                    }
                }
            }
        }
        return rows;
    }

    private static String render(Array column, long i) {
        Array values = column;
        if (column instanceof MaskedArray masked) {
            if (!masked.isValid(i)) {
                return "null";
            }
            values = masked.inner();
        }
        return switch (values) {
            case LongArray longs -> String.valueOf(longs.getLong(i));
            case DecimalArray decimals -> decimals.getDecimal(i).toPlainString();
            default -> throw new IllegalStateException("unexpected " + values.getClass().getSimpleName());
        };
    }

    private static List<String> readWithJni(Path file, ImmutableScanOptions.Builder options) throws Exception {
        List<String> rows = new ArrayList<>();
        try (DataSource ds = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString())) {
            Scan scan = ds.scan(options.build());
            while (scan.hasNext()) {
                Partition partition = scan.next();
                try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                    while (reader.loadNextBatch()) {
                        VectorSchemaRoot root = reader.getVectorSchemaRoot();
                        for (int i = 0; i < root.getRowCount(); i++) {
                            List<String> cells = new ArrayList<>(COLUMNS.size());
                            for (String column : COLUMNS) {
                                FieldVector vector = root.getVector(column);
                                Object value = vector.getObject(i);
                                cells.add(switch (value) {
                                    case null -> "null";
                                    case BigDecimal decimal -> decimal.toPlainString();
                                    default -> value.toString();
                                });
                            }
                            rows.add(String.join("|", cells));
                        }
                    }
                }
            }
        }
        return rows;
    }
}
