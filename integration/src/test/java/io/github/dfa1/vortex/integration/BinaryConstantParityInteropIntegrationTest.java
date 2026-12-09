package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/// A binary column whose valid rows hold one value (#850): Rust's constant check covers binary as
/// it covers Utf8, a `vortex.constant`, masked by the validity when the column has nulls.
/// vortex-java's constant held Utf8 only, so the column went through the schemes.
class BinaryConstantParityInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 5_000;

    @ParameterizedTest(name = "nullable={0}")
    @ValueSource(booleans = {false, true})
    void aBinaryColumnOfOneValueWritesTheTreeVortexJniWrites(boolean nullable, @TempDir Path tmp) throws IOException {
        // Given: every 7th row null when nullable
        Field field = new Field("b", new FieldType(nullable, ArrowType.Binary.INSTANCE, null), null);
        try (VectorSchemaRoot root = VectorSchemaRoot.create(new Schema(List.of(field)), ALLOCATOR)) {
            root.allocateNew();
            VarBinaryVector b = (VarBinaryVector) root.getVector("b");
            for (int i = 0; i < ROWS; i++) {
                if (nullable && i % 7 == 3) {
                    b.setNull(i);
                } else {
                    b.setSafe(i, new byte[]{1, 2, 0});
                }
            }
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }
}
