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
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanLimit;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.ListViewArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// A nullable struct keeps its own validity on read, as Rust's `StructArray` does (#825). Java pushed
/// the struct's validity into every field and kept none on the struct, so a null struct row could
/// not be told from a present struct whose fields are all null; and a one-field struct decoded to its
/// lone field, so its outer mask could be the struct's or the field's. vortex-jni writes:
///
/// - `s`, a nullable struct of two nullable fields, null every 5th row, and present with both
///   fields null every 7th: the case the old reading got wrong;
/// - `one`, a nullable one-field struct: the shortcut that dropped the struct;
/// - `items`, a list of nullable one-field structs: list elements decode inside one segment, so
///   through the struct encoding, not the struct layout.
///
/// Java's struct nulls and field values must equal vortex-jni's, full, filtered and row-ranged.
class StructValidityInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    // two batches, so the file has several chunks to combine and slice
    private static final int BATCH = 3 * 8192 + 17;
    private static final String NULL_STRUCT = "<null struct>";

    @TempDir
    static Path dir;
    private static Path file;

    static {
        NativeLoader.loadJni();
    }

    @BeforeAll
    static void writeWithJni() throws Exception {
        file = dir.resolve("structs.vortex");
        Field one = new Field("one", FieldType.nullable(ArrowType.Struct.INSTANCE),
                List.of(Field.nullable("x", new ArrowType.Int(32, true))));
        Field element = new Field("item", FieldType.nullable(ArrowType.Struct.INSTANCE),
                List.of(Field.nullable("x", new ArrowType.Int(32, true))));
        Schema schema = new Schema(List.of(
                Field.notNullable("id", new ArrowType.Int(64, true)),
                new Field("s", FieldType.nullable(ArrowType.Struct.INSTANCE), List.of(
                        Field.nullable("a", new ArrowType.Int(64, true)),
                        Field.nullable("b", ArrowType.Utf8.INSTANCE))),
                one,
                new Field("items", FieldType.notNullable(ArrowType.List.INSTANCE), List.of(element))));
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build()) {
            for (int batch = 0; batch < 2; batch++) {
                try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
                    root.allocateNew();
                    for (int i = 0; i < BATCH; i++) {
                        writeRow(root, i, (long) batch * BATCH + i);
                    }
                    root.setRowCount(BATCH);
                    try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                         ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                        Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, arrowSchema);
                        writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
                    }
                }
            }
        }
    }

    private static void writeRow(VectorSchemaRoot root, int i, long row) {
        ((BigIntVector) root.getVector("id")).setSafe(i, row);
        StructVector s = (StructVector) root.getVector("s");
        BigIntVector a = s.getChild("a", BigIntVector.class);
        VarCharVector b = s.getChild("b", VarCharVector.class);
        if (row % 5 == 0) {
            s.setNull(i);
        } else {
            s.setIndexDefined(i);
            if (row % 7 == 0) {
                a.setNull(i);
                b.setNull(i);
            } else {
                a.setSafe(i, row * 3);
                b.setSafe(i, ("b" + row % 11).getBytes(StandardCharsets.UTF_8));
            }
        }
        StructVector one = (StructVector) root.getVector("one");
        IntVector x = one.getChild("x", IntVector.class);
        if (row % 4 == 0) {
            one.setNull(i);
        } else {
            one.setIndexDefined(i);
            if (row % 6 == 0) {
                x.setNull(i);
            } else {
                x.setSafe(i, (int) (row % 1000));
            }
        }
        ListVector items = (ListVector) root.getVector("items");
        StructVector element = (StructVector) items.getDataVector();
        IntVector ex = element.getChild("x", IntVector.class);
        int start = items.startNewValue(i);
        int size = (int) (row % 3);
        for (int k = 0; k < size; k++) {
            int at = start + k;
            if ((row + k) % 4 == 0) {
                element.setNull(at);
            } else {
                element.setIndexDefined(at);
                if ((row + k) % 5 == 0) {
                    ex.setNull(at);
                } else {
                    ex.setSafe(at, (int) (row + k));
                }
            }
        }
        items.endValue(i, size);
    }

    @Test
    void fullScanKeepsEveryStructsOwnNulls() throws IOException {
        // Given
        List<List<Object>> expected = readJni(null);

        // When
        List<List<Object>> result = readJava(ScanOptions.all());

        // Then
        assertThat(result).hasSize(2 * BATCH).isEqualTo(expected);
    }

    @Test
    void filteredScanKeepsEveryStructsOwnNulls() throws IOException {
        // Given: a cut inside the second chunk, so structs are selected row by row
        long from = BATCH + 4_001L;
        List<List<Object>> expected = readJni(Expression.binary(Expression.BinaryOp.GTE,
                Expression.column("id"), Expression.literal(from)));

        // When
        List<List<Object>> result = readJava(ScanOptions.all().withFilter(ScanFilter.gte(ColumnName.of("id"), from)));

        // Then
        assertThat(result).hasSize((int) (2L * BATCH - from)).isEqualTo(expected);
    }

    @Test
    void rowRangeKeepsEveryStructsOwnNulls() throws IOException {
        // Given: a limit inside the first chunk, so structs are sliced; vortex-jni has no
        // limit-only scan, so its full scan is cut
        int limit = 10_003;
        List<List<Object>> expected = readJni(null).subList(0, limit);

        // When
        List<List<Object>> result = readJava(ScanOptions.all().withLimit(ScanLimit.of(limit)));

        // Then
        assertThat(result).isEqualTo(expected);
    }

    /// Each row as `[id, s, one, items]`: a null struct as [#NULL_STRUCT], a present one as the
    /// list of its field values.
    private static List<List<Object>> readJava(ScanOptions options) throws IOException {
        List<List<Object>> rows = new ArrayList<>();
        try (VortexReader reader = VortexReader.open(file);
             var chunks = reader.scan(options)) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next()) {
                    LongArray id = chunk.column(ColumnName.of("id"));
                    StructArray s = chunk.column(ColumnName.of("s"));
                    StructArray one = chunk.column(ColumnName.of("one"));
                    Array items = chunk.column(ColumnName.of("items"));
                    for (int i = 0; i < chunk.rowCount(); i++) {
                        rows.add(Arrays.asList(id.getLong(i), javaStruct(s, i), javaStruct(one, i),
                                javaItems(items, i)));
                    }
                }
            }
        }
        return rows;
    }

    private static Object javaStruct(StructArray struct, long i) {
        if (!struct.isValid(i)) {
            return NULL_STRUCT;
        }
        List<Object> fields = new ArrayList<>();
        for (int f = 0; f < struct.fieldCount(); f++) {
            fields.add(javaValue(struct.field(f), i));
        }
        return fields;
    }

    private static List<Object> javaItems(Array items, long i) {
        long start;
        long end;
        Array elements;
        switch (items) {
            case ListArray list -> {
                start = javaIndex(list.offsets(), i);
                end = javaIndex(list.offsets(), i + 1);
                elements = list.elements();
            }
            case ListViewArray view -> {
                start = javaIndex(view.offsets(), i);
                end = start + javaIndex(view.sizes(), i);
                elements = view.elements();
            }
            default -> throw new IllegalStateException("items decoded to " + items.getClass().getSimpleName());
        }
        StructArray structs = (StructArray) MaskedArray.innerOrSelf(elements);
        List<Object> out = new ArrayList<>();
        for (long e = start; e < end; e++) {
            out.add(javaStruct(structs, e));
        }
        return out;
    }

    private static Object javaValue(Array array, long i) {
        return switch (array) {
            case MaskedArray m -> m.isValid(i) ? javaValue(m.inner(), i) : null;
            case LongArray a -> a.getLong(i);
            case IntArray a -> a.getInt(i);
            case VarBinArray a -> a.getString(i);
            default -> throw new IllegalStateException("unexpected field " + array.getClass().getSimpleName());
        };
    }

    /// An offset or size: Rust narrows them to the smallest unsigned type that holds them.
    private static long javaIndex(Array offsets, long i) {
        return switch (MaskedArray.innerOrSelf(offsets)) {
            case LongArray a -> a.getLong(i);
            case IntArray a -> Integer.toUnsignedLong(a.getInt(i));
            case ShortArray a -> Short.toUnsignedLong(a.getShort(i));
            case ByteArray a -> Byte.toUnsignedLong(a.getByte(i));
            default -> throw new IllegalStateException("offsets of " + offsets.getClass().getSimpleName());
        };
    }

    private static List<List<Object>> readJni(Expression filter) throws IOException {
        var options = dev.vortex.api.ScanOptions.builder();
        if (filter != null) {
            options.filter(filter);
        }
        List<List<Object>> rows = new ArrayList<>();
        Scan scan = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString())
                .scan(JniScans.ordered(options.build()));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    BigIntVector id = (BigIntVector) root.getVector("id");
                    StructVector s = (StructVector) root.getVector("s");
                    StructVector one = (StructVector) root.getVector("one");
                    ListVector items = (ListVector) root.getVector("items");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        rows.add(Arrays.asList(id.get(i), jniStruct(s, i), jniStruct(one, i), jniItems(items, i)));
                    }
                }
            }
        }
        return rows;
    }

    private static Object jniStruct(StructVector struct, int i) {
        if (struct.isNull(i)) {
            return NULL_STRUCT;
        }
        List<Object> fields = new ArrayList<>();
        for (FieldVector child : struct.getChildrenFromFields()) {
            Object value = child.isNull(i) ? null : child.getObject(i);
            if (value instanceof org.apache.arrow.vector.util.Text text) {
                value = text.toString();
            }
            fields.add(value);
        }
        return fields;
    }

    private static List<Object> jniItems(ListVector items, int i) {
        StructVector elements = (StructVector) items.getDataVector();
        List<Object> out = new ArrayList<>();
        for (int e = items.getElementStartIndex(i); e < items.getElementEndIndex(i); e++) {
            out.add(jniStruct(elements, e));
        }
        return out;
    }
}
