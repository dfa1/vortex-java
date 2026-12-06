package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanLimit;
import io.github.dfa1.vortex.reader.ScanOptions;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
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
/// [ArrowOracle] compares the two readers' Arrow streams, struct nulls and field values alike, full,
/// filtered and row-ranged.
class StructValidityInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    // two batches, so the file has several chunks to combine and slice
    private static final int BATCH = 3 * 8192 + 17;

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

    @Test
    void fullScanKeepsEveryStructsOwnNulls() throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all());

        // Then
        assertThat(rows).isEqualTo(2L * BATCH);
    }

    @Test
    void filteredScanKeepsEveryStructsOwnNulls() throws IOException {
        // Given: a cut inside the second chunk, so structs are selected row by row
        long from = BATCH + 4_001L;

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all().withFilter(ScanFilter.gte(
                ColumnName.of("id"), from)));

        // Then
        assertThat(rows).isEqualTo(2L * BATCH - from);
    }

    @Test
    void rowRangeKeepsEveryStructsOwnNulls() throws IOException {
        // Given: a limit inside the first chunk, so structs are sliced
        int limit = 10_003;

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all().withLimit(ScanLimit.of(limit)));

        // Then
        assertThat(rows).isEqualTo(limit);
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
}
