package io.github.dfa1.vortex.core.model;

/// Static factories for `vortex.duration` extension dtypes, Rust 0.96's `Duration`: a signed
/// `I64` count of the [TimeUnit] in the metadata ([TimeUnitMetadata]), any unit finer than days.
public final class DurationDtype {

    private DurationDtype() {
    }

    /// Default dtype: microseconds, which spans ±292,000 years where nanoseconds span ±292.
    ///
    /// @param nullable whether the column allows nulls
    /// @return matching extension dtype
    public static DType.Extension of(boolean nullable) {
        return of(TimeUnit.Microseconds, nullable);
    }

    /// Returns the extension dtype for the given [TimeUnit].
    ///
    /// @param unit     the unit the storage counts
    /// @param nullable whether the column allows nulls
    /// @return matching extension dtype
    /// @throws IllegalArgumentException if `unit` is [TimeUnit#Days]
    public static DType.Extension of(TimeUnit unit, boolean nullable) {
        if (unit == TimeUnit.Days) {
            throw new IllegalArgumentException("vortex.duration time unit must be finer than days");
        }
        return new DType.Extension(
                ExtensionId.VORTEX_DURATION,
                new DType.Primitive(PType.I64, nullable),
                new TimeUnitMetadata(unit),
                nullable);
    }
}
