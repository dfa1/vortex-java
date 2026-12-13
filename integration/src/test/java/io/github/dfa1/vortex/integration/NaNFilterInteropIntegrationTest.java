package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust's filters order floats by `f64::total_cmp`: a `NaN` with the sign bit set is below `-inf`, one
/// without it above `+inf`, and two `NaN`s are equal only when their bits are. Java's
/// `Double.compare` folds every `NaN` into one above `+inf`, so `x < 0.5` dropped a `-NaN` row Rust
/// keeps, and pruning dropped the whole zone holding it when its `min` was at least the bound (Rust
/// prunes no comparison on a zone that may hold a `NaN`).
///
/// Three zones of `id`, `x` (F64) and `y` (F32): the first holds no `NaN`, the second one `-NaN`, the
/// third a `NaN` with a payload; every other value is in `[10, 8201]`.
class NaNFilterInteropIntegrationTest {

    private static final int ZONE = 8192;
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName X = ColumnName.of("x");
    private static final ColumnName Y = ColumnName.of("y");
    private static final double NEG_NAN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);
    private static final double PAYLOAD_NAN = Double.longBitsToDouble(0x7ff8_0000_0000_0001L);
    private static final float NEG_NAN_F = Float.intBitsToFloat(0xffc0_0000);

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void writeFile() throws IOException {
        file = tmp.resolve("nan-filter.vtx");
        DType.Struct schema = DType.structBuilder().field(ID, DTypes.I64).field(X, DTypes.F64).field(Y, DTypes.F32).build();
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, WriteOptions.defaults())) {
            for (int zone = 0; zone < 3; zone++) {
                long[] ids = new long[ZONE];
                double[] xs = new double[ZONE];
                float[] ys = new float[ZONE];
                for (int i = 0; i < ZONE; i++) {
                    ids[i] = (long) zone * ZONE + i;
                    xs[i] = 10 + i;
                    ys[i] = 10 + i;
                }
                if (zone == 1) {
                    xs[100] = NEG_NAN;
                    ys[100] = NEG_NAN_F;
                } else if (zone == 2) {
                    xs[200] = PAYLOAD_NAN;
                    ys[200] = Float.NaN;
                }
                writer.writeChunk(chunk -> chunk.put(ID, ids).put(X, xs).put(Y, ys));
            }
        }
    }

    /// `rows` is what Rust's total order selects, so a case where both readers agree on a wrong
    /// answer still fails.
    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of("x < 5 keeps -NaN", ScanFilter.lt(X, 5.0), 1L),
                Arguments.of("x <= -inf keeps -NaN", ScanFilter.lte(X, Double.NEGATIVE_INFINITY), 1L),
                Arguments.of("x > 1e9 keeps the NaN", ScanFilter.gt(X, 1e9), 1L),
                Arguments.of("x = NaN matches neither NaN's bits", ScanFilter.eq(X, Double.NaN), 0L),
                Arguments.of("x = -NaN matches its own bits", ScanFilter.eq(X, NEG_NAN), 1L),
                Arguments.of("x <> 10", ScanFilter.neq(X, 10.0), 3L * ZONE - 3),
                Arguments.of("y < 5 keeps -NaN", ScanFilter.lt(Y, 5.0f), 1L),
                Arguments.of("y > 1e9 keeps the NaN", ScanFilter.gt(Y, 1e9f), 1L),
                Arguments.of("y = NaN", ScanFilter.eq(Y, Float.NaN), 1L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void javaFiltersFloatsInRustsTotalOrder(String name, ScanFilter filter, long rows) throws IOException {
        // Given
        ScanOptions options = ScanOptions.columns(ID, X, Y).withFilter(filter);

        // When
        long result = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(result).isEqualTo(rows);
    }
}
