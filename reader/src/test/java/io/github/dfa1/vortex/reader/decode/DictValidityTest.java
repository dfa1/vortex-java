package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4, 8})
    void everyWidthMatchesThePerRowDefinition(int width) {
        // Given — random codes into a pool of 37 with random validity, random codes validity, and a
        // row count that is not a multiple of 8
        Random rnd = new Random(width);
        int poolSize = 37;
        int n = 203;
        boolean[] poolValid = randomBits(rnd, poolSize);
        boolean[] codeValid = randomBits(rnd, n);
        long[] codes = new long[n];
        for (int i = 0; i < n; i++) {
            codes[i] = rnd.nextInt(poolSize);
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
