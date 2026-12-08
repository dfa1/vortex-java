package io.github.dfa1.vortex.performance;

import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BaseIntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ViewVarCharVector;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryEncoder;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.apache.arrow.vector.util.Text;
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

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/// Exporting string columns to the Arrow type a consumer asks for (#842), over a 1M-row file of a
/// low-cardinality `sym` column (dictionary-encoded by the writer) and a high-cardinality `url`
/// column. Each method scans both columns into Arrow and reads every value's length once.
///
/// - [#views] — the default export, `Utf8View`: the floor.
/// - [#utf8ByCaller] — the default export, then each value copied into a `VarCharVector`: what a
///   consumer that needs `Utf8` (no view support) does without a target export.
/// - [#dictionaryByCaller] — the default export, then `sym` hashed into an Arrow dictionary and
///   encoded: what a consumer that wants a dictionary does without a target export.
/// - [#utf8Target] — `ArrowExport.reader` with a `Utf8` target: offsets and bytes straight from the
///   Vortex buffers.
/// - [#dictionaryTarget] — `ArrowExport.reader` with a dictionary target for `sym`: the codes and
///   values of Vortex's dictionary handed over, nothing hashed.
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
public class ArrowTargetExportBenchmark {

    private static final int ROWS = 1_000_000;
    private static final int CHUNK_SIZE = 100_000;
    private static final ColumnName SYM = ColumnName.of("sym");
    private static final ColumnName URL = ColumnName.of("url");
    private static final String[] SYMBOLS = {"AAPL", "MSFT", "GOOG", "AMZN", "NVDA", "META", "TSLA", "ORCL"};

