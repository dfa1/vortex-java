package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.IntToLongFunction;

/// An extension's storage cascades at the write's depth (#861): Rust compresses it from a fresh
/// root (`compress_extension_storage`), where vortex-java lost a level to the `vortex.ext` wrapper,
/// so the depth it may cascade to differed from vortex-jni's. At the default depth every shape here
/// writes vortex-jni's tree; the lost level showed at a shallower `WriteOptions` cascade depth
/// (`CascadingCompressorTest`), which vortex-jni has no knob for.
class ExtensionStorageParityInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 5_000;
    private static final long BASE = 1_700_000_000_000_000L;

    /// Storage shapes whose encodings cascade: a constant behind nulls, a few or a couple hundred
    /// distinct values (a dictionary whose codes and values cascade again), slowly rising values
    /// and runs.
    enum Shape {
        CONSTANT(i -> BASE),
        FEW_DISTINCT(i -> BASE + (i * 7919L % 13) * 3_600_000_000L),
        RISING(i -> BASE + i * 1_000L + (i * 31L % 17)),
        DICT_WIDE(i -> BASE + (i * 7919L % 200) * 1_000_003L),
        RUNS(i -> BASE + (i / 100) * 60_000_000L + (i / 100 % 3));

        private final IntToLongFunction value;

        Shape(IntToLongFunction value) {
            this.value = value;
        }
    }

    @ParameterizedTest
    @EnumSource(Shape.class)
    void aNullableTimestampWritesTheTreeVortexJniWrites(Shape shape, @TempDir Path tmp) throws IOException {
        // Given: every 10th row null
        Schema schema = new Schema(List.of(
                Field.nullable("ts", new ArrowType.Timestamp(TimeUnit.MICROSECOND, "UTC")),
                Field.nullable("d", new ArrowType.Date(DateUnit.DAY))));
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            TimeStampMicroTZVector ts = (TimeStampMicroTZVector) root.getVector("ts");
            DateDayVector d = (DateDayVector) root.getVector("d");
            for (int i = 0; i < ROWS; i++) {
                if (i % 10 == 0) {
                    ts.setNull(i);
                    d.setNull(i);
                } else {
                    long micros = shape.value.applyAsLong(i);
                    ts.setSafe(i, micros);
                    d.setSafe(i, (int) (micros / 86_400_000_000L));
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
