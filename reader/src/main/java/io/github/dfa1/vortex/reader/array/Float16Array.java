package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;

/// [Array] for F16 (IEEE 754 half-precision) columns.
///
/// Wire format: little-endian shorts (2 bytes/element). Element access widens
/// to `float` via [Float#float16ToFloat]. The default impl is
/// [MaterializedFloat16Array], a buffer-backed record returned when an
/// encoding decoder either materializes values eagerly or has no lazy
/// variant of its own.
public non-sealed interface Float16Array extends Array {

    /// Returns the element at the given index widened to a single-precision float.
    ///
    /// @param i zero-based index (must be in `[0, length())`)
    /// @return the half-precision value at position `i` converted to `float`
    float getFloat(long i);

    /// Scalar fallback: narrows every element read through [#getFloat(long)] back into a fresh
    /// little-endian segment: a value widened from F16 narrows back to the same bits. Buffer-backed
    /// and lazy variants override with a zero-copy or bit-level path.
    ///
    /// @param arena allocator for the output segment
    /// @return a little-endian `f16` segment of `length()` elements
    @Override
    default MemorySegment materialize(SegmentAllocator arena) {
        long n = length();
        MemorySegment dst = arena.allocate(n * 2L, 2);
        for (long i = 0; i < n; i++) {
            dst.setAtIndex(VortexFormat.LE_SHORT, i, Float.floatToFloat16(getFloat(i)));
        }
        return dst;
    }
}
