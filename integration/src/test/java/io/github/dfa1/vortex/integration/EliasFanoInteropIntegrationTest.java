package io.github.dfa1.vortex.integration;

import dev.vortex.api.DataSource;
import dev.vortex.api.Expression;
import dev.vortex.api.ImmutableScanOptions;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.ScanOptions;
import dev.vortex.api.Session;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/// Reads `fixtures/elias_fano.vortex`, four sorted unsigned columns compressed by Rust 0.95's own
/// `EliasFanoScheme` (`scripts/fixtures/elias-fano`): each `fastlanes.for` over `vortex.elias_fano`,
/// whose bucket counts are `vortex.unary` and whose low bits are bit-packed (#784). Rust's default
/// compressor never picks Elias-Fano and no edition admits it, so vortex-jni cannot write such a
/// file, and the checked-in fixture stands in for a jni-written one. vortex-jni reads it, so Java
/// must read what vortex-jni reads.
///
/// The columns cover every unsigned width and the shapes the bucket counts take: one value per
/// bucket and more (`u64_squares`), every value twice (`u32_pairs`), a run of zeros then empty
/// buckets (`u16_gaps`), and about twenty values per bucket (`u8_dense`, `u8` past 127 too).
class EliasFanoInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 5_000;
    private static final List<String> COLUMNS = List.of("u64_squares", "u32_pairs", "u16_gaps", "u8_dense");

    static {
        NativeLoader.loadJni();
    }

    @Test
    void rustWritesEliasFano_javaReadsWhatJniReads() throws Exception {
        // Given
        Path file = fixture();
        List<String> jni = readWithJni(file, ScanOptions.builder());

        // When
        List<String> result = readWithJava(file, null);

        // Then — the fixture's generator documents these values
        try (var vf = VortexReader.open(file)) {
            assertThat(InspectorTree.build(vf).usedEncodings())
                    .contains("fastlanes.for", "vortex.elias_fano", "vortex.unary", "fastlanes.bitpacked");
        }
        assertThat(jni).isEqualTo(expected(0, ROWS));
        assertThat(result).isEqualTo(jni);
    }

    @Test
    void filteredRead_javaKeepsTheRowsJniKeeps() throws Exception {
        // Given — u64_squares = 1_000_000 + i^2 reaches 10_000_000 at row 3000
        Path file = fixture();
        List<String> jni = readWithJni(file, ScanOptions.builder().filter(Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("u64_squares"), Expression.literalU64(10_000_000L))));

        // When
        List<String> result = readWithJava(file, ScanFilter.gte(ColumnName.of("u64_squares"), 10_000_000L));

        // Then
        assertThat(jni).isEqualTo(expected(3_000, ROWS));
        assertThat(result).isEqualTo(jni);
    }

    @Test
    void rowRangeRead_jniSlicesTheChildren() throws Exception {
        // Given — a range starting and ending inside 1024-value bit-packing blocks
        Path file = fixture();

        // When
        List<String> result = readWithJni(file, ScanOptions.builder().rowRangeBegin(123).rowRangeEnd(4_567));

        // Then
        assertThat(result).isEqualTo(expected(123, 4_567));
    }

    private Path fixture() throws Exception {
        return Path.of(Objects.requireNonNull(getClass().getResource("/fixtures/elias_fano.vortex")).toURI());
    }

    /// The rows `from` to `to`, as `scripts/fixtures/elias-fano` writes them.
    private static List<String> expected(int from, int to) {
        List<String> rows = new ArrayList<>();
        for (long i = from; i < to; i++) {
            rows.add(String.join("|", String.valueOf(1_000_000 + i * i), String.valueOf((i / 2) * 5 + 3),
                    String.valueOf(i * i / 400), String.valueOf(i * 250 / ROWS)));
        }
        return rows;
    }

    private static List<String> readWithJava(Path file, ScanFilter filter) throws Exception {
        List<String> rows = new ArrayList<>();
        io.github.dfa1.vortex.reader.ScanOptions options = io.github.dfa1.vortex.reader.ScanOptions.all();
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

    /// An unsigned value as its decimal digits: the narrow carriers hold the bits, signed.
    private static String render(Array column, long i) {
        return switch (column) {
            case LongArray longs -> Long.toUnsignedString(longs.getLong(i));
            case IntArray ints -> String.valueOf(Integer.toUnsignedLong(ints.getInt(i)));
            case ShortArray shorts -> String.valueOf(Short.toUnsignedLong(shorts.getShort(i)));
            case ByteArray bytes -> String.valueOf(Byte.toUnsignedLong(bytes.getByte(i)));
            default -> throw new IllegalStateException("unexpected " + column.getClass().getSimpleName());
        };
    }

    private static List<String> readWithJni(Path file, ImmutableScanOptions.Builder options) throws Exception {
        List<String> rows = new ArrayList<>();
        try (DataSource ds = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString())) {
            Scan scan = ds.scan(options.ordered(true).build());
            while (scan.hasNext()) {
                Partition partition = scan.next();
                try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                    while (reader.loadNextBatch()) {
                        VectorSchemaRoot root = reader.getVectorSchemaRoot();
                        for (int i = 0; i < root.getRowCount(); i++) {
                            List<String> cells = new ArrayList<>(COLUMNS.size());
                            for (String column : COLUMNS) {
                                cells.add(jniCell(root.getVector(column), i));
                            }
                            rows.add(String.join("|", cells));
                        }
                    }
                }
            }
        }
        return rows;
    }

    private static String jniCell(FieldVector vector, int i) {
        return switch (vector) {
            case UInt8Vector v -> Long.toUnsignedString(v.get(i));
            case UInt4Vector v -> String.valueOf(Integer.toUnsignedLong(v.get(i)));
            case UInt2Vector v -> String.valueOf((int) v.get(i));
            case UInt1Vector v -> String.valueOf(Byte.toUnsignedLong(v.get(i)));
            default -> throw new IllegalStateException("unexpected " + vector.getClass().getSimpleName());
        };
    }
}
