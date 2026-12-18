package io.github.dfa1.vortex.calcite;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StructKeyTest {

    @Test
    void negativeZeroFieldKeysAsZero() {
        // Given — SQL here holds -0.0 equal to 0.0 (FloatOrder), which Double.equals does not, so
        // {x: -0.0} and {x: 0.0} were two values to DISTINCT while a.s.x = b.s.x matched them
        Object[] negative = {-0.0, -0.0f};
        Object[] positive = {0.0, 0.0f};

        // When
        Object result = StructKey.Functions.key(negative);

        // Then
        assertThat(result).isEqualTo(StructKey.Functions.key(positive));
    }

    @Test
    void keyTurnsBackIntoTheNestedValue() {
        // Given — a struct holding a null, a nested struct and a list of structs
        Object[] struct = {null, new Object[]{1L}, Arrays.asList(new Object[]{"a"}, null)};

        // When
        Object[] result = StructKey.Functions.row(StructKey.Functions.key(struct));

        // Then
        assertThat(result[0]).isNull();
        assertThat((Object[]) result[1]).containsExactly(1L);
        List<?> list = (List<?>) result[2];
        assertThat((Object[]) list.get(0)).containsExactly("a");
        assertThat(list.get(1)).isNull();
    }
}
