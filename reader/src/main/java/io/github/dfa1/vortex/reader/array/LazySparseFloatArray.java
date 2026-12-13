package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.function.DoubleBinaryOperator;

/// Lazy Sparse-encoded [FloatArray]. See [LazySparseLongArray] for semantics.
///
/// @param dtype         logical element type
/// @param length        total logical row count
/// @param fillValue     value at every unpatched position
/// @param patchValues   values for patched positions
/// @param patchIndices  sorted absolute positions of patches
/// @param offset        starting absolute position
public record LazySparseFloatArray(
        DType dtype, long length, float fillValue,
        FloatArray patchValues, Array patchIndices, long offset)
        implements FloatArray {

    @Override
    public float getFloat(long i) {
        if (patchValues == null) {
            return fillValue;
        }
        int p = SparseArrays.findPatch(patchIndices, patchValues.length(), i + offset);
        return p >= 0 ? patchValues.getFloat(p) : fillValue;
    }

    @Override
    public double fold(double identity, DoubleBinaryOperator op) {
        double[] acc = {identity};
        long numPatches = patchValues == null ? 0 : patchValues.length();
        SparseArrays.walkPatches(patchIndices, numPatches, offset, offset + length,
                () -> acc[0] = op.applyAsDouble(acc[0], fillValue),
                p -> acc[0] = op.applyAsDouble(acc[0], patchValues.getFloat(p)));
        return acc[0];
    }

    /// Writes the fill value to every row, then each in-range patch over it: one pass plus one
    /// step per patch, as Rust decodes a sparse array, instead of a patch search per row.
    ///
    /// @param arena allocator for the output segment
    /// @return a little-endian `f32` segment of `length()` elements
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate(length * 4L, 4);
        for (long i = 0; i < length; i++) {
            dst.setAtIndex(VortexFormat.LE_FLOAT, i, fillValue);
        }
        long numPatches = patchValues == null ? 0 : patchValues.length();
        SparseArrays.forEachPatchInRange(patchIndices, numPatches, offset, offset + length,
                (p, row) -> dst.setAtIndex(VortexFormat.LE_FLOAT, row, patchValues.getFloat(p)));
        return dst;
    }

    /// Zero-copy truncation: patches are found by absolute position, so only the row count
    /// shrinks.
    ///
    /// @param rows number of leading rows to keep
    /// @return a length-`rows` view over the same patches
    @Override
    public Array limited(long rows) {
        return rows >= length ? this : new LazySparseFloatArray(dtype, rows, fillValue, patchValues, patchIndices, offset);
    }
}
