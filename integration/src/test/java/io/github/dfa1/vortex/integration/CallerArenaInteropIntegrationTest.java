package io.github.dfa1.vortex.integration;

import dev.vortex.api.DataSource;
import dev.vortex.api.Expression;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Caller-owned arenas (#769, #814): a reader opened on, and a scan decoding into, one shared arena
/// the caller owns. Every segment `Array#materialize` returns must then stay valid after its chunk
/// and the reader close, and from another thread, until the caller closes the arena; then it must
/// throw, never read unmapped memory. An engine builds its own vectors over these segments.
///
/// Whether a column comes back as a view of the file or as a decoded buffer depends on its encoding,
/// so the columns span both: random longs stay plain (a view), a small int bit-packs, decimals take
/// ALP, a few strings take a dictionary, an increasing id takes frame-of-reference. Every value is
/// checked against vortex-jni's read of the same vortex-jni-written file.
class CallerArenaInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName NOISE = ColumnName.of("noise");
    private static final ColumnName SMALL = ColumnName.of("small");
    private static final ColumnName PRICE = ColumnName.of("price");
    private static final ColumnName NAME = ColumnName.of("name");
    private static final int BATCHES = 3;
    private static final int BATCH_ROWS = 30_000;
    private static final String[] NAMES = {"alpha", "beta", "gamma", "delta"};

    static {
        NativeLoader.loadJni();
    }

    /// The segments and strings one scan materialized, column by column, in row order.
    private record Materialized(List<MemorySegment> ids, List<MemorySegment> noise, List<MemorySegment> small,
            List<MemorySegment> prices, List<VarBinArray> names) {
    }

    @Test
    void rustWrites_segmentsOutliveChunksAndReaderOnAnotherThread(@TempDir Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("arena.vortex");
        writeWithJni(file);
        List<List<Object>> expected = readJni(file);

        try (Arena arena = Arena.ofShared(); ExecutorService other = Executors.newSingleThreadExecutor()) {
            // When: opened here, scanned on another thread (#814), read back on this one after
            // every chunk and the reader closed
            VortexReader sut = VortexReader.open(file, arena);
            Materialized result = other.submit(() -> scan(sut, arena)).get();
            sut.close();

            // Then
            assertThat(longs(result.ids())).isEqualTo(expected.get(0));
            assertThat(longs(result.noise())).isEqualTo(expected.get(1));
            assertThat(ints(result.small())).isEqualTo(expected.get(2));
            assertThat(doubles(result.prices())).isEqualTo(expected.get(3));
            assertThat(strings(result.names())).isEqualTo(expected.get(4));
        }
    }

    @Test
    void closedCallerArenaFailsLoudly(@TempDir Path tmp) throws Exception {
        // Given: segments materialized into an arena the caller then closes
        Path file = tmp.resolve("closed.vortex");
        writeWithJni(file);
        Materialized materialized;
        Arena arena = Arena.ofShared();
        try (VortexReader reader = VortexReader.open(file, arena)) {
            materialized = scan(reader, arena);
        }
        arena.close();
        MemorySegment segment = materialized.noise().getFirst();

        // When / Then
        assertThatThrownBy(() -> segment.get(ValueLayout.JAVA_LONG_UNALIGNED, 0))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readerWithoutCallerArenaStaysConfined(@TempDir Path tmp) throws Exception {
        // Given: the default open, unchanged: its own confined arena
        Path file = tmp.resolve("confined.vortex");
        writeWithJni(file);

        try (VortexReader sut = VortexReader.open(file); ExecutorService other = Executors.newSingleThreadExecutor()) {
            // When
            Future<Materialized> result = other.submit(() -> scan(sut, Arena.ofAuto()));

            // Then
            assertThatThrownBy(result::get).hasCauseInstanceOf(WrongThreadException.class);
        }
    }

    // Materializes every column of every chunk into `arena`, closing each chunk right after.
    private static Materialized scan(VortexReader reader, Arena arena) {
        Materialized out = new Materialized(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>());
        try (ScanIterator chunks = reader.scan(ScanOptions.all().withArena(arena))) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next()) {
                    out.ids().add(chunk.column(ID).materialize(arena));
                    out.noise().add(chunk.column(NOISE).materialize(arena));
                    out.small().add(chunk.column(SMALL).materialize(arena));
                    out.prices().add(chunk.column(PRICE).materialize(arena));
                    out.names().add(chunk.column(NAME));
                }
            }
        }
        return out;
    }

    private static List<Object> longs(List<MemorySegment> segments) {
        List<Object> out = new ArrayList<>();
        for (MemorySegment s : segments) {
            for (long i = 0; i < s.byteSize() / Long.BYTES; i++) {
                out.add(s.getAtIndex(ValueLayout.JAVA_LONG_UNALIGNED, i));
            }
        }
        return out;
    }

    private static List<Object> ints(List<MemorySegment> segments) {
        List<Object> out = new ArrayList<>();
        for (MemorySegment s : segments) {
            for (long i = 0; i < s.byteSize() / Integer.BYTES; i++) {
                out.add(s.getAtIndex(ValueLayout.JAVA_INT_UNALIGNED, i));
            }
        }
        return out;
    }

    private static List<Object> doubles(List<MemorySegment> segments) {
        List<Object> out = new ArrayList<>();
        for (MemorySegment s : segments) {
            for (long i = 0; i < s.byteSize() / Double.BYTES; i++) {
                out.add(s.getAtIndex(ValueLayout.JAVA_DOUBLE_UNALIGNED, i));
            }
        }
        return out;
    }

    private static List<Object> strings(List<VarBinArray> arrays) {
        List<Object> out = new ArrayList<>();
        for (VarBinArray a : arrays) {
            for (long i = 0; i < a.length(); i++) {
                out.add(a.getString(i));
            }
        }
        return out;
    }

    private static void writeWithJni(Path file) throws IOException {
        Schema schema = new Schema(List.of(
                Field.notNullable("id", new ArrowType.Int(64, true)),
                Field.notNullable("noise", new ArrowType.Int(64, true)),
                Field.notNullable("small", new ArrowType.Int(32, true)),
                Field.notNullable("price", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                Field.notNullable("name", new ArrowType.Utf8())));
        Random random = new Random(769);
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build()) {
            for (int batch = 0; batch < BATCHES; batch++) {
                try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
                    root.allocateNew();
                    for (int i = 0; i < BATCH_ROWS; i++) {
                        long row = (long) batch * BATCH_ROWS + i;
                        ((BigIntVector) root.getVector("id")).setSafe(i, 1_000_000 + row);
                        ((BigIntVector) root.getVector("noise")).setSafe(i, random.nextLong());
                        ((IntVector) root.getVector("small")).setSafe(i, random.nextInt(1_000));
                        ((Float8Vector) root.getVector("price")).setSafe(i, random.nextInt(100_000) / 100.0);
                        ((VarCharVector) root.getVector("name")).setSafe(i,
                                NAMES[random.nextInt(NAMES.length)].getBytes(StandardCharsets.UTF_8));
                    }
                    root.setRowCount(BATCH_ROWS);
                    try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                         ArrowSchema exported = ArrowSchema.allocateNew(ALLOCATOR)) {
                        Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, exported);
                        writer.writeBatch(array.memoryAddress(), exported.memoryAddress());
                    }
                }
            }
        }
    }

    // Each column's values as vortex-jni reads them, in file order: id, noise, small, price, name.
    private static List<List<Object>> readJni(Path file) throws Exception {
        String[] columns = {"id", "noise", "small", "price", "name"};
        List<List<Object>> out = new ArrayList<>();
        for (int c = 0; c < columns.length; c++) {
            out.add(new ArrayList<>());
        }
        DataSource ds = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString());
        Scan scan = ds.scan(JniScans.ordered(dev.vortex.api.ScanOptions.builder()
                .projection(Expression.select(columns, Expression.root())).build()));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    for (int c = 0; c < columns.length; c++) {
                        FieldVector vec = reader.getVectorSchemaRoot().getVector(columns[c]);
                        for (int i = 0; i < vec.getValueCount(); i++) {
                            Object value = vec.getObject(i);
                            out.get(c).add(value instanceof org.apache.arrow.vector.util.Text t ? t.toString() : value);
                        }
                    }
                }
            }
        }
        return out;
    }
}