    private Path dir;
    private Path file;
    private BufferAllocator allocator;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        dir = Files.createTempDirectory("arrow-target-bench");
        file = dir.resolve("strings.vortex");
        writeFixture(file);
        allocator = new RootAllocator();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        allocator.close();
        Files.deleteIfExists(file);
        Files.deleteIfExists(dir);
    }

    /// The default export: both columns as views.
    ///
    /// @return a checksum over all value lengths
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long views() throws IOException {
        long sum = 0L;
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(SYM, URL), allocator)) {
            VectorSchemaRoot root = arrow.getVectorSchemaRoot();
            while (arrow.loadNextBatch()) {
                ViewVarCharVector sym = (ViewVarCharVector) root.getVector(0);
                ViewVarCharVector url = (ViewVarCharVector) root.getVector(1);
                for (int i = 0; i < root.getRowCount(); i++) {
                    sum += sym.getValueLength(i) + url.getValueLength(i);
                }
            }
        }
        return sum;
    }

    /// The default export, then both columns copied into `Utf8` vectors value by value.
    ///
    /// @return a checksum over all value lengths
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long utf8ByCaller() throws IOException {
        long sum = 0L;
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(SYM, URL), allocator)) {
            VectorSchemaRoot root = arrow.getVectorSchemaRoot();
            while (arrow.loadNextBatch()) {
                try (VarCharVector sym = toUtf8((ViewVarCharVector) root.getVector(0));
                     VarCharVector url = toUtf8((ViewVarCharVector) root.getVector(1))) {
                    for (int i = 0; i < root.getRowCount(); i++) {
                        sum += sym.getValueLength(i) + url.getValueLength(i);
                    }
                }
            }
        }
        return sum;
    }

    /// The default export, then `sym` hashed into a dictionary and encoded as its indices.
    ///
    /// @return a checksum over all indices and `url` lengths
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long dictionaryByCaller() throws IOException {
        long sum = 0L;
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(SYM, URL), allocator)) {
            VectorSchemaRoot root = arrow.getVectorSchemaRoot();
            while (arrow.loadNextBatch()) {
                ViewVarCharVector sym = (ViewVarCharVector) root.getVector(0);
                ViewVarCharVector url = (ViewVarCharVector) root.getVector(1);
                try (ViewVarCharVector pool = distinct(sym);
                     BaseIntVector indices = (BaseIntVector) DictionaryEncoder.encode(sym,
                             new Dictionary(pool, encoding()))) {
                    for (int i = 0; i < root.getRowCount(); i++) {
                        sum += indices.getValueAsLong(i) + url.getValueLength(i);
                    }
                }
            }
        }
        return sum;
    }

    /// The target export to `Utf8`.
    ///
    /// @return a checksum over all value lengths
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long utf8Target() throws IOException {
        long sum = 0L;
        Schema target = new Schema(List.of(utf8(SYM), utf8(URL)));
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(SYM, URL), target, allocator)) {
            VectorSchemaRoot root = arrow.getVectorSchemaRoot();
            while (arrow.loadNextBatch()) {
                VarCharVector sym = (VarCharVector) root.getVector(0);
                VarCharVector url = (VarCharVector) root.getVector(1);
                for (int i = 0; i < root.getRowCount(); i++) {
                    sum += sym.getValueLength(i) + url.getValueLength(i);
                }
            }
        }
        return sum;
    }

    /// The target export of `sym` to a dictionary, `url` as views.
    ///
    /// @return a checksum over all indices and `url` lengths
    /// @throws IOException if the file cannot be read
    @Benchmark
    public long dictionaryTarget() throws IOException {
        long sum = 0L;
        Schema target = new Schema(List.of(
                new Field(SYM.value(), new FieldType(false, ArrowType.Utf8View.INSTANCE, encoding()), null),
                new Field(URL.value(), FieldType.notNullable(ArrowType.Utf8View.INSTANCE), null)));
        try (VortexReader reader = VortexReader.open(file);
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(SYM, URL), target, allocator)) {
            VectorSchemaRoot root = arrow.getVectorSchemaRoot();
            while (arrow.loadNextBatch()) {
                BaseIntVector indices = (BaseIntVector) root.getVector(0);
                ViewVarCharVector url = (ViewVarCharVector) root.getVector(1);
                for (int i = 0; i < root.getRowCount(); i++) {
                    sum += indices.getValueAsLong(i) + url.getValueLength(i);
                }
            }
        }
        return sum;
    }

    private static Field utf8(ColumnName column) {
        return new Field(column.value(), FieldType.notNullable(ArrowType.Utf8.INSTANCE), null);
    }

    static DictionaryEncoding encoding() {
        return new DictionaryEncoding(1L, false, new ArrowType.Int(32, true));
    }

    private VarCharVector toUtf8(ViewVarCharVector views) {
        VarCharVector out = new VarCharVector(views.getName(), allocator);
        out.allocateNew(views.getValueCount());
        for (int i = 0; i < views.getValueCount(); i++) {
            if (!views.isNull(i)) {
                out.setSafe(i, views.get(i));
            }
        }
        out.setValueCount(views.getValueCount());
        return out;
    }

    private ViewVarCharVector distinct(ViewVarCharVector values) {
        Map<Text, Integer> seen = new LinkedHashMap<>();
        ViewVarCharVector pool = (ViewVarCharVector) new FieldType(false, ArrowType.Utf8View.INSTANCE, null)
                .createNewSingleVector("sym", allocator, null);
        pool.allocateNew();
        for (int i = 0; i < values.getValueCount(); i++) {
            if (!values.isNull(i)) {
                int row = i;
                seen.computeIfAbsent(values.getObject(i), _ -> {
                    pool.copyFromSafe(row, seen.size(), values);
                    return seen.size();
                });
            }
        }
        pool.setValueCount(seen.size());
        return pool;
    }

    private static void writeFixture(Path file) throws IOException {
        DType.Struct schema = DType.structBuilder()
                .field(SYM, DTypes.UTF8)
                .field(URL, DTypes.UTF8)
                .build();
        Random rng = new Random(42L);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             VortexWriter writer = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            for (int c = 0; c < ROWS / CHUNK_SIZE; c++) {
                String[] sym = new String[CHUNK_SIZE];
                String[] url = new String[CHUNK_SIZE];
                for (int i = 0; i < CHUNK_SIZE; i++) {
                    sym[i] = SYMBOLS[rng.nextInt(SYMBOLS.length)];
                    url[i] = "https://example.com/items/" + Long.toHexString(rng.nextLong()) + "?page=" + rng.nextInt(100);
                }
                writer.writeChunk(Map.of(SYM, sym, URL, url));
            }
        }
    }
}
