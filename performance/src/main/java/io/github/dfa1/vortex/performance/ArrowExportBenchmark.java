package io.github.dfa1.vortex.performance;

import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.jdbc.driver.VortexDriver;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ViewVarCharVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/// The Arrow export (#729) against its alternatives: the same full scan of a 1M-row file read three
/// ways, each touching every value once.
///
/// - [#nativeScan] — vortex-java's own reader, no SQL and no Arrow: the floor the export can
///   approach.
/// - [#arrowExport] — vortex-arrow's `ArrowExport.reader`, values read from the Arrow vectors.
/// - [#jdbcRows] — `jdbc:vortex:` (Calcite), one `ResultSet.next()` per row: the row-by-row
///   access an Arrow consumer has today.
///
/// ADBC's `adbc-driver-jdbc` over `jdbc:vortex:` measured 60 ms/op here, twice [#jdbcRows]: it reads
/// the rows through JDBC, then copies each value into Arrow. That route is ruled out for #729, so
/// it is not kept as a benchmark.
///
/// Strings are consumed by byte length on the native and Arrow paths; JDBC has no such accessor,
/// so [#jdbcRows] pays for `getString`, as any JDBC client does.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(value = 3, jvmArgsAppend = {
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--enable-native-access=ALL-UNNAMED",
        "--sun-misc-unsafe-memory-access=allow"
})
public class ArrowExportBenchmark {

    private static final int ROWS = 1_000_000;
    private static final int CHUNK_SIZE = 100_000;
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName PRICE = ColumnName.of("price");
    private static final ColumnName SYM = ColumnName.of("sym");
    private static final String SQL = "select id, price, sym from vtx.trades";
    // low-cardinality symbols, as in real trade data, so the writer picks its usual string encodings
    private static final String[] SYMBOLS = {"AAPL", "MSFT", "GOOG", "AMZN", "NVDA", "META", "TSLA", "ORCL"};

    private Path dir;
    private Path file;
    private Connection jdbc;
    private BufferAllocator allocator;

    @Setup(Level.Trial)
    public void setup(BenchmarkParams params) throws IOException, SQLException {
        dir = Files.createTempDirectory("arrow-export-bench");
        file = dir.resolve("trades.vortex");
        writeFixture(file);

        jdbc = new VortexDriver().connect("jdbc:vortex:" + dir, new Properties());
        allocator = new RootAllocator();

        // All paths must read the same data, or the comparison is meaningless. Checked only in the
        // slowest trial: running every path in each fork pollutes the type profiles of the one timed.
        if (!params.getBenchmark().endsWith(".jdbcRows")) {
            return;
        }
        long expected = nativeScan();
        long arrowSum = arrowExport();
        long jdbcSum = jdbcRows();
        if (arrowSum != expected || jdbcSum != expected) {
            throw new IllegalStateException("paths disagree: native=" + expected
                    + " arrowExport=" + arrowSum + " jdbc=" + jdbcSum);
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws Exception {
        allocator.close();
        jdbc.close();
        Files.deleteIfExists(file);
        Files.deleteIfExists(dir);
    }

    /// vortex-java's reader, decoding each chunk and folding every value.
    ///
    /// @return a checksum over all values
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long nativeScan() throws IOException {
        long sum = 0L;
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator chunks = reader.scan(ScanOptions.columns(ID, PRICE, SYM))) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next()) {
                    LongArray id = chunk.column(ID);
                    DoubleArray price = chunk.column(PRICE);
                    VarBinArray sym = chunk.column(SYM);
                    long n = id.length();
                    for (long i = 0; i < n; i++) {
                        sum += id.getLong(i) + (long) price.getDouble(i) + sym.getByteLength(i);
                    }
                }
            }
        }
        return sum;
    }

    /// vortex-arrow's export: the same scan as an Arrow stream, then every value read from the
    /// Arrow vectors.
    ///
    /// @return a checksum over all values
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long arrowExport() throws IOException {
        long sum = 0L;
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(ID, PRICE, SYM), allocator)) {
            VectorSchemaRoot root = arrow.getVectorSchemaRoot();
            while (arrow.loadNextBatch()) {
                BigIntVector id = (BigIntVector) root.getVector(0);
                Float8Vector price = (Float8Vector) root.getVector(1);
                ViewVarCharVector sym = (ViewVarCharVector) root.getVector(2);
                int n = root.getRowCount();
                for (int i = 0; i < n; i++) {
                    sum += id.get(i) + (long) price.get(i) + sym.getValueLength(i);
                }
            }
        }
        return sum;
    }

    /// `jdbc:vortex:`, row by row.
    ///
    /// @return a checksum over all values
    /// @throws SQLException if the query fails
    @Benchmark
    public long jdbcRows() throws SQLException {
        long sum = 0L;
        try (Statement st = jdbc.createStatement();
             ResultSet rs = st.executeQuery(SQL)) {
            while (rs.next()) {
                sum += rs.getLong(1) + (long) rs.getDouble(2) + rs.getString(3).length();
            }
        }
        return sum;
    }

    private static void writeFixture(Path file) throws IOException {
        DType.Struct schema = DType.structBuilder()
                .field(ID, DTypes.I64)
                .field(PRICE, DTypes.F64)
                .field(SYM, DTypes.UTF8)
                .build();
        Random rng = new Random(42L);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             VortexWriter writer = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            for (int c = 0; c < ROWS / CHUNK_SIZE; c++) {
                long[] id = new long[CHUNK_SIZE];
                double[] price = new double[CHUNK_SIZE];
                String[] sym = new String[CHUNK_SIZE];
                for (int i = 0; i < CHUNK_SIZE; i++) {
                    id[i] = (long) c * CHUNK_SIZE + i;
                    price[i] = Math.round(rng.nextDouble() * 100_000) / 100.0;
                    sym[i] = SYMBOLS[rng.nextInt(SYMBOLS.length)];
                }
                writer.writeChunk(Map.of(ID, id, PRICE, price, SYM, sym));
            }
        }
    }
}
