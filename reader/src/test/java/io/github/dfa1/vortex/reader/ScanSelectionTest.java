package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.LayoutId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Mask;
import io.github.dfa1.vortex.reader.layout.Layout;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/// Mirrors the cases of Rust's `vortex-scan/src/selection.rs` tests: the window mask of an include
/// and an exclude selection, and the span an include narrows the scan to.
class ScanSelectionTest {

    @Test
    void include_masksTheWindowRelativeToItsStart() {
        // Given: Rust's test_row_mask_slice, include [1, 3, 5, 7] over the window [3, 6)
        ScanSelection sut = ScanSelection.include(1, 3, 5, 7);

        // When
        Mask result = sut.mask(3, 3);

        // Then rows 3 and 5 are positions 0 and 2 of the window, and nothing else is kept
        assertThat(result.length()).isEqualTo(3);
        assertThat(result.trueCount()).isEqualTo(2);
        assertThat(result.and(Mask.fromBitmap(new long[]{0b101}, 3)).trueCount()).isEqualTo(2);
    }

    @Test
    void include_selectingNoRowOfTheWindowIsAllFalse() {
        // Given: Rust's test_row_mask_all_false, a window past the last selected row
        ScanSelection sut = ScanSelection.include(1, 3, 5, 7);

        // When
        Mask result = sut.mask(8, 2);

        // Then
        assertThat(result).isEqualTo(new Mask.AllFalse(2));
    }

    @Test
    void include_selectingEveryRowOfTheWindowIsAllTrue() {
        // Given: Rust's test_row_mask_all_true
        ScanSelection sut = ScanSelection.include(1, 3, 4, 5, 6);

        // When
        Mask result = sut.mask(3, 4);

        // Then
        assertThat(result).isEqualTo(new Mask.AllTrue(4));
    }

    @Test
    void exclude_keepsEveryOtherRowAcrossAWordEdge() {
        // Given: a 130-row window, so the inversion's stray bits past the last row must be cleared
        ScanSelection sut = ScanSelection.exclude(100, 164, 229, 500);

        // When
        Mask result = sut.mask(100, 130);

        // Then
        assertThat(result.length()).isEqualTo(130);
        assertThat(result.trueCount()).isEqualTo(127);
        assertThat(result.and(Mask.fromBitmap(new long[]{1L, 1L, 1L << 1}, 130)))
                .isEqualTo(new Mask.AllFalse(130));
    }

    @Test
    void exclude_listingEveryRowOfTheWindowIsAllFalse() {
        // Given
        ScanSelection sut = ScanSelection.exclude(2, 3, 4, 9);

        // When
        Mask result = sut.mask(2, 3);

        // Then
        assertThat(result).isEqualTo(new Mask.AllFalse(3));
    }

    @Test
    void exclude_selectingNoRowOfTheWindowIsAllTrue() {
        // Given
        ScanSelection sut = ScanSelection.exclude(1, 50);

        // When
        Mask result = sut.mask(10, 20);

        // Then: the scan keeps the window whole, without a bitmap
        assertThat(result).isEqualTo(new Mask.AllTrue(20));
    }

    @Test
    void span_isTheIncludeRange() {
        // Given
        ScanSelection sut = ScanSelection.include(4, 9, 20);

        // When
        var result = sut.span();

        // Then
        assertThat(result).contains(ScanRowRange.of(4, 21));
    }

    @Test
    void span_ofAnEmptyIncludeOrAnExcludeIsAbsent() {
        // Given: Rust's split_ranges narrows only by a non-empty include
        ScanSelection empty = ScanSelection.include();
        ScanSelection exclude = ScanSelection.exclude(4, 9);

        // When
        var emptySpan = empty.span();
        var excludeSpan = exclude.span();

        // Then
        assertThat(emptySpan).isEmpty();
        assertThat(excludeSpan).isEmpty();
    }

