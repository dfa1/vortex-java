package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust 0.96's `normalize_field`: the rows a nullable struct hides lose their redundant validity
/// before each field is written on its own. Without it a hidden row's text kept its value, and a
/// field's dictionary missed the empty string Rust's holds (`StructLayoutInteropIntegrationTest`).
class StructColumnsTest {

    private static final boolean[] VISIBLE = {true, false, true};

    @Test
    void aHiddenRowOfANullableFieldHoldsItsZeroValid() {
        // Given
        NullableData data = new NullableData(new String[]{"a", "b", null}, new boolean[]{true, true, false});

        // When
        NullableData result = (NullableData) StructColumns.normalize(new DType.Utf8(true), data, VISIBLE);

        // Then — a visible null stays null
        assertThat((String[]) result.values()).containsExactly("a", "", null);
        assertThat(result.validity()).containsExactly(true, true, false);
    }

    @Test
    void anIntegerAlreadyNullWhereHiddenIsUnchanged() {
        // Given
        NullableData data = new NullableData(new long[]{1, 2, 3}, new boolean[]{true, false, true});

        // When
        Object result = StructColumns.normalize(DTypes.I64.withNullable(true), data, VISIBLE);

        // Then
        assertThat(result).isSameAs(data);
    }

    @Test
    void aNonNullableFieldIsUnchanged() {
        // Given
        long[] data = {1, 2, 3};

        // When
        Object result = StructColumns.normalize(DTypes.I64, data, VISIBLE);

        // Then
        assertThat(result).isSameAs(data);
    }

    @Test
    void aStructFieldShowsTheRowsItsParentHidesAndHidesItsOwn() {
        // Given — an inner struct null at row 2, whose float field is valid everywhere
        DType.Struct inner = new DType.Struct(List.of(ColumnName.of("x")), List.of(DTypes.F64.withNullable(true)), true);
        NullableData data = new NullableData(
                new StructData(List.of(new NullableData(new double[]{1, 2, 3}, new boolean[]{true, true, true}))),
                new boolean[]{true, true, false});

        // When
        NullableData result = (NullableData) StructColumns.normalize(inner, data, VISIBLE);

        // Then — row 1 (hidden above) shows, row 2 stays its own null, and x is zeroed at both
        assertThat(result.validity()).containsExactly(true, true, false);
        NullableData x = (NullableData) ((StructData) result.values()).fieldArrays().getFirst();
        assertThat((double[]) x.values()).containsExactly(1, 0, 0);
        assertThat(x.validity()).containsExactly(true, true, true);
    }
}
