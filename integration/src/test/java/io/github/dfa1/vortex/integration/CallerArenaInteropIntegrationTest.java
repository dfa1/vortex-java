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
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.NullableData;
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
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    private static final ColumnName N = ColumnName.of("n");
    private static final ColumnName S = ColumnName.of("s");
    private static final ColumnName WIDE = ColumnName.of("wide");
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
        MemorySegment view = materialized.noise().getFirst();
        MemorySegment decoded = materialized.small().getFirst();

        // When / Then: a view of the file and a buffer the scan decoded both die with the arena
        assertThatThrownBy(() -> view.get(ValueLayout.JAVA_LONG_UNALIGNED, 0))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> decoded.get(ValueLayout.JAVA_INT_UNALIGNED, 0))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readerWithoutCallerArenaStaysConfined(@TempDir Path tmp) throws Exception {
        // Given: the default open and scan, unchanged: the reader's own confined arena
        Path file = tmp.resolve("confined.vortex");
        writeWithJni(file);

        try (VortexReader sut = VortexReader.open(file); ExecutorService other = Executors.newSingleThreadExecutor()) {
            // When
            Future<Materialized> result = other.submit(() -> scan(sut, ScanOptions.all(), Arena.ofAuto()));

            // Then
            assertThatThrownBy(result::get).hasCauseInstanceOf(WrongThreadException.class);
        }
    }

    @Test
    void decodeChunkIntoCallerArenaOutlivesTheChunk(@TempDir Path tmp) throws Exception {
        // Given: random access by chunk index, the path an engine reading splits by index takes
        Path file = tmp.resolve("by-index.vortex");
        writeWithJni(file);
        List<List<Object>> expected = readJni(file);

        try (Arena arena = Arena.ofShared(); VortexReader sut = VortexReader.open(file, arena)) {
            MemorySegment result;
            try (Chunk chunk = sut.decodeChunk(0, List.of(SMALL), arena)) {
                result = chunk.column(SMALL).materialize(arena);
            }

            // When / Then: read after the chunk closed, on another thread
            try (ExecutorService other = Executors.newSingleThreadExecutor()) {
                List<Object> values = other.submit(() -> ints(List.of(result))).get();
                assertThat(values).isEqualTo(expected.get(2).subList(0, values.size()));
            }
        }
    }

    /// The vortex-jni file above never reaches the shared-flat path: a column chunk spanning
    /// several scan windows, decoded once and sliced without a copy, which the scan used to free as
    /// it moved past. A vortex-java file with nullable strings beside wide numbers chunks its
    /// columns differently and does; a filter adds the filtered-scan copies and nulls add validity.
    @Test
    void sharedFlatsNullsAndFilteredRowsOutliveChunksAndReader(@TempDir Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("flats.vortex");
        Written written = writeWithJava(file);
        long from = 20_000;
        long to = 130_000;
        List<MemorySegment> ids = new ArrayList<>();
        List<MemorySegment> values = new ArrayList<>();
        List<MemorySegment> validity = new ArrayList<>();
        List<MemorySegment> wide = new ArrayList<>();

        try (Arena arena = Arena.ofShared(); ExecutorService other = Executors.newSingleThreadExecutor()) {
            VortexReader sut = VortexReader.open(file, arena);
            ScanOptions options = ScanOptions.all().withArena(arena)
                    .withFilter(ScanFilter.gte(ID, from).and(ScanFilter.lt(ID, to)));

            // When: scanned on another thread, every chunk and the reader closed before reading back
            other.submit(() -> {
                try (ScanIterator chunks = sut.scan(options)) {
                    while (chunks.hasNext()) {
                        try (Chunk chunk = chunks.next()) {
                            ids.add(chunk.column(ID).materialize(arena));
                            Array n = chunk.column(N);
                            values.add(n.materialize(arena));
                            MemorySegment bits = null;
                            if (n instanceof MaskedArray m && m.validity() != null) {
                                bits = m.validity().materialize(arena);
                            }
                            validity.add(bits);
                            wide.add(chunk.column(WIDE).materialize(arena));
                        }
                    }
                }
                return null;
            }).get();
            sut.close();

            // Then
            long rows = 0;
            for (int c = 0; c < ids.size(); c++) {
                for (long i = 0; i < ids.get(c).byteSize() / Long.BYTES; i++, rows++) {
                    int row = (int) ids.get(c).getAtIndex(ValueLayout.JAVA_LONG_UNALIGNED, i);
                    boolean valid = validity.get(c) == null
                            || (validity.get(c).get(ValueLayout.JAVA_BYTE, i >>> 3) >> (i & 7) & 1) != 0;
                    assertThat(valid).as("row %d valid", row).isEqualTo(written.valid()[row]);
                    if (valid) {
                        assertThat(values.get(c).getAtIndex(ValueLayout.JAVA_INT_UNALIGNED, i)).as("row %d", row)
                                .isEqualTo(written.ints()[row]);
                    }
                    assertThat(wide.get(c).getAtIndex(ValueLayout.JAVA_LONG_UNALIGNED, i)).as("row %d wide", row)
                            .isEqualTo(written.wide()[row]);
                }
            }
            assertThat(rows).isEqualTo(to - from);
        }
    }

    // Materializes every column of every chunk into `arena`, closing each chunk right after.
    private static Materialized scan(VortexReader reader, Arena arena) {
        return scan(reader, ScanOptions.all().withArena(arena), arena);
    }

    private static Materialized scan(VortexReader reader, ScanOptions options, Arena arena) {
        Materialized out = new Materialized(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>());
        try (ScanIterator chunks = reader.scan(options)) {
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

    /// What [#writeWithJava(Path)] wrote, row by row.
    private record Written(int[] ints, boolean[] valid, long[] wide) {
    }

    // 3 x 50k rows: id (the row number), n (a nullable small int, 1 in 10 null), s (nullable
    // strings, which chunk on their own boundaries) and wide (random longs)
    private static Written writeWithJava(Path file) throws IOException {
        int batch = 50_000;
        int rows = 3 * batch;
        Random random = new Random(1);
        int[] ints = new int[rows];
        boolean[] valid = new boolean[rows];
        String[] strings = new String[rows];
        boolean[] stringValid = new boolean[rows];
        long[] wide = new long[rows];
        long[] ids = new long[rows];
        for (int i = 0; i < rows; i++) {
            ids[i] = i;
            ints[i] = random.nextInt(1_000);
            valid[i] = random.nextInt(10) != 0;
            strings[i] = "https://example.com/item/" + random.nextInt(100_000) + "/x";
            stringValid[i] = random.nextInt(7) != 0;
            wide[i] = random.nextLong();
        }
        DType.Struct schema = new DType.Struct(List.of(ID, N, S, WIDE),
                List.of(DTypes.I64, DTypes.I32.asNullable(), DTypes.UTF8.asNullable(), DTypes.I64), false);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             io.github.dfa1.vortex.writer.VortexWriter writer =
                     io.github.dfa1.vortex.writer.VortexWriter.create(channel, schema, WriteOptions.defaults())) {
            for (int from = 0; from < rows; from += batch) {
                int end = from + batch;
                Map<ColumnName, Object> chunk = new LinkedHashMap<>();
                chunk.put(ID, Arrays.copyOfRange(ids, from, end));
                chunk.put(N, new NullableData(Arrays.copyOfRange(ints, from, end), Arrays.copyOfRange(valid, from, end)));
                chunk.put(S, new NullableData(Arrays.copyOfRange(strings, from, end),
                        Arrays.copyOfRange(stringValid, from, end)));
                chunk.put(WIDE, Arrays.copyOfRange(wide, from, end));
                writer.writeChunk(chunk);
            }
        }
        return new Written(ints, valid, wide);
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
