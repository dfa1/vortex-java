package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.math.BigDecimal;

/// A `vortex.widen` decimal: the values of a narrower-precision child at the same scale, read under
/// the parent's wider decimal dtype. Every value of the child is a value of the parent, so reads
/// pass straight through.
///
/// @param dtype  the parent decimal dtype
/// @param values the narrower child's values
public record WidenedDecimalArray(DType dtype, DecimalArray values) implements DecimalArray {

    @Override
    public long length() {
        return values.length();
    }

    @Override
    public BigDecimal getDecimal(long i) {
        return values.getDecimal(i);
    }

    @Override
    public long getUnscaledLong(long i) {
        return values.getUnscaledLong(i);
    }

    @Override
    public Array limited(long rows) {
        return new WidenedDecimalArray(dtype, (DecimalArray) Array.limited(values, rows));
    }

    /// Always throws: the child's buffer, if it has one, holds the narrower width, not the
    /// parent's.
    ///
    /// @param arena unused
    /// @return never returns
    /// @throws VortexException always
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        throw new VortexException("WidenedDecimalArray has no primary segment at the parent's width");
    }
}
