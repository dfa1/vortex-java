package io.github.dfa1.vortex.performance;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/// A server's small query, many at once: project the first column and read only its first chunk,
/// the shape of a time-range lookup that zone maps cut down to one chunk. Run with `-t 1` and
/// `-t 8` (JMH threads) to see contention.
///
/// - `reopenPerQuery`: each query opens (confined), maps and parses the file, then closes it;
///   the way to query one file from several threads with confined readers only.
/// - `sharedReader`: every thread scans one reader from `VortexReader.openShared` (#814), as
///   RocksDB's table cache shares open SSTs.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(value = 1, jvmArgsAppend = {
        "--enable-native-access=ALL-UNNAMED"
})
public class SharedReaderBenchmark {

    /// The file to query; required, set with `-p file=...`.
    @Param("")
    public String file;

    private VortexReader shared;
    private ScanOptions query;

    /// Opens the shared reader and picks the first column.
    ///
    /// @throws IOException if the file cannot be opened
    @Setup(Level.Trial)
    public void open() throws IOException {
        shared = VortexReader.openShared(Path.of(file));
        ColumnName first = ((DType.Struct) shared.dtype()).fieldNames().getFirst();
        query = ScanOptions.columns(first);
    }

    /// Closes the shared reader.
    @TearDown(Level.Trial)
    public void close() {
        shared.close();
    }

    /// Opens, queries and closes the file on every call.
    ///
    /// @return the materialized bytes (returned so JMH keeps the work)
    /// @throws IOException if the file cannot be opened
    @Benchmark
    public long reopenPerQuery() throws IOException {
        try (VortexReader reader = VortexReader.open(Path.of(file))) {
            return firstChunk(reader);
        }
    }

    /// Queries the reader every thread shares.
    ///
    /// @return the materialized bytes (returned so JMH keeps the work)
    @Benchmark
    public long sharedReader() {
        return firstChunk(shared);
    }

    private long firstChunk(VortexReader reader) {
        try (ScanIterator chunks = reader.scan(query);
             Chunk chunk = chunks.next();
             Arena arena = Arena.ofConfined()) {
            Array column = chunk.columns().values().iterator().next().array();
            return column.materialize(arena).byteSize();
        }
    }
}
