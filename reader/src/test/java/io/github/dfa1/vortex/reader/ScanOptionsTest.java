package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.model.ColumnName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScanOptionsTest {

    @Test
    void all_hasNoProjectionFilterOrLimit() {
        // Given / When
        ScanOptions sut = ScanOptions.all();

        // Then
        assertThat(sut.columns()).isEmpty();
        assertThat(sut.hasProjection()).isFalse();
        assertThat(sut.filter()).isEmpty();
        assertThat(sut.limit()).isEmpty();
    }

    @Test
    void withLimit_setsLimit() {
        // Given / When
        ScanOptions sut = ScanOptions.all().withLimit(ScanLimit.of(10));

        // Then
        assertThat(sut.limit()).contains(ScanLimit.of(10));
        assertThat(sut.columns()).isEmpty();
        assertThat(sut.filter()).isEmpty();
    }

    @Test
    void withColumns_setsProjection() {
        // Given / When
        ScanOptions sut = ScanOptions.all().withColumns(ColumnName.of("price"), ColumnName.of("qty"));

        // Then
        assertThat(sut.columns()).containsExactly(ColumnName.of("price"), ColumnName.of("qty"));
        assertThat(sut.hasProjection()).isTrue();
        assertThat(sut.limit()).isEmpty();
    }

    @Test
    void withFilter_setsFilter() {
        // Given
        ScanFilter filter = ScanFilter.gte(ColumnName.of("price"), 100);

        // When
        ScanOptions sut = ScanOptions.all().withFilter(filter);

        // Then
        assertThat(sut.filter()).contains(filter);
    }

    @Test
    void fluent_chainingPreservesAllFields() {
        // Given / When
        ScanFilter filter = ScanFilter.gte(ColumnName.of("price"), 50);
        ScanOptions sut = ScanOptions.all()
                                  .withColumns(ColumnName.of("price"), ColumnName.of("qty"))
                                  .withLimit(ScanLimit.of(10))
                                  .withFilter(filter);

        // Then
        assertThat(sut.columns()).containsExactly(ColumnName.of("price"), ColumnName.of("qty"));
        assertThat(sut.limit()).contains(ScanLimit.of(10));
        assertThat(sut.filter()).contains(filter);
    }

    @Test
    void withMethods_doNotMutateOriginal() {
        // Given
        ScanOptions original = ScanOptions.all();

        // When
        original.withLimit(ScanLimit.of(5)).withColumns(ColumnName.of("x"));

        // Then
        assertThat(original.limit()).isEmpty();
        assertThat(original.columns()).isEmpty();
    }

    @Test
    void withFilterAndWithLimit_rejectNull() {
        // Given: an absent filter or limit is the default, never a null argument
        ScanOptions sut = ScanOptions.all();

        // When / Then
        assertThatThrownBy(() -> sut.withFilter(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sut.withLimit(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sut.withArena(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sut.withRowRange(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> sut.withSelection(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void withRowRange_survivesTheOtherSetters() {
        // Given: a range dropped by a later withXxx would silently read the whole file
        ScanRowRange range = ScanRowRange.of(10, 20);

        // When
        ScanOptions result = ScanOptions.all().withRowRange(range)
                .withColumns(ColumnName.of("a")).withFilter(ScanFilter.gte(ColumnName.of("a"), 1L))
                .withLimit(ScanLimit.of(5)).withArena(Arena.ofAuto());

        // Then
        assertThat(result.rowRange()).contains(range);
        assertThat(ScanOptions.all().rowRange()).isEmpty();
    }

    @Test
    void withSelection_survivesTheOtherSetters() {
        // Given: a selection dropped by a later withXxx would silently read every row
        ScanSelection selection = ScanSelection.include(1, 5);

        // When
        ScanOptions result = ScanOptions.all().withSelection(selection)
                .withColumns(ColumnName.of("a")).withFilter(ScanFilter.gte(ColumnName.of("a"), 1L))
                .withLimit(ScanLimit.of(5)).withRowRange(ScanRowRange.of(0, 9)).withArena(Arena.ofAuto());

        // Then
        assertThat(result.selection()).containsSame(selection);
        assertThat(ScanOptions.all().selection()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"-1, 5", "5, -1", "-9223372036854775808, 0"})
    void scanRowRange_rejectsANegativeBound(long begin, long end) {
        // When / Then: Rust's bounds are u64
        assertThatThrownBy(() -> ScanRowRange.of(begin, end))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be negative");
    }

    @Test
    void withArena_survivesTheOtherSetters() {
        // Given: dropping the caller's arena on a later withXxx would silently fall back to
        // per-chunk arenas, freeing buffers the caller was promised it owns
        Arena arena = Arena.ofAuto();

        // When
        ScanOptions result = ScanOptions.all().withArena(arena)
                .withColumns(ColumnName.of("a")).withFilter(ScanFilter.gte(ColumnName.of("a"), 1L))
                .withLimit(ScanLimit.of(5));

        // Then
        assertThat(result.arena()).containsSame(arena);
        assertThat(ScanOptions.all().arena()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, Long.MAX_VALUE})
    void scanLimit_acceptsZeroAndMore(long rows) {
        // When
        ScanLimit result = ScanLimit.of(rows);

        // Then
        assertThat(result.rows()).isEqualTo(rows);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, Long.MIN_VALUE})
    void scanLimit_rejectsANegativeCount(long rows) {
        // When / Then
        assertThatThrownBy(() -> ScanLimit.of(rows))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be negative");
    }
}
