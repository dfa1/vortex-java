package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.TimeDtype;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.writer.ExtensionEncoder;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Collection;

/// Write-side encoder for `vortex.duration` (Rust 0.96): converts `Collection<Duration>` to the
/// `long[]` count of the dtype's [TimeUnit] the writer accepts.
public final class DurationExtensionEncoder implements ExtensionEncoder {

    /// Singleton instance.
    public static final DurationExtensionEncoder INSTANCE = new DurationExtensionEncoder();

    private DurationExtensionEncoder() {
    }

    @Override
    public ExtensionId extensionId() {
        return ExtensionId.VORTEX_DURATION;
    }

    /// Applies Rust's `validate_dtype` rules for `vortex.duration`.
    @Override
    public void validate(DType.Extension dtype) {
        ExtensionId.VORTEX_DURATION.validate(dtype);
    }

    /// Returns the default dtype, microseconds over I64 storage; [DurationDtype#of(TimeUnit, boolean)]
    /// takes another unit.
    @Override
    public DType.Extension dtype(boolean nullable) {
        return DurationDtype.of(nullable);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Object encodeAll(DType.Extension dtype, Collection<?> values) {
        TimeUnit unit = TimeDtype.readUnit(dtype);
        Collection<Duration> typed = (Collection<Duration>) values;
        int n = typed.size();
        long[] counts = new long[n];
        boolean[] validity = new boolean[n];
        boolean anyNull = false;
        int i = 0;
        for (Duration v : typed) {
            if (v == null) {
                anyNull = true;
            } else {
                counts[i] = count(v, unit);
                validity[i] = true;
            }
            i++;
        }
        if (!anyNull) {
            return counts;
        }
        if (!dtype.nullable()) {
            throw new VortexException("null element in non-nullable vortex.duration column");
        }
        return new NullableData(counts, validity);
    }

    /// `value` as a count of `unit`, truncated toward zero below the unit as [Duration#toMillis()]
    /// truncates. [Duration#dividedBy(Duration)] is exact, so a count at the `I64` extremes converts
    /// where `seconds * perSecond + nanos` would overflow on the way.
    private static long count(Duration value, TimeUnit unit) {
        ChronoUnit chronoUnit = switch (unit) {
            case Seconds -> ChronoUnit.SECONDS;
            case Milliseconds -> ChronoUnit.MILLIS;
            case Microseconds -> ChronoUnit.MICROS;
            case Nanoseconds -> ChronoUnit.NANOS;
            case Days -> throw new VortexException("vortex.duration time unit must be finer than days");
        };
        try {
            return value.dividedBy(chronoUnit.getDuration());
        } catch (ArithmeticException e) {
            throw new VortexException(value + " does not fit an I64 count of " + unit, e);
        }
    }
}
