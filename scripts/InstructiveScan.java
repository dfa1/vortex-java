import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.time.Duration;

/// The workload `scripts/instructive.sh` profiles (#901): full scans of one `.vortex` file, every
/// column of every chunk materialized, as `RealFileScanBenchmark.scanAll` does, for a fixed time.
///
/// Unlike the benchmark it opens the file once and scans it again and again. A freshly opened
/// reader maps the file anew, and the first read of each page faults; on macOS the profiler's
/// process-wide timer charges those faults to the loads that took them, so a profile of a
/// reader-per-scan workload shows a single load at a segment's first read as half the time when
/// the faults cost about 3% of it. Reusing the reader keeps the recorded window fault-free.
///
///     java --enable-native-access=ALL-UNNAMED -cp performance/target/benchmarks.jar \
///         scripts/InstructiveScan.java <file.vortex> <seconds>
public class InstructiveScan {

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("usage: InstructiveScan <file.vortex> <seconds>");
            System.exit(2);
        }
        Path file = Path.of(args[0]);
        long deadline = System.nanoTime() + Duration.ofSeconds(Long.parseLong(args[1])).toNanos();
        long scans = 0;
        long bytes = 0;
        try (VortexReader reader = VortexReader.open(file)) {
            while (System.nanoTime() < deadline) {
                bytes += scan(reader);
                scans++;
            }
        }
        System.out.printf("%d scans of %s (%d bytes materialized)%n", scans, file.getFileName(), bytes);
    }

    private static long scan(VortexReader reader) throws IOException {
        long bytes = 0;
        try (var chunks = reader.scan(ScanOptions.all())) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next(); Arena arena = Arena.ofConfined()) {
                    for (Chunk.Column column : chunk.columns().values()) {
                        bytes += materialize(column.array(), arena);
                    }
                }
            }
        }
        return bytes;
    }

    // Struct/list/variant columns have no primary segment: counted by length, as the benchmark does.
    private static long materialize(Array array, Arena arena) {
        try {
            return array.materialize(arena).byteSize();
        } catch (VortexException e) {
            return array.length();
        }
    }
}
