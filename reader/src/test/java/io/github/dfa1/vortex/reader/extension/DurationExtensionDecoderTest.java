package io.github.dfa1.vortex.reader.extension;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.TestArrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class DurationExtensionDecoderTest {

    private static final DurationExtensionDecoder SUT = DurationExtensionDecoder.INSTANCE;

    @Test
    void identity_isVortexDurationOverJavaDuration() {
        // Given / When / Then
        assertThat(SUT.extensionId()).isEqualTo(ExtensionId.VORTEX_DURATION);
        assertThat(SUT.domainType()).isEqualTo(Duration.class);
        assertThat(SUT.dtype(true)).isEqualTo(DurationDtype.of(TimeUnit.Microseconds, true));
    }

    /// Each unit, at a negative count and at both `I64` extremes: every count is a valid duration in
    /// Rust, so none may overflow or be rejected on the way to [Duration].
    static Stream<Arguments> counts() {
        return Stream.of(
                Arguments.of(TimeUnit.Seconds, -90L, Duration.ofSeconds(-90)),
                Arguments.of(TimeUnit.Milliseconds, -1L, Duration.ofMillis(-1)),
                Arguments.of(TimeUnit.Microseconds, -1L, Duration.ofNanos(-1_000)),
                Arguments.of(TimeUnit.Microseconds, Long.MIN_VALUE, Duration.of(Long.MIN_VALUE, ChronoUnit.MICROS)),
                Arguments.of(TimeUnit.Nanoseconds, Long.MAX_VALUE, Duration.ofNanos(Long.MAX_VALUE)),
                Arguments.of(TimeUnit.Seconds, Long.MIN_VALUE, Duration.ofSeconds(Long.MIN_VALUE)));
    }

    @ParameterizedTest
    @MethodSource("counts")
    void decode_readsTheCountInItsUnit(TimeUnit unit, long count, Duration expected) {
        // Given
        DType.Extension dtype = DurationDtype.of(unit, false);

        // When
        Duration result = SUT.decode(dtype, TestArrays.longs(count), 0);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @Test
    void decodeAll_givesNullForAnInvalidRow() {
        // Given
        DType.Extension dtype = DurationDtype.of(TimeUnit.Milliseconds, true);
        var storage = new MaskedArray(TestArrays.longs(1_500, 0, -2), TestArrays.bools(true, false, true));

        // When
        List<Duration> result = SUT.decodeAll(dtype, storage);

        // Then
        assertThat(result).isEqualTo(Arrays.asList(Duration.ofMillis(1_500), null, Duration.ofMillis(-2)));
    }
}
