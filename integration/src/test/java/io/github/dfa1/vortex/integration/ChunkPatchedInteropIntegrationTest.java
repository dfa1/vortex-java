package io.github.dfa1.vortex.integration;

import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.NullableData;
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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust 0.97's `vortex.patched.integer` and `vortex.patched.float` (#890 follow-up): under the
/// `unstable` edition the integer sparse scheme writes its patches around a constant and ALP moves
/// its exceptions to a patched wrapper. vortex-jni writes only the `core` edition, so Java writes
/// and vortex-jni reads, every scan compared through [ArrowOracle]: full, a row range that starts
/// inside a 1024-row patch chunk and spans several, and filters.
class ChunkPatchedInteropIntegrationTest {

    private static final ColumnName X = ColumnName.of("x");
    private static final ColumnName V = ColumnName.of("v");
    private static final int ROWS = 5_000;

    @TempDir
    static Path tmp;
    private static Path file;

    static {
        NativeLoader.loadJni();
    }

    @BeforeAll
    static void writeWithJava() throws IOException {
        // two-decimal floats with an exception every 50th row, and a dominant 7 with every 200th
        // row different, the floats with nulls: ALP with patches, and sparse around its top value
        double[] x = new double[ROWS];
        boolean[] xValid = new boolean[ROWS];
        long[] v = new long[ROWS];
        for (int i = 0; i < ROWS; i++) {
            x[i] = i % 50 == 0 ? Math.PI * i : 1 + (i % 97) * 0.25;
            xValid[i] = i % 13 != 0;
            v[i] = i % 200 == 0 ? i * 1_000_003L : 7;
        }
        file = tmp.resolve("patched.vortex");
        DType.Struct schema = new DType.Struct(List.of(X, V),
                List.of(DTypes.F64.asNullable(), DTypes.I64), false);
        WriteOptions options = WriteOptions.defaults().withEdition(Editions.UNSTABLE_2026_10_0).withGlobalDict(false);
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, options)) {
            writer.writeChunk(Map.of(X, new NullableData(x, xValid), V, v));
        }
    }

    @Test
    void javaWritesBothPatchedIds() throws IOException {
        // Given — the file written in writeWithJava

        // When
        List<String> tree = EncodingTrees.of(file);

        // Then
        assertThat(tree).anyMatch(line -> line.strip().equals("vortex.patched.float"));
        assertThat(tree).anyMatch(line -> line.strip().equals("vortex.patched.integer"));
    }

    static Stream<Arguments> scans() {
        return Stream.of(
                Arguments.of("all", ScanOptions.all(), ROWS),
                Arguments.of("rows 1000..3100", ScanOptions.all().withRowRange(ScanRowRange.of(1_000, 3_100)), 2_100),
                Arguments.of("x >= 20", ScanOptions.all().withFilter(ScanFilter.gte(X, 20.0)), -1),
                Arguments.of("v > 7", ScanOptions.all().withFilter(ScanFilter.gt(V, 7L)), -1));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void jniReadsWhatJavaReads(String name, ScanOptions options, long expectedRows) throws IOException {
        // Given — the file written in writeWithJava, scanned with `options`

        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isPositive();
        if (expectedRows >= 0) {
            assertThat(rows).isEqualTo(expectedRows);
        }
    }
}
