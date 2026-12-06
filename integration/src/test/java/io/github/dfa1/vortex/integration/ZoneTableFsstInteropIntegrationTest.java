package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// The zone table of a string column, against what vortex-jni writes for the same rows (#709): its
/// bounds compress with a trained FSST table, so the table's encoding tree, node stats and buffers
/// must match Rust's byte for byte. Shapes vary the zone count (3 to 40 bounds) and how alike the
/// bounds are, from shared URL prefixes to random text, which decides whether FSST's lengths need
/// sparse patches and whether those patches hold one value (a one-row array, #709).
class ZoneTableFsstInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();

    static {
        NativeLoader.loadJni();
    }

    static Stream<Arguments> shapes() {
        BiFunction<Random, Integer, String> sortedUrl = (r, i) -> "https://example.com/catalog/item/" + String.format("%09d", i);
        BiFunction<Random, Integer, String> randomUrl = (r, i) -> "https://example.com/catalog/item/" + Long.toHexString(r.nextLong());
        BiFunction<Random, Integer, String> longText = (r, i) -> "the quick brown fox jumps over the lazy dog number "
                + Long.toHexString(r.nextLong()) + Long.toHexString(r.nextLong()) + " and more text after";
        BiFunction<Random, Integer, String> words = (r, i) -> "category-" + (char) ('a' + r.nextInt(26)) + "-region-" + r.nextInt(1000);
        return Stream.of(
                Arguments.of("sortedUrls3", 3, sortedUrl),
                Arguments.of("sortedUrls40", 40, sortedUrl),
                Arguments.of("randomUrls40", 40, randomUrl),
                Arguments.of("longText40", 40, longText),
                Arguments.of("words16", 16, words));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void javaWritesTheZoneTableJniWrites(String name, int zones, BiFunction<Random, Integer, String> gen, @TempDir Path tmp)
            throws Exception {
        // Given — the same rows through both writers, one 8,192-row zone each
        Random r = new Random(11);
        int n = zones * 8192;
        String[] values = new String[n];
        for (int i = 0; i < n; i++) {
            values[i] = gen.apply(r, i);
        }
        Schema arrow = new Schema(List.of(Field.notNullable("s", ArrowType.Utf8.INSTANCE)));
        Path jni = tmp.resolve("jni.vortex");
        try (VortexWriter w = VortexWriter.builder(SESSION, jni.toAbsolutePath().toUri().toString(), arrow, ALLOCATOR).build();
             VectorSchemaRoot root = VectorSchemaRoot.create(arrow, ALLOCATOR)) {
            VarCharVector v = (VarCharVector) root.getVector("s");
            root.allocateNew();
            for (int i = 0; i < n; i++) {
                v.setSafe(i, values[i].getBytes(StandardCharsets.UTF_8));
            }
            root.setRowCount(n);
            try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR); ArrowSchema as = ArrowSchema.allocateNew(ALLOCATOR)) {
                Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, as);
                w.writeBatch(array.memoryAddress(), as.memoryAddress());
            }
        }
        Path java = tmp.resolve("java.vortex");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("s")), List.of(DTypes.UTF8), false);
        try (FileChannel ch = FileChannel.open(java, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = io.github.dfa1.vortex.writer.VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(ColumnName.of("s"), values));
        }

        // When
        List<String> result = zoneTable(EncodingTrees.withStats(java));

        // Then
        assertThat(result).isEqualTo(zoneTable(EncodingTrees.withStats(jni)));
        assertThat(EncodingTrees.flatBuffersHex(java).getLast()).isEqualTo(EncodingTrees.flatBuffersHex(jni).getLast());
    }

    /// The zone table's lines: the last flat layout under the zoned one.
    private static List<String> zoneTable(List<String> tree) {
        return tree.subList(tree.lastIndexOf("    vortex.flat"), tree.size());
    }
}
