package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;

/// Sliced view over a [Float16Array]: `getFloat(i) = inner.getFloat(i + offset)`.
///
/// @param dtype  logical element type
/// @param length number of logical elements in this slice
/// @param inner  underlying half-precision array
/// @param offset starting index into `inner`
public record OffsetFloat16Array(DType dtype, long length, Float16Array inner, long offset)
        implements Float16Array, OffsetView {

    @Override
    public float getFloat(long i) {
        return inner.getFloat(i + offset);
    }

    @Override
    public Array limited(long rows) {
        return new OffsetFloat16Array(dtype, rows, inner, offset);
    }

    /// Zero-copy over a flat inner buffer (see `OffsetArrays#window`), else the per-row default.
    ///
    /// @param arena allocator for the per-row fallback
    /// @return the window's little-endian half-precision values
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        return OffsetArrays.window(inner, offset, length, 2).orElseGet(() -> Float16Array.super.materialize(arena));
    }
}
