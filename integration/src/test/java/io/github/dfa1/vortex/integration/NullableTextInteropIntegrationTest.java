package io.github.dfa1.vortex.integration;

import dev.vortex.api.DataSource;
import dev.vortex.api.ImmutableScanOptions;
import dev.vortex.api.Expression;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.ScanOptions;
import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.NullableData;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntPredicate;
import java.util.function.IntFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Each column goes through vortex-jni and vortex-java, and the two files must hold the same
/// encoding tree, data and zone stats table alike. Each shape steers the cascade to a different
/// winner.
/// A nullable text column without a null is written without a validity, as Rust writes an all-valid
/// string array (#650), and one with nulls keeps its validity in the text encoding (FSST on its
/// codes, OnPair, VarBinView, a dictionary's null entry), as Rust does, instead of under
/// `vortex.masked`. Every shape is read back by Java and by vortex-jni, full, filtered and
/// row-ranged, compact files included.
class NullableTextInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ColumnName V = ColumnName.of("v");
    private static final int ROWS = 4 * 8192;
    private static final long[] RANDOM = new Random(7).longs(ROWS).toArray();

    static {
        NativeLoader.loadJni();
    }

    static Stream<Arguments> shapes() {
        IntPredicate every7 = i -> i % 7 == 0;
        IntFunction<String> few = i -> "value-" + Math.floorMod(RANDOM[i], 10);
        IntFunction<String> many = i -> "some longer text value number " + Math.floorMod(RANDOM[i], 5000) + " end";
        IntFunction<String> unique = i -> "row-" + RANDOM[i];
        return Stream.of(
                shape("few distinct, no nulls", few, _ -> false),
                shape("many distinct, no nulls", many, _ -> false),
                shape("unique, no nulls", unique, _ -> false),
                shape("few distinct", few, every7),
                shape("many distinct", many, every7),
                shape("unique", unique, every7),
                shape("one null", few, i -> i == 5),
                shape("95% null", few, i -> Math.floorMod(RANDOM[i] >>> 20, 100) < 95),
                // mostly null and too varied for a dictionary: Rust 0.95's string sparse scheme
                // keeps the valid rows alone, the other text schemes compressing them
                shape("unique, 95% null", unique, i -> Math.floorMod(RANDOM[i] >>> 20, 100) < 95),
                shape("long unique, 95% null", i -> "a longer row that is not inlined " + RANDOM[i],
                        i -> Math.floorMod(RANDOM[i] >>> 20, 100) < 95),
                // sampled hex: Rust 0.97 charges the trial's FSST symbol table once, not scaled up
                // with the sample, which picks sparse on this near-tie as vortex-jni does
                shape("hex, 93% null", i -> Long.toHexString(RANDOM[i]) + Long.toHexString(RANDOM[i] * 31),
                        i -> Math.floorMod(RANDOM[i] >>> 20, 100) < 93),
                // a dict layout whose FSST values keep a plain bitmap for their one null entry:
                // Rust's fsst_compress rebuilds it from the mask, the sparse it compressed to lost
                shape("unique, 99% null", unique, i -> Math.floorMod(RANDOM[i] >>> 20, 100) < 99),
                // a dict layout whose FSST values dict-encode their lengths, as Rust compresses a
                // dict layout's values with nothing barred
                shape("unique, 85% null", unique, i -> Math.floorMod(RANDOM[i] >>> 20, 100) < 85),
                shape("runs of nulls", few, i -> (i / 500) % 3 == 0));
    }

    /// The shapes whose whole tree is Rust's. Many distinct values still differ, with or without
    /// nulls: Java admits them to its dict layout, which Rust's does not (its probe applies to numbers
    /// only, #650).
    static Stream<Arguments> treeShapes() {
        return shapes().filter(a -> !a.get()[0].toString().startsWith("many distinct"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("treeShapes")
    void javaWritesTheEncodingTreeJniWrites(String name, IntFunction<String> values, IntPredicate isNull,
                                            @TempDir Path tmp) throws Exception {
        // Given
        Path jniFile = tmp.resolve("jni.vortex");
        Path javaFile = tmp.resolve("java.vortex");
        writeWithJni(jniFile, values, isNull);
        List<String> expected = EncodingTrees.of(jniFile);

        // When
        writeWithJava(javaFile, values, isNull, WriteOptions.defaults());

        // Then — byte for byte too: FSST trains on the valid rows only, as Rust's
        // fsst_train_compressor; on the null rows' empty placeholders its symbol table differed
        assertThat(EncodingTrees.of(javaFile)).isEqualTo(expected);
        assertThat(EncodingTrees.flatBuffersHex(javaFile)).isEqualTo(EncodingTrees.flatBuffersHex(jniFile));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void jniReadsJavaFile(String name, IntFunction<String> values, IntPredicate isNull, @TempDir Path tmp)
            throws Exception {
        assertJniReads(values, isNull, WriteOptions.defaults(), tmp);
    }

    /// Compact writes add Zstd; vortex-jni cannot write them, so only its read of Java's file checks them.
    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void jniReadsJavaCompactFile(String name, IntFunction<String> values, IntPredicate isNull, @TempDir Path tmp)
            throws Exception {
        assertJniReads(values, isNull, WriteOptions.defaults().withCompact(true), tmp);
    }

    /// Rust 0.97 sizes a compact text column's Zstd frames to about 1 MiB (vortex-data/vortex#12961):
    /// 4 KiB values make 256 a frame, so a chunk spans several frames and a row range starting
    /// inside one must decompress only the frames it overlaps. vortex-jni reads the whole file and
    /// the range as vortex-java does.
    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.Tag("slow")
    void jniReadsJavaCompactWideTextAcrossFrames(@TempDir Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("wide.vortex");
        int rows = 4096;
        String[] strings = new String[rows];
        boolean[] valid = new boolean[rows];
        String pad = "w".repeat(4092);
        for (int i = 0; i < rows; i++) {
            valid[i] = i % 11 != 0;
            strings[i] = valid[i] ? String.format("%04d", i) + pad : null;
        }
        DType.Struct schema = new DType.Struct(List.of(V), List.of(DTypes.UTF8.asNullable()), false);
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = io.github.dfa1.vortex.writer.VortexWriter.create(channel, schema,
                     WriteOptions.defaults().withCompact(true))) {
            writer.writeChunk(Map.of(V, new NullableData(strings, valid)));
        }

        // When
        long all = ArrowOracle.assertSameRead(file, io.github.dfa1.vortex.reader.ScanOptions.all());
        long ranged = ArrowOracle.assertSameRead(file, io.github.dfa1.vortex.reader.ScanOptions.all()
                .withRowRange(io.github.dfa1.vortex.reader.ScanRowRange.of(300, 3000)));

        // Then
        assertThat(all).isEqualTo(rows);
        assertThat(ranged).isEqualTo(2700);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void javaReadsItsOwnFile(String name, IntFunction<String> values, IntPredicate isNull, @TempDir Path tmp)
            throws Exception {
        // Given
        Path file = tmp.resolve("java.vortex");
        writeWithJava(file, values, isNull, WriteOptions.defaults());

        // When
        List<String> result = readWithJava(file);

        // Then
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            expected.add(isNull.test(i) ? null : values.apply(i));
        }
        assertThat(result).isEqualTo(expected);
    }

    private static void assertJniReads(IntFunction<String> values, IntPredicate isNull, WriteOptions options,
                                       Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("java.vortex");
        writeWithJava(file, values, isNull, options);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            expected.add(isNull.test(i) ? null : values.apply(i));
        }
        String threshold = values.apply(ROWS / 2);

        // When
        List<String> result = readWithJni(file, ScanOptions.builder());
        // a filtered and a row-range read prune and slice, which a full scan never does
        List<String> filtered = readWithJni(file, ScanOptions.builder().filter(Expression.binary(
                Expression.BinaryOp.EQ, Expression.column("v"), Expression.literal(threshold))));
        List<String> range = readWithJni(file, ScanOptions.builder().rowRangeBegin(1000).rowRangeEnd(20_000));

        // Then
        assertThat(result).isEqualTo(expected);
        assertThat(filtered).isEqualTo(expected.stream().filter(threshold::equals).toList());
        assertThat(range).isEqualTo(expected.subList(1000, 20_000));
    }

    private static Arguments shape(String name, IntFunction<String> values, IntPredicate isNull) {
        return Arguments.of(name, values, isNull);
    }

    private static void writeWithJni(Path path, IntFunction<String> values, IntPredicate isNull) throws Exception {
        Schema schema = new Schema(List.of(Field.nullable("v", new ArrowType.Utf8())));
        try (VortexWriter writer = VortexWriter.builder(SESSION, path.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build();
             VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            VarCharVector vector = (VarCharVector) root.getVector("v");
            vector.allocateNew();
            for (int i = 0; i < ROWS; i++) {
                if (isNull.test(i)) {
                    vector.setNull(i);
                } else {
                    vector.setSafe(i, values.apply(i).getBytes(StandardCharsets.UTF_8));
                }
            }
            vector.setValueCount(ROWS);
            root.setRowCount(ROWS);
            try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                 ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, arrowSchema);
                writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
            }
        }
    }

    private static void writeWithJava(Path path, IntFunction<String> values, IntPredicate isNull,
                                      WriteOptions options) throws IOException {
        boolean[] valid = new boolean[ROWS];
        String[] strings = new String[ROWS];
        for (int i = 0; i < ROWS; i++) {
            valid[i] = !isNull.test(i);
            strings[i] = valid[i] ? values.apply(i) : null;
        }
        DType.Struct schema = new DType.Struct(List.of(V), List.of(DTypes.UTF8.asNullable()), false);
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = io.github.dfa1.vortex.writer.VortexWriter.create(channel, schema, options)) {
            writer.writeChunk(Map.of(V, new NullableData(strings, valid)));
        }
    }

    private static List<String> readWithJava(Path file) throws IOException {
        List<String> out = new ArrayList<>();
        try (var reader = io.github.dfa1.vortex.reader.VortexReader.open(file);
             var scan = reader.scan(io.github.dfa1.vortex.reader.ScanOptions.all())) {
            while (scan.hasNext()) {
                try (var chunk = scan.next()) {
                    var column = io.github.dfa1.vortex.reader.array.MaskedArray.unwrap(chunk.column(V));
                    var array = (io.github.dfa1.vortex.reader.array.VarBinArray) column.inner();
                    for (int i = 0; i < chunk.rowCount(); i++) {
                        boolean valid = column.validity() == null || column.validity().getBoolean(i);
                        out.add(valid ? array.getString(i) : null);
                    }
                }
            }
        }
        return out;
    }

    /// Partitions come back in vortex-jni's order, which is the file's for a single-chunk column (all
    /// the shapes here); a multi-chunk shape would need them ordered.
    private static List<String> readWithJni(Path file, ImmutableScanOptions.Builder options) throws IOException {
        // vortex-jni scans unordered by default: a file of several chunks can come back in the order
        // its splits finish, which the row-for-row comparison would read as wrong values
        ScanOptions opts = options.projection(Expression.select(new String[]{"v"}, Expression.root()))
                .ordered(true).build();
        List<String> out = new ArrayList<>();
        DataSource ds = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString());
        Scan scan = ds.scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    FieldVector vec = root.getVector("v");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        out.add(vec.isNull(i) ? null : vec.getObject(i).toString());
                    }
                }
            }
        }
        return out;
    }
}
