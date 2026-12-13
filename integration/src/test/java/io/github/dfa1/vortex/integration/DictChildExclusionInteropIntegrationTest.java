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
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust's pull rules keep zigzag anywhere below every dictionary's codes (#809), and delta directly
/// on them only (Rust 0.97, vortex-data/vortex#12667): a monotone child further down, such as
/// run-end's ends, may still take delta. vortex-jni writes only the `core` edition, which has no
/// delta, so no jni-written tree can show this: Java writes under `preview2026.08.0` and the test
/// checks the codes subtree directly, then that vortex-jni reads the file back. The global dictionary is off, since a dict layout's codes are compressed
/// with no dictionary scheme above them, where Rust does allow delta.
class DictChildExclusionInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ColumnName V = ColumnName.of("v");
    private static final long[] RANDOM = new Random(11).longs(4096).toArray();

    static {
        NativeLoader.loadJni();
    }

    static Stream<Arguments> shapes() {
        return Stream.of(
                Arguments.of("cycle of 1024", cycle(1024, 8192)),
                Arguments.of("cycle of 2048", cycle(2048, 16384)),
                Arguments.of("cycle of 4096", cycle(4096, 16384)),
                Arguments.of("runs of 1024 values", runs(1024, 65536)));
    }

    /// Wide sorted values, each repeated equally often in ascending order. Ties in frequency go to
    /// the smaller value, so the codes are `0, 1, 2, ...` again and again.
    private static long[] cycle(int distinct, int rows) {
        long[] sorted = Arrays.stream(RANDOM, 0, distinct).map(v -> v >>> 8).sorted().toArray();
        long[] values = new long[rows];
        for (int i = 0; i < rows; i++) {
            values[i] = sorted[i % distinct];
        }
        return values;
    }

    /// The values of [#cycle(int, int)], each held for a run of 1 to 64 rows, so the codes are
    /// runs whose run-end ends climb steadily.
    private static long[] runs(int distinct, int rows) {
        long[] sorted = Arrays.stream(RANDOM, 0, distinct).map(v -> v >>> 8).sorted().toArray();
        long[] values = new long[rows];
        for (int i = 0, run = 0; i < rows; run++) {
            int length = 1 + (int) Math.floorMod(RANDOM[run % RANDOM.length] >>> 32, 64L);
            for (int j = 0; j < length && i < rows; j++) {
                values[i++] = sorted[run % distinct];
            }
        }
        return values;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void dictCodesNeverDirectlyDeltaNorZigzag_andJniReadsTheFile(String name, long[] values, @TempDir Path tmp)
            throws Exception {
        // Given
        Path file = tmp.resolve("java.vortex");

        // When
        writeWithJava(file, values);

        // Then
        List<String> tree = EncodingTrees.of(file);
        assertThat(codesRoots(tree)).noneMatch(line -> line.contains("fastlanes.delta"));
        assertThat(codesSubtrees(tree)).noneMatch(line -> line.contains("vortex.zigzag"));
        assertThat(readWithJni(file)).isEqualTo(values);
    }

    @Test
    void deltaStillTakesRunEndEndsBelowCodes(@TempDir Path tmp) throws Exception {
        // Given — runs of codes: run-end over the codes, its climbing ends a fit for delta, which
        // Rust 0.96 barred anywhere below the codes and 0.97 bars only directly on them
        Path file = tmp.resolve("java.vortex");
        long[] values = runs(1024, 65536);

        // When
        writeWithJava(file, values);

        // Then
        assertThat(codesSubtrees(EncodingTrees.of(file))).anyMatch(line -> line.contains("fastlanes.delta"));
        assertThat(readWithJni(file)).isEqualTo(values);
    }

    /// The first child (the codes) of each `vortex.dict` array.
    private static List<String> codesRoots(List<String> tree) {
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < tree.size(); i++) {
            if (tree.get(i).strip().equals("vortex.dict")) {
                codes.add(tree.get(i + 1));
            }
        }
        return codes;
    }

    /// Every line below the first child (the codes) of each `vortex.dict` array.
    private static List<String> codesSubtrees(List<String> tree) {
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < tree.size(); i++) {
            String line = tree.get(i);
            if (!line.strip().equals("vortex.dict")) {
                continue;
            }
            int childIndent = indent(line) + 2;
            for (int j = i + 2; j < tree.size() && indent(tree.get(j)) > childIndent; j++) {
                codes.add(tree.get(j));
            }
            codes.add(tree.get(i + 1));
        }
        return codes;
    }

    private static int indent(String line) {
        return line.length() - line.stripLeading().length();
    }

    private static void writeWithJava(Path path, long[] values) throws IOException {
        DType.Struct schema = new DType.Struct(List.of(V), List.of(new DType.Primitive(PType.I64, false)), false);
        WriteOptions options = WriteOptions.defaults().withEdition(Editions.PREVIEW_2026_08_0).withGlobalDict(false);
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, options)) {
            writer.writeChunk(Map.of(V, values));
        }
    }

    private static long[] readWithJni(Path file) throws IOException {
        ScanOptions options = ImmutableScanOptions.builder()
                .projection(Expression.select(new String[]{"v"}, Expression.root())).build();
        List<Long> out = new ArrayList<>();
        DataSource ds = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString());
        Scan scan = ds.scan(JniScans.ordered(options));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector vector = (BigIntVector) root.getVector("v");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        out.add(vector.get(i));
                    }
                }
            }
        }
        return out.stream().mapToLong(Long::longValue).toArray();
    }
}
