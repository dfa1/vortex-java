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
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.ListViewData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;
import io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.complex.impl.UnionMapWriter;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/// Nested columns are coalesced into Rust's chunks like flat ones (#723): blocks of 8192 rows
/// measured by Rust's exact uncompressed size until they reach 1 MiB. A list is 16 bytes a row plus
/// the elements its valid rows use; a fixed-size list wider than 128 bytes a row is cut into blocks
/// of `ceil(1 MiB / width)` rows instead (`RepartitionWriterOptions::effective_block_len`). Before,
/// every batch became one chunk: 60,000-row chunks where Rust cuts 8192.
@Tag("slow") // about 1 s a case: each writes the column with both writers
class NestedRepartitionInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ColumnName V = ColumnName.of("v");
    // batches that are not a multiple of 8192 rows, so a block spans two of them
    private static final int BATCHES = 4;
    private static final int BATCH_ROWS = 60_000;

    // Both tests check the same pair of files per column, which take most of the class's time to
    // write: each pair is written once and shared. A class's methods run one at a time.
    @TempDir
    static Path filesDir;
    private static final Map<Column, Path[]> FILES = new EnumMap<>(Column.class);

    static {
        NativeLoader.loadJni();
        // Arrow resolves arrow.uuid on export only once UuidType has registered itself
        UuidType.INSTANCE.getClass();
    }

    /// Each column picks a different branch of the size: small rows several blocks share a chunk
    /// with, rows big enough to fill a chunk alone, struct elements, list views, and the narrowed
    /// block of a wide fixed-size list.
    enum Column {
        /// ~26 B a row with a null every 997 rows: five blocks to a chunk, and a validity bitmap
        LIST_OF_INTS,
        /// out-of-line strings: views plus string bytes
        LIST_OF_STRINGS,
        /// Raincloud coig's `conversations`: one block fills a chunk
        LIST_OF_STRUCTS,
        /// map entries, carried as a list view
        MAP,
        /// 16 B a row with a null every 1000 rows: eight blocks to a chunk
        NARROW_FIXED_SIZE_LIST,
        /// 256 B a row: Rust narrows the block to 4096 rows
        WIDE_FIXED_SIZE_LIST,
        /// `vortex.uuid`, a fixed-size list of 16 bytes as storage
        UUID
    }

    @ParameterizedTest
    @EnumSource(Column.class)
    void javaCutsTheChunksJniCuts(Column column) throws Exception {
        // Given — the column as vortex-jni cuts it

        // When — and as the Java writer cuts it (both written once per class, shared)
        Path[] files = files(column);
        Path jniFile = files[0];
        Path javaFile = files[1];

        // Then
        long[] expected = chunkRowCounts(jniFile);
        // a 16-byte row gets 4 chunks of 65,536 rows from 4 batches: compare the cuts, not the count
        long[] batchCuts = new long[BATCHES];
        Arrays.fill(batchCuts, BATCH_ROWS);
        assertThat(expected).as("Rust re-cut the batches").isNotEqualTo(batchCuts);
        assertThat(chunkRowCounts(javaFile)).isEqualTo(expected);
    }

    /// The chunks join rows of two batches into new carriers, rebasing list offsets and slicing
    /// elements: a wrong offset keeps the chunk counts above but moves values between rows. The row
    /// range starts and ends mid-chunk and spans a batch boundary, so vortex-jni slices the joins.
    @ParameterizedTest
    @EnumSource(Column.class)
    void jniReadsTheJavaChunksAsItsOwn(Column column) throws Exception {
        // Given
        Path[] files = files(column);
        Path jniFile = files[0];
        Path javaFile = files[1];

        // When
        List<String> result = readWithJni(javaFile, 0, (long) BATCHES * BATCH_ROWS);
        List<String> slice = readWithJni(javaFile, 50_000, 130_000);

        // Then
        assertThat(result).isEqualTo(readWithJni(jniFile, 0, (long) BATCHES * BATCH_ROWS));
        assertThat(slice).isEqualTo(readWithJni(jniFile, 50_000, 130_000));
    }

    /// `column` written by vortex-jni (`[0]`) and by the Java writer (`[1]`), once per class.
    private static Path[] files(Column column) throws Exception {
        Path[] files = FILES.get(column);
        if (files == null) {
            files = new Path[]{filesDir.resolve(column + "-jni.vortex"), filesDir.resolve(column + "-java.vortex")};
            writeWithJni(files[0], column);
            writeWithJava(files[1], column);
            FILES.put(column, files);
        }
        return files;
    }

    // ── row model, shared by both writers ──────────────────────────────────────

    private static int listLength(Column column, int row) {
        return switch (column) {
            case LIST_OF_INTS -> row % 997 == 3 ? 0 : row % 6;
            case LIST_OF_STRINGS -> row % 4;
            case LIST_OF_STRUCTS -> 1 + row % 3;
            case MAP -> row % 3;
            default -> throw new IllegalArgumentException(column.name());
        };
    }

    private static boolean isNull(Column column, int row) {
        return switch (column) {
            case LIST_OF_INTS -> row % 997 == 3;
            case NARROW_FIXED_SIZE_LIST -> row % 1000 == 1;
            default -> false;
        };
    }

    private static int width(Column column) {
        return column == Column.WIDE_FIXED_SIZE_LIST ? 64 : 4;
    }

    private static String string(int row, int k) {
        return "item-%08d-%d".formatted(row, k);
    }

    private static String question(int row, int k) {
        return "What is the answer to question number %d, part %d?".formatted(row, k);
    }

    private static String answer(int row, int k) {
        return "The answer to question %d, part %d, is %d.".formatted(row, k, row * 31 + k);
    }

    private static UUID uuid(int row) {
        return new UUID(row * 0x9E3779B97F4A7C15L, row);
    }

    // ── vortex-java ─────────────────────────────────────────────────────────

    private static DType javaDtype(Column column) {
        return switch (column) {
            case LIST_OF_INTS -> new DType.List(DTypes.I32, true);
            case LIST_OF_STRINGS -> new DType.List(DTypes.UTF8, false);
            case LIST_OF_STRUCTS -> new DType.List(new DType.Struct(
                    List.of(ColumnName.of("question"), ColumnName.of("answer")),
                    List.of(DTypes.UTF8, DTypes.UTF8), false), false);
            case MAP -> new DType.Map(DTypes.UTF8, DTypes.I64, false, false);
            case NARROW_FIXED_SIZE_LIST -> new DType.FixedSizeList(DTypes.F32, 4, true);
            case WIDE_FIXED_SIZE_LIST -> new DType.FixedSizeList(DTypes.I32, 64, false);
            case UUID -> UuidExtensionEncoder.INSTANCE.dtype(false);
        };
    }

    private static Object javaBatch(Column column, int first, int rows) {
        return switch (column) {
            case LIST_OF_INTS, LIST_OF_STRINGS, LIST_OF_STRUCTS -> javaList(column, first, rows);
            case MAP -> javaMap(first, rows);
            case NARROW_FIXED_SIZE_LIST, WIDE_FIXED_SIZE_LIST -> javaFixedSizeList(column, first, rows);
            case UUID -> {
                List<UUID> uuids = new ArrayList<>(rows);
                for (int i = 0; i < rows; i++) {
                    uuids.add(uuid(first + i));
                }
                yield uuids;
            }
        };
    }

    private static Object javaList(Column column, int first, int rows) {
        long[] offsets = new long[rows + 1];
        for (int i = 0; i < rows; i++) {
            offsets[i + 1] = offsets[i] + listLength(column, first + i);
        }
        int n = (int) offsets[rows];
        Object elements = switch (column) {
            case LIST_OF_INTS -> {
                int[] ints = new int[n];
                for (int i = 0; i < rows; i++) {
                    for (int k = 0; k < listLength(column, first + i); k++) {
                        ints[(int) offsets[i] + k] = (first + i) * 7 + k;
                    }
                }
                yield ints;
            }
            case LIST_OF_STRINGS -> {
                String[] strings = new String[n];
                for (int i = 0; i < rows; i++) {
                    for (int k = 0; k < listLength(column, first + i); k++) {
                        strings[(int) offsets[i] + k] = string(first + i, k);
                    }
                }
                yield strings;
            }
            default -> {
                String[] questions = new String[n];
                String[] answers = new String[n];
                for (int i = 0; i < rows; i++) {
                    for (int k = 0; k < listLength(column, first + i); k++) {
                        questions[(int) offsets[i] + k] = question(first + i, k);
                        answers[(int) offsets[i] + k] = answer(first + i, k);
                    }
                }
                yield new StructData(List.of(questions, answers));
            }
        };
        ListData lists = new ListData(elements, offsets, rows);
        if (column != Column.LIST_OF_INTS) {
            return lists;
        }
        return new NullableData(lists, validity(column, first, rows));
    }

    private static Object javaMap(int first, int rows) {
        int[] offsets = new int[rows];
        int[] sizes = new int[rows];
        int n = 0;
        for (int i = 0; i < rows; i++) {
            offsets[i] = n;
            sizes[i] = listLength(Column.MAP, first + i);
            n += sizes[i];
        }
        String[] keys = new String[n];
        long[] values = new long[n];
        for (int i = 0; i < rows; i++) {
            for (int k = 0; k < sizes[i]; k++) {
                keys[offsets[i] + k] = "k" + k;
                values[offsets[i] + k] = first + i;
            }
        }
        return new ListViewData(new StructData(List.of(keys, values)), offsets, sizes, rows);
    }

    private static Object javaFixedSizeList(Column column, int first, int rows) {
        int width = width(column);
        if (column == Column.WIDE_FIXED_SIZE_LIST) {
            int[] ints = new int[rows * width];
            for (int i = 0; i < ints.length; i++) {
                ints[i] = first * width + i;
            }
            return new FixedSizeListData(ints, rows);
        }
        float[] floats = new float[rows * width];
        for (int i = 0; i < floats.length; i++) {
            floats[i] = first * width + i;
        }
        return new NullableData(new FixedSizeListData(floats, rows), validity(column, first, rows));
    }

    private static boolean[] validity(Column column, int first, int rows) {
        boolean[] valid = new boolean[rows];
        for (int i = 0; i < rows; i++) {
            valid[i] = !isNull(column, first + i);
        }
        return valid;
    }

    private static void writeWithJava(Path path, Column column) throws IOException {
        DType.Struct schema = new DType.Struct(List.of(V), List.of(javaDtype(column)), false);
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = io.github.dfa1.vortex.writer.VortexWriter.create(channel, schema, WriteOptions.defaults())) {
            for (int batch = 0; batch < BATCHES; batch++) {
                writer.writeChunk(Map.of(V, javaBatch(column, batch * BATCH_ROWS, BATCH_ROWS)));
            }
        }
    }

    // ── vortex-jni ──────────────────────────────────────────────────────────

    private static Field arrowField(Column column) {
        Field utf8Item = new Field("item", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null);
        return switch (column) {
            case LIST_OF_INTS -> new Field("v", FieldType.nullable(ArrowType.List.INSTANCE),
                    List.of(new Field("item", FieldType.notNullable(new ArrowType.Int(32, true)), null)));
            case LIST_OF_STRINGS -> new Field("v", FieldType.notNullable(ArrowType.List.INSTANCE), List.of(utf8Item));
            case LIST_OF_STRUCTS -> new Field("v", FieldType.notNullable(ArrowType.List.INSTANCE), List.of(
                    new Field("item", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                            new Field("question", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null),
                            new Field("answer", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null)))));
            case MAP -> new Field("v", FieldType.notNullable(new ArrowType.Map(false)), List.of(
                    new Field(MapVector.DATA_VECTOR_NAME, FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                            new Field("key", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null),
                            new Field("value", FieldType.notNullable(new ArrowType.Int(64, true)), null)))));
            case NARROW_FIXED_SIZE_LIST -> new Field("v", FieldType.nullable(new ArrowType.FixedSizeList(4)),
                    List.of(new Field("item", FieldType.notNullable(new ArrowType.FloatingPoint(
                            org.apache.arrow.vector.types.FloatingPointPrecision.SINGLE)), null)));
            case WIDE_FIXED_SIZE_LIST -> new Field("v", FieldType.notNullable(new ArrowType.FixedSizeList(64)),
                    List.of(new Field("item", FieldType.notNullable(new ArrowType.Int(32, true)), null)));
            case UUID -> new Field("v", FieldType.notNullable(UuidType.INSTANCE), null);
        };
    }

    private static void fillArrow(Column column, VectorSchemaRoot root, int first, int rows) {
        switch (column) {
            case LIST_OF_INTS, LIST_OF_STRINGS, LIST_OF_STRUCTS -> fillArrowList(column, (ListVector) root.getVector("v"),
                    first, rows);
            case MAP -> fillArrowMap((MapVector) root.getVector("v"), first, rows);
            case NARROW_FIXED_SIZE_LIST, WIDE_FIXED_SIZE_LIST -> fillArrowFixedSizeList(column,
                    (FixedSizeListVector) root.getVector("v"), first, rows);
            case UUID -> {
                UuidVector v = (UuidVector) root.getVector("v");
                v.allocateNew(rows);
                for (int i = 0; i < rows; i++) {
                    v.setSafe(i, uuid(first + i));
                }
                v.setValueCount(rows);
            }
        }
    }

    private static void fillArrowList(Column column, ListVector lists, int first, int rows) {
        lists.allocateNew();
        int items = 0;
        for (int i = 0; i < rows; i++) {
            int row = first + i;
            if (isNull(column, row)) {
                lists.setNull(i);
                continue;
            }
            int start = lists.startNewValue(i);
            int length = listLength(column, row);
            for (int k = 0; k < length; k++) {
                switch (lists.getDataVector()) {
                    case IntVector ints -> ints.setSafe(start + k, row * 7 + k);
                    case VarCharVector strings -> strings.setSafe(start + k, utf8(string(row, k)));
                    case StructVector struct -> {
                        ((VarCharVector) struct.getChild("question")).setSafe(start + k, utf8(question(row, k)));
                        ((VarCharVector) struct.getChild("answer")).setSafe(start + k, utf8(answer(row, k)));
                        struct.setIndexDefined(start + k);
                    }
                    default -> throw new IllegalStateException(lists.getDataVector().getClass().getName());
                }
            }
            items += length;
            lists.endValue(i, length);
        }
        if (lists.getDataVector() instanceof StructVector struct) {
            struct.getChild("question").setValueCount(items);
            struct.getChild("answer").setValueCount(items);
        }
        lists.getDataVector().setValueCount(items);
        lists.setValueCount(rows);
    }

    private static void fillArrowMap(MapVector map, int first, int rows) {
        UnionMapWriter writer = map.getWriter();
        writer.allocate();
        for (int i = 0; i < rows; i++) {
            writer.setPosition(i);
            writer.startMap();
            for (int k = 0; k < listLength(Column.MAP, first + i); k++) {
                writer.startEntry();
                writer.key().varChar().writeVarChar("k" + k);
                writer.value().bigInt().writeBigInt(first + i);
                writer.endEntry();
            }
            writer.endMap();
        }
        writer.setValueCount(rows);
    }

    private static void fillArrowFixedSizeList(Column column, FixedSizeListVector lists, int first, int rows) {
        int width = width(column);
        lists.allocateNew();
        for (int i = 0; i < rows; i++) {
            if (isNull(column, first + i)) {
                lists.setNull(i);
            } else {
                lists.setNotNull(i);
            }
        }
        switch (lists.getDataVector()) {
            case IntVector ints -> {
                for (int i = 0; i < rows * width; i++) {
                    ints.setSafe(i, first * width + i);
                }
            }
            case Float4Vector floats -> {
                for (int i = 0; i < rows * width; i++) {
                    floats.setSafe(i, first * width + i);
                }
            }
            default -> throw new IllegalStateException(lists.getDataVector().getClass().getName());
        }
        lists.getDataVector().setValueCount(rows * width);
        lists.setValueCount(rows);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void writeWithJni(Path path, Column column) throws Exception {
        Schema schema = new Schema(List.of(arrowField(column)));
        try (VortexWriter writer = VortexWriter.builder(SESSION, path.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build()) {
            for (int batch = 0; batch < BATCHES; batch++) {
                try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
                    fillArrow(column, root, batch * BATCH_ROWS, BATCH_ROWS);
                    root.setRowCount(BATCH_ROWS);
                    try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                         ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                        Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, arrowSchema);
                        writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
                    }
                }
            }
        }
    }

    // each row as Arrow prints it: lists, maps, structs and UUIDs all compare by value this way
    private static List<String> readWithJni(Path file, long begin, long end) throws IOException {
        var options = dev.vortex.api.ScanOptions.builder()
                .projection(Expression.select(new String[]{"v"}, Expression.root()))
                .rowRangeBegin(begin)
                .rowRangeEnd(end)
                .build();
        List<String> rows = new ArrayList<>();
        Scan scan = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString()).scan(JniScans.ordered(options));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    FieldVector vector = root.getVector("v");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        rows.add(String.valueOf(vector.getObject(i)));
                    }
                }
            }
        }
        // vortex-jni returns partitions in no fixed order; each row's values derive from its row
        // number, so a value moved to another row still changes the sorted rows
        rows.sort(null);
        return rows;
    }

    private static long[] chunkRowCounts(Path file) throws IOException {
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator scan = reader.scan(ScanOptions.all())) {
            return scan.chunkRowCounts();
        }
    }
}
