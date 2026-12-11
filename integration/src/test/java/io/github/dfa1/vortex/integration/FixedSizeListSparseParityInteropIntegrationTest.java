package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust 0.96's `FixedSizeListSparseScheme`: a nullable fixed-size list with nulls competes on a
/// sample between the dense list (its elements and validity) and a `vortex.sparse` of its valid rows
/// with a null fill. vortex-java always wrote the dense list, and a nullable uuid's storage a
/// `vortex.masked`, where vortex-jni writes a sparse array for a mostly-null column.
@Tag("slow")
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
    void aNullableUuidColumnWithNullsWritesTheTreeVortexJniWrites(Density density, @TempDir Path tmp)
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

            // Then — the zone table included: each zone's uuid min and max, compared byte by byte
            WriteParityOracle.assertSameWrite(result);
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

    /// A plain list of bytes gets the zone min and max a uuid does: Rust compares a fixed-size list
    /// of non-null `u8` byte by byte, where vortex-java recorded only the null count.
    @ParameterizedTest
    @EnumSource(value = Density.class, names = {"HALF", "ONE_PERCENT"})
    void aNullableListOfBytesWritesTheZoneTableVortexJniWrites(Density density, @TempDir Path tmp)
            throws IOException {
        // Given — eight random bytes per row
        Random random = new Random(9);
        try (VectorSchemaRoot root = VectorSchemaRoot.create(new Schema(List.of(ByteListVectors.field("b", 8))),
                ALLOCATOR)) {
            root.allocateNew();
            ByteListVectors.fill((FixedSizeListVector) root.getVector("b"), ROWS,
                    i -> random.nextDouble() >= density.valid, random);
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    /// A nullable uuid declared over a non-nullable storage list: Rust's extension is as nullable
    /// as its storage, so the storage is compressed and written as nullable. It went to the sparse or
    /// dense list under the non-nullable dtype, and the file declared a non-nullable column.
    @ParameterizedTest
    @EnumSource(value = Density.class, names = {"HALF", "ONE_PERCENT"})
    void aNullableUuidOverANonNullableStorageReadsBackWithItsNulls(Density density, @TempDir Path tmp)
            throws IOException {
        // Given
        DType.Extension dtype = new DType.Extension(ExtensionId.VORTEX_UUID,
                new DType.FixedSizeList(DTypes.U8, 16, false), OpaqueMetadata.EMPTY, true);
        Random random = new Random(3);
        List<UUID> values = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            values.add(random.nextDouble() < density.valid ? new UUID(random.nextLong(), random.nextLong()) : null);
        }
        ColumnName u = ColumnName.of("u");
        Path file = tmp.resolve("java.vortex");

        // When
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             VortexWriter writer = VortexWriter.create(
                     channel, new DType.Struct(List.of(u), List.of(dtype), false), WriteOptions.defaults())) {
            writer.writeChunk(Map.of(u, UuidExtensionEncoder.INSTANCE.encodeAll(dtype, values)));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file)) {
            assertThat(((DType.Struct) reader.dtype()).fieldTypes().getFirst().nullable()).isTrue();
        }
        ArrowOracle.assertSameRead(file, ScanOptions.all());
    }

    private static int nextInt(Random random, int bound) {
        return bound == 0 ? random.nextInt() : random.nextInt(bound);
    }
}
