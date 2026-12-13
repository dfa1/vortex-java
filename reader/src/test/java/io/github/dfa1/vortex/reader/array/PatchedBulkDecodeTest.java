package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.LongStream;

import static io.github.dfa1.vortex.core.model.DTypes.F32;
import static io.github.dfa1.vortex.core.model.DTypes.F64;
import static io.github.dfa1.vortex.reader.array.TestArrays.doubles;
import static io.github.dfa1.vortex.reader.array.TestArrays.floats;
import static io.github.dfa1.vortex.reader.array.TestArrays.ints;
import static io.github.dfa1.vortex.reader.array.TestArrays.longs;
import static io.github.dfa1.vortex.reader.array.TestArrays.shorts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The bulk decode paths of the patched float arrays (sparse and ALP-RD, F64 and F32) fill every
/// row and then scatter the patches, instead of searching the patches per row (#905). These pin
/// each bulk path (`materialize`, `forEachDouble`, `fold`) to the per-row getter, the reference,
/// on seeded-random slices: patches before, inside and after the slice, and none at all. A window
/// of one (`SlicedArrays.slice`, `limited`) must stay the same lazy array,
/// so a row-range scan keeps the bulk decode instead of an offset view's per-row search.
class PatchedBulkDecodeTest {

    static LongStream seeds() {
        return LongStream.range(0, 30);
    }

    @Nested
    class Sparse {

        @ParameterizedTest
        @MethodSource("io.github.dfa1.vortex.reader.array.PatchedBulkDecodeTest#seeds")
        void doubleBulkPathsMatchGetDouble(long seed) {
            // Given
            var rng = new Random(seed);
            Slice slice = Slice.random(rng);
            double[] patchValues = rng.doubles(slice.patches.length).toArray();
            var sut = new LazySparseDoubleArray(F64, slice.length, rng.nextDouble(),
                    slice.patches.length == 0 ? null : doubles(patchValues), ints(slice.patches), slice.offset);

            // When / Then
            assertDoubleBulkPathsMatch(sut);
            assertDoubleWindowsMatch(sut, rng);
        }

        @ParameterizedTest
        @MethodSource("io.github.dfa1.vortex.reader.array.PatchedBulkDecodeTest#seeds")
        void floatBulkPathsMatchGetFloat(long seed) {
            // Given
            var rng = new Random(seed);
            Slice slice = Slice.random(rng);
            float[] patchValues = new float[slice.patches.length];
            for (int i = 0; i < patchValues.length; i++) {
                patchValues[i] = rng.nextFloat();
            }
            var sut = new LazySparseFloatArray(F32, slice.length, rng.nextFloat(),
                    slice.patches.length == 0 ? null : floats(patchValues), ints(slice.patches), slice.offset);

            // When / Then
            assertFloatBulkPathsMatch(sut);
            assertFloatWindowsMatch(sut, rng);
        }

