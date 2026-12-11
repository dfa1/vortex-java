package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust 0.96's `FixedSizeListSparseScheme`: a nullable fixed-size list with nulls competes on a
/// sample between the dense list (its elements and validity) and a `vortex.sparse` of its valid rows
/// with a null fill. vortex-java always wrote the dense list, and a nullable uuid's storage a
/// `vortex.masked`, where vortex-jni writes a sparse array for a mostly-null column.
class FixedSizeListSparseParityInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 20_000;

    /// How many rows are valid: sparse wins on the mostly-null ones, dense on the rest. The rarest
    /// one leaves the sample with no valid row, so sparse wins on its estimate from the validity.
    enum Density {
        HALF(0.5),
        TENTH(0.1),
        ONE_PERCENT(0.01),
        RARE(0.0002);

        private final double valid;

        Density(double valid) {
            this.valid = valid;
        }
    }

    @ParameterizedTest
    @EnumSource(Density.class)
    void aNullableUuidColumnWithNullsWritesTheDataTreeVortexJniWrites(Density density, @TempDir Path tmp)
            throws IOException {
        // Given — random uuids, so only dropping the null rows saves bytes
        Schema schema = new Schema(List.of(Field.nullable("u", UuidType.INSTANCE)));
        Random random = new Random(42);
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            UuidVector u = (UuidVector) root.getVector("u");
            for (int i = 0; i < ROWS; i++) {
                if (random.nextDouble() < density.valid) {
                    u.setSafe(i, new UUID(random.nextLong(), random.nextLong()));
                } else {
                    u.setNull(i);
                }
            }
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then — the zone table lacks the uuid min and max Rust writes, so only the data flat
            WriteParityOracle.assertSameData(result);
            assertThat(dataFlat(result.java())).isEqualTo(dataFlat(result.jni()));
            ArrowOracle.assertSameRead(result.java(), ScanOptions.all().withRowRange(ScanRowRange.of(9_001, 13_007)));
        }
    }

    /// Wide ints compress to nothing, so dropping the null rows wins even at half; narrow ones bit-pack
    /// well enough that the dense list wins until the nulls dominate.
    @ParameterizedTest
    @CsvSource({"HALF, 0", "TENTH, 0", "ONE_PERCENT, 0", "RARE, 0", "HALF, 8", "TENTH, 8", "ONE_PERCENT, 8"})
    void aNullableListOfIntsWithNullsWritesTheTreeVortexJniWrites(Density density, int bound, @TempDir Path tmp)
            throws IOException {
        // Given — four ints per row, of the whole range when bound is 0
        Field element = Field.notNullable("item", new ArrowType.Int(32, true));
        Field field = new Field("v", FieldType.nullable(new ArrowType.FixedSizeList(4)), List.of(element));
        Random random = new Random(7);
        try (VectorSchemaRoot root = VectorSchemaRoot.create(new Schema(List.of(field)), ALLOCATOR)) {
            root.allocateNew();
            FixedSizeListVector v = (FixedSizeListVector) root.getVector("v");
            IntVector items = (IntVector) v.getDataVector();
            for (int i = 0; i < ROWS; i++) {
                boolean valid = random.nextDouble() < density.valid;
                if (valid) {
                    v.setNotNull(i);
                } else {
                    v.setNull(i);
                }
                for (int j = 0; j < 4; j++) {
                    items.setSafe(i * 4 + j, valid ? nextInt(random, bound) : 0);
                }
            }
            items.setValueCount(ROWS * 4);
            v.setValueCount(ROWS);
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
            // a row range slices the sparse list, which a full scan never does
            ArrowOracle.assertSameRead(result.java(), ScanOptions.all().withRowRange(ScanRowRange.of(9_001, 13_007)));
        }
    }

    private static int nextInt(Random random, int bound) {
        return bound == 0 ? random.nextInt() : random.nextInt(bound);
    }

    /// The column's data flat: its encoding tree up to the zone table's flat.
    private static List<String> dataFlat(Path file) throws IOException {
        List<String> tree = EncodingTrees.of(file);
        int first = tree.indexOf("    vortex.flat");
        int zones = tree.subList(first + 1, tree.size()).indexOf("    vortex.flat") + first + 1;
        assertThat(zones).as("a zone table flat after the data flat").isGreaterThan(first + 1);
        return tree.subList(first, zones);
    }
}
