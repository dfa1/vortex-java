package io.github.dfa1.vortex.reader.extension;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.MaskedArray;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/// `vortex.duration` (Rust 0.96): a signed `I64` count of the `TimeUnit` recorded in the metadata
/// byte, any unit finer than days.
public final class DurationExtensionDecoder implements ExtensionDecoder<Duration> {

    /// Singleton instance.
    public static final DurationExtensionDecoder INSTANCE = new DurationExtensionDecoder();

    private DurationExtensionDecoder() {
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

    @Override
    public Class<Duration> domainType() {
        return Duration.class;
    }

    /// Returns the default dtype, microseconds over I64 storage; `DurationDtype.of(TimeUnit, boolean)`
    /// takes another unit.
    @Override
    public DType.Extension dtype(boolean nullable) {
        return DurationDtype.of(nullable);
    }

    /// Decodes the duration at row `i`. Every count is valid, as in Rust: an `I64` of seconds,
    /// milliseconds, microseconds or nanoseconds always fits a [Duration].
    ///
    /// @param ext     declared extension dtype carrying the `TimeUnit` byte
    /// @param storage `I64` storage
    /// @param i       row index, `0 <= i < storage.length()`
    /// @return decoded duration
    /// @throws VortexException if the metadata unit is `Days` or storage isn't an integer
    ///         primitive
    public Duration decode(DType.Extension ext, Array storage, long i) {
        ExtensionStorage.checkBounds(i, storage.length());
        long raw = ExtensionStorage.epochInteger(storage, i);
        return switch (ExtensionStorage.readUnit(ext)) {
            case Seconds -> Duration.ofSeconds(raw);
            case Milliseconds -> Duration.ofMillis(raw);
            case Microseconds -> Duration.of(raw, ChronoUnit.MICROS);
            case Nanoseconds -> Duration.ofNanos(raw);
            case Days -> throw new VortexException("vortex.duration time unit must be finer than days");
        };
    }

    /// Decodes every row of `storage` into a list of durations. [MaskedArray] storage yields `null`
    /// at invalid positions instead of throwing.
    ///
    /// @param ext     declared extension dtype carrying the unit
    /// @param storage `I64` storage array (optionally wrapped in `MaskedArray`)
    /// @return list of decoded durations in row order; `null` entries mark invalid rows
    @Override
    public List<Duration> decodeAll(DType.Extension ext, Array storage) {
        int n = IoBounds.toIntSize(storage.length());
        List<Duration> out = new ArrayList<>(n);
        if (storage instanceof MaskedArray masked) {
            for (int i = 0; i < n; i++) {
                out.add(masked.isValid(i) ? decode(ext, masked.inner(), i) : null);
            }
            return out;
        }
        for (int i = 0; i < n; i++) {
            out.add(decode(ext, storage, i));
        }
        return out;
    }
}
