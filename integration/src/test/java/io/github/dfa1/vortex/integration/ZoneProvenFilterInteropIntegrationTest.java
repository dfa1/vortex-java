package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// A filtered scan skips the row test of a predicate its zone statistics prove true for every row
/// of a chunk; Rust uses the same statistics only to skip zones, and tests every remaining row.
/// Both must keep exactly the same rows on a vortex-jni-written file, which [ArrowOracle] compares
/// as two Arrow streams. The cases are the ones a wrong proof would get wrong: a range covering some
/// zones whole and cutting others, a nullable column whose bounds hold but whose nulls must still be
/// dropped, and a float column whose NaN rows sit above every bound.
class ZoneProvenFilterInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ColumnName TS = ColumnName.of("ts");
    private static final ColumnName V = ColumnName.of("v");
    private static final ColumnName X = ColumnName.of("x");
    private static final int ROWS = 100_000;

    static {
        NativeLoader.loadJni();
    }

    static Stream<Arguments> filters() {
        return Stream.of(
                Arguments.of("ts range over many zones",
                        ScanFilter.gte(TS, 10_000L).and(ScanFilter.lt(TS, 90_000L))),
                Arguments.of("nullable column inside its bounds",
                        ScanFilter.gte(V, 0L)),
                Arguments.of("float column with NaN rows",
                        ScanFilter.lt(X, 1e18)),
                Arguments.of("float column with NaN rows, lower bound",
                        ScanFilter.gte(X, 0.0)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("filters")
    void rustWrites_javaAndJniFilterTheSameRows(String name, ScanFilter filter, @TempDir Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("zones.vortex");
        writeWithJni(file);

        // When
        // Then: the same rows out of both readers, only ts projected — the filter is the subject
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.columns(TS).withFilter(filter));
        assertThat(rows).as("the filter keeps some row").isPositive();
    }

    // ts: the row number, sorted, so a range proves whole zones. v: the row number, null on every
    // seventh row of the second half only. x: the row number as a double, NaN on every eleventh row
    // of the first quarter.
    private static void writeWithJni(Path file) throws IOException {
        Schema schema = new Schema(List.of(
                Field.notNullable("ts", new ArrowType.Int(64, true)),
                new Field("v", FieldType.nullable(new ArrowType.Int(64, true)), null),
                Field.notNullable("x", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE))));
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build();
             VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            BigIntVector ts = (BigIntVector) root.getVector("ts");
            BigIntVector v = (BigIntVector) root.getVector("v");
            Float8Vector x = (Float8Vector) root.getVector("x");
            root.allocateNew();
            for (int i = 0; i < ROWS; i++) {
                ts.setSafe(i, i);
                if (i >= ROWS / 2 && i % 7 == 0) {
                    v.setNull(i);
                } else {
                    v.setSafe(i, i);
                }
                x.setSafe(i, i < ROWS / 4 && i % 11 == 0 ? Double.NaN : i);
            }
            root.setRowCount(ROWS);
            try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                 ArrowSchema exported = ArrowSchema.allocateNew(ALLOCATOR)) {
                Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, exported);
                writer.writeBatch(array.memoryAddress(), exported.memoryAddress());
            }
        }
    }
}
