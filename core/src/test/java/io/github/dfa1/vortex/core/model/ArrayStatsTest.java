package io.github.dfa1.vortex.core.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ArrayStatsTest {

    @Test
    void empty_returnsCanonicalInstance() {
        // Given / When / Then — empty() is a singleton; callers may identity-compare.
        assertThat(ArrayStats.empty()).isSameAs(ArrayStats.empty());
    }

    @Test
    void empty_hasAllNullComponents() {
        // Given / When
        ArrayStats sut = ArrayStats.empty();

        // Then
        assertThat(sut.min()).isNull();
        assertThat(sut.max()).isNull();
        assertThat(sut.sum()).isNull();
        assertThat(sut.isSorted()).isNull();
        assertThat(sut.isStrictSorted()).isNull();
        assertThat(sut.isConstant()).isNull();
        assertThat(sut.nullCount()).isNull();
        assertThat(sut.uncompressedSizeInBytes()).isNull();
        assertThat(sut.nanCount()).isNull();
    }

    /// A binary or byte-list bound is a `byte[]`: two stats with the same bytes are equal and hash
    /// alike, where the record's default compared the arrays by reference.
    @Test
    void byteBounds_equalByContent() {
        // Given
        ArrayStats a = bounds(new byte[]{1, (byte) 0xff});
        ArrayStats b = bounds(new byte[]{1, (byte) 0xff});

        // When
        boolean result = a.equals(b);

        // Then
        assertThat(result).isTrue();
        assertThat(a).hasSameHashCodeAs(b);
    }

    @Test
    void byteBounds_differentBytes_notEqual() {
        // Given
        ArrayStats a = bounds(new byte[]{1, (byte) 0xff});

        // When
        boolean result = a.equals(bounds(new byte[]{1, 0}));

        // Then
        assertThat(result).isFalse();
    }

    @Test
    void byteBounds_printAsHex() {
        // Given
        ArrayStats sut = bounds(new byte[]{1, (byte) 0xff});

        // When
        String result = sut.toString();

        // Then
        assertThat(result).contains("min=01ff", "max=01ff");
    }

    @Test
    void otherValues_equalByValue() {
        // Given
        ArrayStats a = new ArrayStats(1L, true, 9L, true, 10L, true, false, false, 0L, 80L, null);
        ArrayStats b = new ArrayStats(1L, true, 9L, true, 10L, true, false, false, 0L, 80L, null);

        // When
        boolean result = a.equals(b);

        // Then
        assertThat(result).isTrue();
        assertThat(a).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(new ArrayStats(1L, false, 9L, true, 10L, true, false, false, 0L, 80L, null));
    }

    private static ArrayStats bounds(byte[] value) {
        return new ArrayStats(value, true, value.clone(), true, null, null, null, null, 0L, null, null);
    }
}
