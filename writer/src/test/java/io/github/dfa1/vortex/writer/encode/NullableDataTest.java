package io.github.dfa1.vortex.writer.encode;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class NullableDataTest {

    @Test
    void withoutAllValid_dropsAValidityWithoutANull() {
        // Given — Rust's Arrow import gives an array without a null Validity::AllValid (#857)
        long[] values = {1, 2, 3};

        // When
        Object result = NullableData.withoutAllValid(new NullableData(values, new boolean[]{true, true, true}));

        // Then
        assertThat(result).isSameAs(values);
    }

    @Test
    void withoutAllValid_keepsAValidityWithANull() {
        // Given — an array with a null keeps its bitmap, whatever a slice of it later holds (#856)
        NullableData data = new NullableData(new long[]{1, 2, 3}, new boolean[]{true, false, true});

        // When
        Object result = NullableData.withoutAllValid(data);

        // Then
        assertThat(result).isSameAs(data);
    }

    @Test
    void withoutAllValid_keepsAnAllNullValidity() {
        // Given — Rust's AllInvalid: a constant child at any length, so the carrier keeps it
        NullableData data = new NullableData(new long[]{0, 0}, new boolean[]{false, false});

        // When
        Object result = NullableData.withoutAllValid(data);

        // Then
        assertThat(result).isSameAs(data);
    }

    @Test
    void withoutAllValid_resolvesTheElementsOfAListViewAndAFixedSizeList() {
        // Given
        long[] elements = {1, 2};
        NullableData nullFree = new NullableData(elements, new boolean[]{true, true});
        ListViewData view = new ListViewData(nullFree, new int[]{0, 1}, new int[]{1, 1}, 2);
        FixedSizeListData fixed = new FixedSizeListData(nullFree, 1);

        // When
        Object viewResult = NullableData.withoutAllValid(view);
        Object fixedResult = NullableData.withoutAllValid(fixed);

        // Then
        assertThat(((ListViewData) viewResult).elements()).isSameAs(elements);
        assertThat(((FixedSizeListData) fixedResult).elements()).isSameAs(elements);
    }

    @Test
    void withoutAllValid_resolvesEveryLevelOfANestedCarrier() {
        // Given — a list of structs with a null, whose elements and their field have none
        long[] field = {1, 2, 3};
        StructData structs = new StructData(List.of(new NullableData(field, new boolean[]{true, true, true})));
        ListData list = new ListData(new NullableData(structs, new boolean[]{true, true, true}),
                new long[]{0, 1, 3}, 2);
        boolean[] listValidity = {true, false};

        // When
        Object result = NullableData.withoutAllValid(new NullableData(list, listValidity));

        // Then — the list keeps its validity; the elements and their field lose theirs
        NullableData nullable = (NullableData) result;
        assertThat(nullable.validity()).isSameAs(listValidity);
        ListData resolved = (ListData) nullable.values();
        StructData elements = (StructData) resolved.elements();
        assertThat(elements.fieldArrays().getFirst()).isSameAs(field);
    }

    @Test
    void withoutAllValid_leavesAnyOtherCarrierAlone() {
        // Given
        String[] text = {"a", "b"};

        // When
        Object result = NullableData.withoutAllValid(text);

        // Then
        assertThat(result).isSameAs(text);
    }
}
