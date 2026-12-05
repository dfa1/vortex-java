package io.github.dfa1.vortex.demo.telemetry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LoadTestTest {

    @ParameterizedTest
    @CsvSource({"50, 5", "99, 10", "1, 1", "100, 10"})
    void percentileIsNearestRank(int p, long expected) {
        // Given
        long[] sorted = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};

        // When
        long result = LoadTest.percentile(sorted, p);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"50", "99"})
    void percentileOfNothingIsZero(int p) {
        // Given: a second with no completed request must print 0, not throw
        long[] none = {};

        // When
        long result = LoadTest.percentile(none, p);

        // Then
        assertThat(result).isZero();
    }
}
