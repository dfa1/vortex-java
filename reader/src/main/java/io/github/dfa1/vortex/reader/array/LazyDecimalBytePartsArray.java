package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.error.VortexException;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// Lazy `vortex.decimal_byte_parts` reassembly.
///
/// The encoding stores its mantissa as a signed most significant part (`msp`), followed in
/// `vortex.decimal_byte_parts.v2` by one to three unsigned 64-bit lower parts, most significant
/// first, each a 64-bit window of the value: the unscaled value is `msp * 2^(64 k)` plus each lower
/// part at its window, `k` the lower part count. `v1` has no lower parts. [#getDecimal(long)] reads
/// one cell from the children and combines it with the parent dtype's scale to produce a
/// [BigDecimal] on demand — no buffer materialization occurs at construction time.
///
/// @param dtype      the parent [DType.Decimal] dtype (precision + scale + nullable)
/// @param length     total logical row count
/// @param msp        child array holding the most-significant integer part of the mantissa
/// @param lowerParts the unsigned 64-bit lower parts, most significant first; empty for `v1`
public record LazyDecimalBytePartsArray(DType dtype, long length, Array msp, List<Array> lowerParts)
        implements DecimalArray {

    private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

    /// Normalizes `lowerParts` to an immutable copy.
    public LazyDecimalBytePartsArray {
        lowerParts = List.copyOf(lowerParts);
    }

    /// A byte-parts array with no lower parts (`v1`).
    ///
    /// @param dtype  the parent [DType.Decimal] dtype
    /// @param length total logical row count
    /// @param msp    child array holding the mantissa
    public LazyDecimalBytePartsArray(DType dtype, long length, Array msp) {
        this(dtype, length, msp, List.of());
    }

    /// Reads cell `i` as a [BigDecimal] with the parent dtype's scale.
    ///
    /// @param i row index, `0 <= i < length()`
    /// @return decoded `BigDecimal`
    /// @throws VortexException             if the dtype isn't a [DType.Decimal] or the
    ///                                     mantissa cell is null
    /// @throws IndexOutOfBoundsException if `i` is outside `[0, length())`
    public BigDecimal getDecimal(long i) {
        Objects.checkIndex(i, length);
        if (!(dtype instanceof DType.Decimal d)) {
            throw new VortexException("LazyDecimalBytePartsArray: non-decimal dtype " + dtype);
        }
        BigInteger mantissa = DecimalBytePartsArrays.readMantissa(msp, i);
        for (Array part : lowerParts) {
            long bits = DecimalBytePartsArrays.readMantissaLong(part, i);
            BigInteger unsigned = BigInteger.valueOf(bits);
            if (bits < 0) {
                unsigned = unsigned.add(TWO_64);
            }
            mantissa = mantissa.shiftLeft(64).add(unsigned);
        }
        return new BigDecimal(mantissa, d.scale());
    }

    /// Reads the mantissa child at its own width, without a [java.math.BigInteger], when there
    /// are no lower parts.
    ///
    /// @param i row index, `0 <= i < length()`
    /// @return the unscaled value at `i`
    /// @throws ArithmeticException if the value with its lower parts does not fit a `long`
    @Override
    public long getUnscaledLong(long i) {
        Objects.checkIndex(i, length);
        if (!lowerParts.isEmpty()) {
            return getDecimal(i).unscaledValue().longValueExact();
        }
        return DecimalBytePartsArrays.readMantissaLong(msp, i);
    }

    @Override
    public Array limited(long rows) {
        List<Array> limitedParts = new ArrayList<>(lowerParts.size());
        for (Array part : lowerParts) {
            limitedParts.add(Array.limited(part, rows));
        }
        return new LazyDecimalBytePartsArray(dtype, rows, Array.limited(msp, rows), limitedParts);
    }

    /// Always throws: the byte-parts layout reassembles its mantissa from a child
    /// column on demand and has no single contiguous primary segment.
    ///
    /// @param arena unused
    /// @return never returns
    /// @throws VortexException always
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        throw new VortexException("LazyDecimalBytePartsArray has no primary segment");
    }
}
