package io.github.dfa1.vortex.core.model;

import java.time.temporal.ChronoUnit;

/// Time unit for timestamp values. Ordinals match Rust's `TimeUnit` enum.
public enum TimeUnit {
    /// Nanoseconds — ordinal 0.
    Nanoseconds,
    /// Microseconds — ordinal 1.
    Microseconds,
    /// Milliseconds — ordinal 2.
    Milliseconds,
    /// Seconds — ordinal 3.
    Seconds,
    /// Days — ordinal 4. Not sub-dividable; [#divisor()] throws for this value.
    Days;

    /// Returns the `TimeUnit` for the given wire tag byte.
    ///
    /// @param tag wire tag byte (unsigned ordinal)
    /// @return the corresponding `TimeUnit`
    public static TimeUnit fromTag(byte tag) {
        int i = Byte.toUnsignedInt(tag);
        return switch (i) {
            case 0 -> Nanoseconds;
            case 1 -> Microseconds;
            case 2 -> Milliseconds;
            case 3 -> Seconds;
            case 4 -> Days;
            default -> throw new IllegalArgumentException("unknown TimeUnit tag: " + i);
        };
    }

    /// Returns the number of this time unit's divisions in one second (e.g. 1_000_000_000 for nanoseconds).
    /// Throws [IllegalArgumentException] for [#Days].
    ///
    /// @return divisor for converting between this unit and seconds
    public long divisor() {
        return switch (this) {
            case Nanoseconds -> 1_000_000_000L;
            case Microseconds -> 1_000_000L;
            case Milliseconds -> 1_000L;
            case Seconds -> 1L;
            case Days -> throw new IllegalArgumentException("Days cannot be split");
        };
    }

    /// Returns the [ChronoUnit] of the same length.
    ///
    /// @return the matching `java.time` unit
    public ChronoUnit chronoUnit() {
        return switch (this) {
            case Nanoseconds -> ChronoUnit.NANOS;
            case Microseconds -> ChronoUnit.MICROS;
            case Milliseconds -> ChronoUnit.MILLIS;
            case Seconds -> ChronoUnit.SECONDS;
            case Days -> ChronoUnit.DAYS;
        };
    }
}
