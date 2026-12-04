package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.PType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust 0.96's dictionary value order: by descending count, a tie by ascending value.
/// `DictValueOrderInteropIntegrationTest` checks the order against vortex-jni; these pin the rules.
class DictValueOrderTest {

    @Test
    void theMostFrequentValueTakesCodeZero() {
        // Given: 7 seen once, then 3 three times
        long[] raw = {7, 3};
        int[] codes = {0, 1, 1, 1};

        // When
        int[] result = DictValueOrder.ranks(PType.I32, raw, 2, codes, null);

        // Then
        assertThat(result).containsExactly(1, 0);
    }

    @Test
    void aTieGoesToTheSmallerValue() {
        // Given: 9, -4 and 5 once each, in that first-seen order
        long[] raw = {9, -4, 5};

        // When
        int[] result = DictValueOrder.ranks(PType.I64, raw, 3, new int[]{0, 1, 2}, null);

        // Then
        assertThat(result).containsExactly(2, 0, 1);
    }

    /// Only valid rows count: a null row's code is a placeholder, as Rust counts the distinct
    /// valid values alone.
    @Test
    void nullRowsDoNotCount() {
        // Given: 1 valid twice, 2 valid once and named by two null rows
        long[] raw = {2, 1};
        int[] codes = {0, 1, 1, 0, 0};
        boolean[] validity = {true, true, true, false, false};

        // When
        int[] result = DictValueOrder.ranks(PType.I32, raw, 2, codes, validity);

        // Then
        assertThat(result).containsExactly(1, 0);
    }

    /// An unsigned byte arrives sign-extended, so 200 is -56; it still orders above 10.
    @Test
    void unsignedValuesCompareUnsigned() {
        // Given
        long[] raw = {(byte) 200, 10};

        // When
        int[] result = DictValueOrder.ranks(PType.U8, raw, 2, new int[]{0, 1}, null);

        // Then
        assertThat(result).containsExactly(1, 0);
    }

    /// `f64::total_cmp`: -1.0 < -0.0 < 0.0 < 1.0 < NaN.
    @Test
    void floatsTieInTotalOrder() {
        // Given
        double[] values = {Double.NaN, 1.0, 0.0, -0.0, -1.0};
        long[] raw = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            raw[i] = Double.doubleToRawLongBits(values[i]);
        }

        // When
        int[] result = DictValueOrder.ranks(PType.F64, raw, raw.length, new int[]{0, 1, 2, 3, 4}, null);

        // Then
        assertThat(result).containsExactly(4, 3, 2, 1, 0);
    }

    @Test
    void floatBitsZeroExtendedStillOrderNegativesFirst() {
        // Given: an F32's bits arrive zero-extended
        long[] raw = {Float.floatToRawIntBits(2.0f) & 0xFFFFFFFFL, Float.floatToRawIntBits(-2.0f) & 0xFFFFFFFFL};

        // When
        int[] result = DictValueOrder.ranks(PType.F32, raw, 2, new int[]{0, 1}, null);

        // Then
        assertThat(result).containsExactly(1, 0);
    }

    @Test
    void noValuesNoRanks() {
        // When
        int[] result = DictValueOrder.ranks(PType.I32, new long[0], 0, new int[0], null);

        // Then
        assertThat(result).isEmpty();
    }
}
