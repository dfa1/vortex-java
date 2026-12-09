package io.github.dfa1.vortex.performance;

import io.github.dfa1.vortex.arrow.ArrowImport;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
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
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/// The Arrow import (#840) against the writer it feeds: the same 1M rows written from plain Java
/// arrays ([#javaWrite]) and from Arrow batches ([#arrowImport]), so the difference is the cost of
/// copying Arrow vectors into the writer's carriers. With `nullable` the Arrow fields are nullable,
/// which adds a validity per column.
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
public class ArrowImportBenchmark {

    private static final int CHUNK_SIZE = 100_000;
    private static final int CHUNKS = 10;
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName PRICE = ColumnName.of("price");
    private static final ColumnName SYM = ColumnName.of("sym");
    // low-cardinality symbols, as in real trade data, so the writer picks its usual string encodings
    private static final String[] SYMBOLS = {"AAPL", "MSFT", "GOOG", "AMZN", "NVDA", "META", "TSLA", "ORCL"};

    /// Whether the Arrow fields are nullable; the Java arrays always write non-nullable.
    @Param({"false", "true"})
    public boolean nullable;

    private Path file;
    private BufferAllocator allocator;
    private final List<VectorSchemaRoot> batches = new ArrayList<>();
    private final List<Map<ColumnName, Object>> arrays = new ArrayList<>();
    private DType.Struct arrowDtype;
    private DType.Struct javaDtype;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        file = Files.createTempFile("arrow-import-bench", ".vortex");
        allocator = new RootAllocator();
        Schema schema = new Schema(List.of(
                field("id", new ArrowType.Int(64, true)),
                field("price", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                field("sym", ArrowType.Utf8.INSTANCE)));
        arrowDtype = ArrowImport.dtype(schema);
        javaDtype = ArrowImport.dtype(new Schema(List.of(
                Field.notNullable("id", new ArrowType.Int(64, true)),
                Field.notNullable("price", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                Field.notNullable("sym", ArrowType.Utf8.INSTANCE))));
        Random rng = new Random(42L);
        for (int c = 0; c < CHUNKS; c++) {
            long[] id = new long[CHUNK_SIZE];
            double[] price = new double[CHUNK_SIZE];
            byte[][] sym = new byte[CHUNK_SIZE][];
            VectorSchemaRoot root = VectorSchemaRoot.create(schema, allocator);
            root.allocateNew();
            BigIntVector idVector = (BigIntVector) root.getVector(0);
            Float8Vector priceVector = (Float8Vector) root.getVector(1);
            VarCharVector symVector = (VarCharVector) root.getVector(2);
            for (int i = 0; i < CHUNK_SIZE; i++) {
                id[i] = (long) c * CHUNK_SIZE + i;
                price[i] = Math.round(rng.nextDouble() * 100_000) / 100.0;
                sym[i] = SYMBOLS[rng.nextInt(SYMBOLS.length)].getBytes(StandardCharsets.UTF_8);
                idVector.setSafe(i, id[i]);
                priceVector.setSafe(i, price[i]);
                symVector.setSafe(i, sym[i]);
            }
            root.setRowCount(CHUNK_SIZE);
            batches.add(root);
            arrays.add(Map.of(ID, id, PRICE, price, SYM, sym));
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        batches.forEach(VectorSchemaRoot::close);
        allocator.close();
        Files.deleteIfExists(file);
    }

    /// The writer fed plain Java arrays: the floor the import can approach.
    ///
    /// @return the file size
    /// @throws IOException if the write fails
    @Benchmark
    public long javaWrite() throws IOException {
        try (FileChannel ch = open();
             VortexWriter writer = VortexWriter.create(ch, javaDtype, WriteOptions.defaults())) {
            for (Map<ColumnName, Object> chunk : arrays) {
                writer.writeChunk(chunk);
            }
        }
        return Files.size(file);
    }

    /// The same rows imported from Arrow batches.
    ///
    /// @return the file size
    /// @throws IOException if the write fails
    @Benchmark
    public long arrowImport() throws IOException {
        try (FileChannel ch = open();
             VortexWriter writer = VortexWriter.create(ch, arrowDtype, WriteOptions.defaults())) {
            for (VectorSchemaRoot batch : batches) {
                ArrowImport.write(writer, batch);
            }
        }
        return Files.size(file);
    }

    private FileChannel open() throws IOException {
        return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
    }

    private Field field(String name, ArrowType type) {
        return new Field(name, new FieldType(nullable, type, null), null);
    }
}
