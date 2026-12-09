package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntToLongFunction;

import static org.assertj.core.api.Assertions.assertThat;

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

    /// uuid columns around #862's constant: one value, non-null or nullable with no nulls; and a
    /// constant first batch that a second batch breaks, so the held run is replayed. That one is
    /// checked for its data and its data flat's tree only: its zone table lacks the uuid min and max
    /// Rust writes, another divergence than #862's. Its storage list compresses its bytes as Rust
    /// does since #855.
    enum UuidColumn {
        CONSTANT(false, false),
        CONSTANT_NULLABLE(true, false),
        CONSTANT_THEN_DIFFERENT(false, true);

        private final boolean nullable;
        private final boolean breaks;

        UuidColumn(boolean nullable, boolean breaks) {
            this.nullable = nullable;
            this.breaks = breaks;
        }
    }

    /// #862: a uuid chunk of one value is one flat `vortex.constant`, as Rust's `ConstantStrategy`
    /// writes a chunk whose all-valid fixed-size-list storage is constant. vortex-java built no
    /// scalar for a fixed-size list and wrote the zoned list.
    @ParameterizedTest
    @EnumSource(UuidColumn.class)
    void aUuidColumnWritesTheTreeVortexJniWrites(UuidColumn column, @TempDir Path tmp) throws IOException {
        // Given
        Field field = column.nullable ? Field.nullable("u", UuidType.INSTANCE) : Field.notNullable("u", UuidType.INSTANCE);
        Schema schema = new Schema(List.of(field));
        UUID one = new UUID(0x0123_4567_89ab_cdefL, 0xfedc_ba98_7654_3210L);
        List<VectorSchemaRoot> batches = new ArrayList<>();
        try {
            for (int b = 0; b < (column.breaks ? 2 : 1); b++) {
                VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR);
                batches.add(root);
                root.allocateNew();
                UuidVector u = (UuidVector) root.getVector("u");
                for (int i = 0; i < ROWS; i++) {
                    u.setSafe(i, b == 0 ? one : new UUID(i, ~i));
                }
                root.setRowCount(ROWS);
            }

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, batches, WriteOptions.defaults());

            // Then
            if (column.breaks) {
                WriteParityOracle.assertSameData(result);
                assertThat(dataFlat(result.java())).isEqualTo(dataFlat(result.jni()));
            } else {
                WriteParityOracle.assertSameWrite(result);
            }
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    /// The column's data flat: its encoding tree up to the zone table's flat.
    private static List<String> dataFlat(Path file) throws IOException {
        List<String> tree = EncodingTrees.of(file);
        int first = tree.indexOf("    vortex.flat");
        int zones = tree.subList(first + 1, tree.size()).indexOf("    vortex.flat") + first + 1;
        return tree.subList(first, zones);
    }

    /// An all-null uuid or json chunk is a null `vortex.constant`. vortex-java decoded it as a
    /// `NullArray`, which the Arrow export cannot take as a uuid or json vector; Rust decodes the
    /// storage, all invalid.
    @ParameterizedTest
    @ValueSource(strings = {"uuid", "json"})
    void anAllNullExtensionColumnReadsAsVortexJniReadsIt(String extension, @TempDir Path tmp) throws IOException {
        // Given
        Field field = extension.equals("uuid")
                ? Field.nullable("e", UuidType.INSTANCE)
                : new Field("e", new FieldType(true, ArrowType.Utf8.INSTANCE, null,
                        Map.of("ARROW:extension:name", "arrow.json")), null);
        try (VectorSchemaRoot root = VectorSchemaRoot.create(new Schema(List.of(field)), ALLOCATOR)) {
            root.allocateNew();
            FieldVector vector = root.getVector("e");
            for (int i = 0; i < ROWS; i++) {
                vector.setNull(i);
            }
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }
}
