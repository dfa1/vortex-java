package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DictValidityTest {

    private Arena arena;

    @BeforeEach
    void openArena() {
        arena = Arena.ofConfined();
    }

    @AfterEach
    void closeArena() {
        arena.close();
    }

    /// A pool of 37 takes the tabulated path; a pool of 500, larger than the 203 rows, takes
    /// the per-row one. Both must agree with the definition.
    @ParameterizedTest(name = "width {0}, pool {1}")
    @CsvSource({"1, 37", "2, 37", "4, 37", "8, 37", "1, 500", "2, 500", "4, 500", "8, 500"})
    void everyWidthMatchesThePerRowDefinition(int width, int poolSize) {
        // Given — random codes into the pool with random validity, random codes validity, and a
        // row count that is not a multiple of 8
        Random rnd = new Random(width * 31L + poolSize);
        int n = 203;
        boolean[] poolValid = randomBits(rnd, poolSize);
        boolean[] codeValid = randomBits(rnd, n);
        long[] codes = new long[n];
        for (int i = 0; i < n; i++) {
            codes[i] = rnd.nextInt(width == 1 ? Math.min(poolSize, 256) : poolSize);
        }

        // When
        MemorySegment out = DictValidity.rowBits(arena, codes(codes, width), width, bitmap(poolValid), poolSize,
                bitmap(codeValid), n);

        // Then
        assertThat(out.byteSize()).isEqualTo((n + 7) / 8);
        for (int i = 0; i < n; i++) {
            assertThat(bit(out, i)).as("row %d", i).isEqualTo(codeValid[i] && poolValid[(int) codes[i]]);
        }
        assertThat(out.get(ValueLayout.JAVA_BYTE, n / 8) >>> (n % 8)).as("padding bits").isZero();
    }

    @Test
    void withoutCodesValidityOnlyThePoolDecides() {
        // Given — pool [valid, null], codes 0 1 1 0
        // When
        MemorySegment out = DictValidity.rowBits(arena, codes(new long[]{0, 1, 1, 0}, 1), 1,
                bitmap(new boolean[]{true, false}), 2, null, 4);

        // Then
        assertThat(out.get(ValueLayout.JAVA_BYTE, 0)).isEqualTo((byte) 0b1001);
    }

    @Test
    void zeroRowsIsAnEmptyBitmap() {
        // Given / When
        MemorySegment out = DictValidity.rowBits(arena, MemorySegment.ofArray(new byte[0]), 4,
                bitmap(new boolean[]{true}), 1, null, 0);

        // Then
        assertThat(out.byteSize()).isZero();
    }

    @Test
    void codeOutsideThePoolThrowsVortexException() {
        // Given — a pool of 2, a code 5
        MemorySegment codes = codes(new long[]{0, 5}, 2);

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes, 2, bitmap(new boolean[]{true, true}), 2, null, 2))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("code 5 out of range for pool validity of length 2");
    }

    @Test
    void negativeLongCodeThrowsVortexException() {
        // Given — a 64-bit code read signed as -5
        MemorySegment codes = codes(new long[]{-5}, 8);

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes, 8, bitmap(new boolean[]{true}), 1, null, 1))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("code -5 out of range");
    }

    /// A wide code must not be truncated into the pool table: `2^32 + 1` would alias value 1.
    @Test
    void wideLongCodeThrowsVortexException() {
        // Given — 8 rows (a full output byte) into a pool of 2, row 3 carries 2^32 + 1
        long[] values = new long[8];
        values[3] = (1L << 32) + 1;

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes(values, 8), 8,
                bitmap(new boolean[]{true, true}), 2, null, 8))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("code 4294967297 out of range for pool validity of length 2");
    }

    /// A 32-bit code of `2^31` or more reads negative as an `int`, and must still be out of range.
    @Test
    void highUnsignedIntCodeThrowsVortexException() {
        // Given — 8 rows into a pool of 2, row 0 carries 0xFFFFFFFF
        long[] values = new long[8];
        values[0] = 0xFFFF_FFFFL;

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes(values, 4), 4,
                bitmap(new boolean[]{true, true}), 2, null, 8))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("code 4294967295 out of range");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 50})
    void codesShorterThanTheRowsThrowsVortexException(int poolSize) {
        // Given — 9 rows but 8 one-byte codes, on the tabulated and the per-row path
        MemorySegment codes = MemorySegment.ofArray(new byte[8]);

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes, 1, bitmap(new boolean[poolSize]), poolSize,
                null, 9))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("hold fewer than 9 1-byte codes");
    }

    @Test
    void poolBitmapShorterThanThePoolThrowsVortexException() {
        // Given — 9 pool values but a 1-byte bitmap
        MemorySegment codes = codes(new long[]{0}, 1);

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes, 1, MemorySegment.ofArray(new byte[1]), 9, null, 1))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("covers fewer than 9 values");
    }

    @Test
    void codesBitmapShorterThanTheRowsThrowsVortexException() {
        // Given — 9 rows but a 1-byte codes validity
        MemorySegment codes = codes(new long[9], 1);

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes, 1, bitmap(new boolean[]{true}), 1,
                MemorySegment.ofArray(new byte[1]), 9))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("covers fewer than 9 rows");
    }

    @Test
    void unsupportedWidthThrowsVortexException() {
        // Given
        MemorySegment codes = MemorySegment.ofArray(new byte[3]);

        // When / Then
        assertThatThrownBy(() -> DictValidity.rowBits(arena, codes, 3, bitmap(new boolean[]{true}), 1, null, 1))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("unsupported code width: 3");
    }

    private static boolean[] randomBits(Random rnd, int n) {
        boolean[] bits = new boolean[n];
        for (int i = 0; i < n; i++) {
            bits[i] = rnd.nextInt(4) != 0;
        }
        return bits;
    }

    private static MemorySegment bitmap(boolean[] bits) {
        MemorySegment seg = MemorySegment.ofArray(new byte[(bits.length + 7) / 8]);
        for (int i = 0; i < bits.length; i++) {
            if (bits[i]) {
                seg.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) (seg.get(ValueLayout.JAVA_BYTE, i >>> 3) | 1 << (i & 7)));
            }
        }
        return seg;
    }

    private static MemorySegment codes(long[] codes, int width) {
        MemorySegment seg = MemorySegment.ofArray(new long[Math.max(codes.length, 1)]);
        for (int i = 0; i < codes.length; i++) {
            switch (width) {
                case 1 -> seg.set(ValueLayout.JAVA_BYTE, i, (byte) codes[i]);
                case 2 -> seg.setAtIndex(VortexFormat.LE_SHORT, i, (short) codes[i]);
                case 4 -> seg.setAtIndex(VortexFormat.LE_INT, i, (int) codes[i]);
                default -> seg.setAtIndex(VortexFormat.LE_LONG, i, codes[i]);
            }
        }
        return seg;
    }

    private static boolean bit(MemorySegment bits, int i) {
        return ((bits.get(ValueLayout.JAVA_BYTE, i >>> 3) >>> (i & 7)) & 1) != 0;
    }
}
