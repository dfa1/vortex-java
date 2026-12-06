package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.writer.WriteOptions;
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
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/// The node stats of patched columns against what vortex-jni writes for the same rows (#821). Rust
/// stores a bit-packed array's patch indices in a type picked by the array's length (U16 for 20,000
/// rows), then narrows them to the smallest type that holds the largest index, which computes their
/// min, max and null count. The indices keep those stats only when the type does not change; ALP's
/// patch indices carry none.
class BitpackedPatchStatsInteropIntegrationTest {

    static {
        NativeLoader.loadJni();
    }

    @ParameterizedTest(name = "outliers in the first {0} rows")
    @ValueSource(ints = {20_000, 250})
    void javaWritesThePatchStatsJniWrites(int outlierRows, @TempDir Path tmp) throws Exception {
        // Given — small integers with an outlier every 97th row of the first outlierRows, bit-packed with
        // patches, and floats with an outlier every 100th row, ALP with patches, through both writers.
        // Outliers throughout leave the largest index above 255, so the indices stay U16 and keep their
        // stats; outliers in the first 250 rows narrow them to U8, a new array without stats
        BufferAllocator alloc = ArrowAllocation.rootAllocator();
        int n = 20_000;
        Random r = new Random(3);
        long[] ints = new long[n];
        double[] alp = new double[n];
        for (int i = 0; i < n; i++) {
            ints[i] = i < outlierRows && i % 97 == 0 ? 1_000_000_000L + r.nextInt(1000) : r.nextInt(100);
            alp[i] = i % 100 == 0 ? r.nextDouble() * 1e9 : i * 0.01;
        }
        Schema arrow = new Schema(List.of(Field.notNullable("ints", new ArrowType.Int(64, true)),
                Field.notNullable("alp", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE))));
        Path jni = tmp.resolve("jni.vortex");
        try (VortexWriter w = VortexWriter.builder(Session.create(), jni.toAbsolutePath().toUri().toString(), arrow, alloc).build();
             VectorSchemaRoot root = VectorSchemaRoot.create(arrow, alloc)) {
            root.allocateNew();
            for (int i = 0; i < n; i++) {
                ((BigIntVector) root.getVector("ints")).setSafe(i, ints[i]);
                ((Float8Vector) root.getVector("alp")).setSafe(i, alp[i]);
            }
            root.setRowCount(n);
            try (ArrowArray a = ArrowArray.allocateNew(alloc); ArrowSchema s = ArrowSchema.allocateNew(alloc)) {
                Data.exportVectorSchemaRoot(alloc, root, null, a, s);
                w.writeBatch(a.memoryAddress(), s.memoryAddress());
            }
        }
        Path java = tmp.resolve("java.vortex");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("ints"), ColumnName.of("alp")), List.of(DTypes.I64, DTypes.F64), false);
        try (FileChannel ch = FileChannel.open(java, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = io.github.dfa1.vortex.writer.VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            Map<ColumnName, Object> chunk = new LinkedHashMap<>();
            chunk.put(ColumnName.of("ints"), ints);
            chunk.put(ColumnName.of("alp"), alp);
            w.writeChunk(chunk);
        }
        List<String> expected = EncodingTrees.withStats(jni);

        // When
        List<String> result = EncodingTrees.withStats(java);

        // Then
        assertThat(result).isEqualTo(expected);
    }
}
