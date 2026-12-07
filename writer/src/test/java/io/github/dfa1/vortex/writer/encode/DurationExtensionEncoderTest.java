package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.TimeUnit;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DurationExtensionEncoderTest {

    private static final DurationExtensionEncoder SUT = DurationExtensionEncoder.INSTANCE;

    @Test
    void identity_isVortexDurationInMicrosecondsByDefault() {
        // Given / When / Then
        assertThat(SUT.extensionId()).isEqualTo(ExtensionId.VORTEX_DURATION);
        assertThat(SUT.dtype(false)).isEqualTo(DurationDtype.of(TimeUnit.Microseconds, false));
    }

    @Test
    void encodeAll_countsEachUnitAndTruncatesTowardZero() {
        // Given: a negative duration finer than the unit, which truncates toward zero as
        // Duration#toMillis does, and the nanosecond extreme, whose floor seconds times 10^9 is past
        // I64 on the way although the count fits
        List<Duration> values = List.of(Duration.ofMillis(-1_500), Duration.ofNanos(-1), Duration.ofNanos(Long.MIN_VALUE));

        // When
        long[] millis = (long[]) SUT.encodeAll(DurationDtype.of(TimeUnit.Milliseconds, false), values);
        long[] nanos = (long[]) SUT.encodeAll(DurationDtype.of(TimeUnit.Nanoseconds, false), values);

        // Then
        assertThat(millis).containsExactly(-1_500L, 0L, Long.MIN_VALUE / 1_000_000);
        assertThat(nanos).containsExactly(-1_500_000_000L, -1L, Long.MIN_VALUE);
    }

    @Test
    void encodeAll_marksNullsInANullableColumn() {
        // Given
        List<Duration> values = Arrays.asList(Duration.ofSeconds(3), null);

        // When
        NullableData result = (NullableData) SUT.encodeAll(DurationDtype.of(TimeUnit.Seconds, true), values);

        // Then
        assertThat((long[]) result.values()).containsExactly(3L, 0L);
        assertThat(result.validity()).containsExactly(true, false);
    }

    @Test
    void encodeAll_rejectsANullInANonNullableColumn() {
        // Given
        List<Duration> values = Arrays.asList(Duration.ZERO, null);

        // When / Then
        assertThatThrownBy(() -> SUT.encodeAll(DurationDtype.of(TimeUnit.Seconds, false), values))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("non-nullable vortex.duration");
    }

    @Test
    void encodeAll_rejectsADurationPastAnI64Count() {
        // Given: Long.MAX_VALUE seconds in nanoseconds
        List<Duration> values = List.of(Duration.ofSeconds(Long.MAX_VALUE));

        // When / Then
        assertThatThrownBy(() -> SUT.encodeAll(DurationDtype.of(TimeUnit.Nanoseconds, false), values))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("does not fit an I64 count of Nanoseconds");
    }
}