    @Test
    void span_endingAtTheLastLongSaturatesInsteadOfOverflowing() {
        // Given: last + 1 would wrap to Long.MIN_VALUE, a negative bound ScanRowRange rejects
        ScanSelection sut = ScanSelection.include(3, Long.MAX_VALUE);

        // When
        var result = sut.span();

        // Then
        assertThat(result).contains(ScanRowRange.of(3, Long.MAX_VALUE));
    }

    @Test
    void lists_onlyTheRowsInsideTheWindow() {
        // Given
        ScanSelection sut = ScanSelection.exclude(10, 20);

        // When
        boolean before = sut.lists(0, 10);
        boolean first = sut.lists(10, 11);
        boolean between = sut.lists(11, 20);

        // Then: the window end is exclusive
        assertThat(before).isFalse();
        assertThat(first).isTrue();
        assertThat(between).isFalse();
    }

    @Test
    void rows_areCopiedInAndOut() {
        // Given
        long[] rows = {1, 2};
        ScanSelection sut = ScanSelection.include(rows);

        // When
        rows[0] = 99;
        sut.rows()[1] = 99;

        // Then
        assertThat(sut.rows()).isEqualTo(new long[]{1, 2});
        assertThat(sut.isInclude()).isTrue();
        assertThat(ScanSelection.exclude(1).isInclude()).isFalse();
    }

    @Test
    void unsortedOrRepeatedRows_areRejected() {
        // When / Then: as Rust's StrictSortedBuffer::try_new
        assertThatThrownBy(() -> ScanSelection.include(3, 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("strictly ascending");
        assertThatThrownBy(() -> ScanSelection.exclude(1, 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("strictly ascending");
    }

    @Test
    void negativeRows_areRejected() {
        // When / Then: Rust's rows are u64
        assertThatThrownBy(() -> ScanSelection.include(-1, 2))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not be negative");
    }

    @Test
    void isChunkPruned_reportsTheChunksTheSelectionKeepsNoRowOf() {
        // Given: three 4-row chunks; the include's span [1, 11) keeps all three in the plan, but the
        // middle one [4, 8) holds none of its rows, so the scan skips it like a pruned chunk
        ScanIterator sut = scanOfThreeChunks(ScanOptions.all().withSelection(ScanSelection.include(1, 10)));

        // When
        int chunks = sut.chunkCount();
        boolean first = sut.isChunkPruned(0);
        boolean middle = sut.isChunkPruned(1);
        boolean last = sut.isChunkPruned(2);

        // Then
        assertThat(chunks).isEqualTo(3);
        assertThat(first).isFalse();
        assertThat(middle).isTrue();
        assertThat(last).isFalse();
    }

    @Test
    void isChunkPruned_neverForAnExcludeThatLeavesARow() {
        // Given: the exclude lists rows of the first chunk only, which keeps three of its four rows
        ScanIterator sut = scanOfThreeChunks(ScanOptions.all().withSelection(ScanSelection.exclude(0)));

        // When
        boolean first = sut.isChunkPruned(0);

        // Then
        assertThat(first).isFalse();
    }

    /// A one-column file of three 4-row flat chunks; planning reads only the layout tree, so no
    /// segment is ever decoded.
    private static ScanIterator scanOfThreeChunks(ScanOptions options) {
        ColumnName a = ColumnName.of("a");
        List<Layout> flats = List.of(flat(), flat(), flat());
        Layout chunked = new Layout(LayoutId.CHUNKED, 12, null, flats, List.of());
        VortexHandle file = mock(VortexHandle.class);
        given(file.dtype()).willReturn(new DType.Struct(List.of(a), List.of(new DType.Primitive(PType.I64, false)),
                false));
        given(file.layout()).willReturn(new Layout(LayoutId.STRUCT, 12, null, List.of(chunked), List.of()));
        return new ScanIterator(file, options);
    }

    private static Layout flat() {
        return new Layout(LayoutId.FLAT, 4, null, List.of(), List.of());
    }
}