        @Test
        void materialize_unsortedPatchIndices_throwsVortexException() {
            // Given a crafted file whose patch indices go backwards
            var sut = new LazySparseDoubleArray(F64, 4, 0.0, doubles(1.0, 2.0), ints(2, 1), 0L);

            // When / Then: the scatter's ordering guard, not an IndexOutOfBoundsException
            try (Arena arena = Arena.ofConfined()) {
                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class)
                        .hasMessageContaining("not sorted");
            }
        }
    }

    @Nested
    class AlpRd {

        private static final int DOUBLE_RIGHT_BITS = 48;
        private static final int FLOAT_RIGHT_BITS = 16;

        @ParameterizedTest
        @MethodSource("io.github.dfa1.vortex.reader.array.PatchedBulkDecodeTest#seeds")
        void doubleBulkPathsMatchGetDouble(long seed) {
            // Given
            var rng = new Random(seed);
            Slice slice = Slice.random(rng);
            short[] dict = randomShorts(rng, 1 + rng.nextInt(8));
            short[] codes = new short[slice.length];
            long[] rights = new long[slice.length];
            for (int i = 0; i < slice.length; i++) {
                codes[i] = (short) rng.nextInt(dict.length);
                rights[i] = rng.nextLong() & ((1L << DOUBLE_RIGHT_BITS) - 1);
            }
            var sut = new LazyAlpRdDoubleArray(F64, slice.length, dict, DOUBLE_RIGHT_BITS,
                    shorts(codes), longs(rights), patchIndices(slice),
                    randomShorts(rng, slice.patches.length), slice.offset);

            // When / Then
            assertDoubleBulkPathsMatch(sut);
            assertDoubleWindowsMatch(sut, rng);
        }

        @ParameterizedTest
        @MethodSource("io.github.dfa1.vortex.reader.array.PatchedBulkDecodeTest#seeds")
        void floatBulkPathsMatchGetFloat(long seed) {
            // Given
            var rng = new Random(seed);
            Slice slice = Slice.random(rng);
            short[] dict = randomShorts(rng, 1 + rng.nextInt(8));
            short[] codes = new short[slice.length];
            int[] rights = new int[slice.length];
            for (int i = 0; i < slice.length; i++) {
                codes[i] = (short) rng.nextInt(dict.length);
                rights[i] = rng.nextInt() & ((1 << FLOAT_RIGHT_BITS) - 1);
            }
            var sut = new LazyAlpRdFloatArray(F32, slice.length, dict, FLOAT_RIGHT_BITS,
                    shorts(codes), ints(rights), patchIndices(slice),
                    randomShorts(rng, slice.patches.length), slice.offset);

            // When / Then
            assertFloatBulkPathsMatch(sut);
            assertFloatWindowsMatch(sut, rng);
        }

        @Test
        void materializeAndForEach_unsortedPatchIndices_throwVortexException() {
            // Given a crafted file whose patch indices go backwards
            short[] dict = {0x3FF0};
            var sut = new LazyAlpRdDoubleArray(F64, 4, dict, DOUBLE_RIGHT_BITS,
                    shorts(new short[4]), longs(new long[4]), ints(2, 1), new short[]{0x4000, 0x4010}, 0L);

            // When / Then
            try (Arena arena = Arena.ofConfined()) {
                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class)
                        .hasMessageContaining("not sorted");
            }
            assertThatThrownBy(() -> sut.forEachDouble(v -> { }))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("not sorted");
        }

        private Array patchIndices(Slice slice) {
            return slice.patches.length == 0 ? null : ints(slice.patches);
        }
    }

    /// A slice `[offset, offset + length)` of a larger array, with sorted absolute patch positions
    /// drawn from the whole array, so some fall before the slice, some inside and some after.
    private record Slice(int offset, int length, int[] patches) {

        static Slice random(Random rng) {
            int total = rng.nextInt(300);
            int offset = total == 0 ? 0 : rng.nextInt(total);
            int length = rng.nextInt(total - offset + 1);
            var positions = new TreeSet<Integer>();
            int count = rng.nextInt(4) == 0 ? 0 : rng.nextInt(total / 4 + 1);
            for (int i = 0; i < count; i++) {
                positions.add(rng.nextInt(total + 1));
            }
            return new Slice(offset, length, positions.stream().mapToInt(Integer::intValue).toArray());
        }
    }

    private short[] randomShorts(Random rng, int n) {
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            out[i] = (short) rng.nextInt();
        }
        return out;
    }

    private void assertDoubleWindowsMatch(DoubleArray sut, Random rng) {
        int n = (int) sut.length();
        int from = rng.nextInt(n + 1);
        int length = rng.nextInt(n - from + 1);
        var sliced = (DoubleArray) SlicedArrays.slice(sut, from, length, sut.dtype());
        var limited = (DoubleArray) sut.limited(length);

        assertThat(sliced).isInstanceOf(sut.getClass());
        assertThat(limited).isInstanceOf(sut.getClass());
        for (int i = 0; i < length; i++) {
            assertThat(Double.doubleToRawLongBits(sliced.getDouble(i)))
                    .isEqualTo(Double.doubleToRawLongBits(sut.getDouble(from + i)));
            assertThat(Double.doubleToRawLongBits(limited.getDouble(i)))
                    .isEqualTo(Double.doubleToRawLongBits(sut.getDouble(i)));
        }
        assertDoubleBulkPathsMatch(sliced);
        assertDoubleBulkPathsMatch(limited);
    }

    private void assertFloatWindowsMatch(FloatArray sut, Random rng) {
        int n = (int) sut.length();
        int from = rng.nextInt(n + 1);
        int length = rng.nextInt(n - from + 1);
        var sliced = (FloatArray) SlicedArrays.slice(sut, from, length, sut.dtype());
        var limited = (FloatArray) sut.limited(length);

        assertThat(sliced).isInstanceOf(sut.getClass());
        assertThat(limited).isInstanceOf(sut.getClass());
        for (int i = 0; i < length; i++) {
            assertThat(Float.floatToRawIntBits(sliced.getFloat(i)))
                    .isEqualTo(Float.floatToRawIntBits(sut.getFloat(from + i)));
            assertThat(Float.floatToRawIntBits(limited.getFloat(i)))
                    .isEqualTo(Float.floatToRawIntBits(sut.getFloat(i)));
        }
        assertFloatBulkPathsMatch(sliced);
        assertFloatBulkPathsMatch(limited);
    }

    private void assertDoubleBulkPathsMatch(DoubleArray sut) {
        int n = (int) sut.length();
        long[] expected = new long[n];
        double expectedSum = 0;
        for (int i = 0; i < n; i++) {
            double v = sut.getDouble(i);
            expected[i] = Double.doubleToRawLongBits(v);
            expectedSum += v;
        }

        long[] materialized = new long[n];
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = sut.materialize(arena);
            assertThat(seg.byteSize()).isEqualTo(n * 8L);
            for (int i = 0; i < n; i++) {
                materialized[i] = Double.doubleToRawLongBits(seg.getAtIndex(VortexFormat.LE_DOUBLE, i));
            }
        }
        long[] walked = new long[n];
        int[] at = {0};
        sut.forEachDouble(v -> walked[at[0]++] = Double.doubleToRawLongBits(v));

        assertThat(materialized).isEqualTo(expected);
        assertThat(at[0]).isEqualTo(n);
        assertThat(walked).isEqualTo(expected);
        assertThat(Double.doubleToLongBits(sut.fold(0.0, Double::sum))).isEqualTo(Double.doubleToLongBits(expectedSum));
    }

    private void assertFloatBulkPathsMatch(FloatArray sut) {
        int n = (int) sut.length();
        int[] expected = new int[n];
        double expectedSum = 0;
        for (int i = 0; i < n; i++) {
            float v = sut.getFloat(i);
            expected[i] = Float.floatToRawIntBits(v);
            expectedSum += v;
        }

        int[] materialized = new int[n];
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = sut.materialize(arena);
            assertThat(seg.byteSize()).isEqualTo(n * 4L);
            for (int i = 0; i < n; i++) {
                materialized[i] = Float.floatToRawIntBits(seg.getAtIndex(VortexFormat.LE_FLOAT, i));
            }
        }

        assertThat(materialized).isEqualTo(expected);
        assertThat(Double.doubleToLongBits(sut.fold(0.0, Double::sum))).isEqualTo(Double.doubleToLongBits(expectedSum));
    }
}
