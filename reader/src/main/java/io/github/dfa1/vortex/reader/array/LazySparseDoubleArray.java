package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleConsumer;

/// Lazy Sparse-encoded [DoubleArray]. See [LazySparseLongArray] for semantics.
///
/// @param dtype         logical element type
/// @param length        total logical row count
/// @param fillValue     value at every unpatched position
/// @param patchValues   values for patched positions
/// @param patchIndices  sorted absolute positions of patches
/// @param offset        starting absolute position
public record LazySparseDoubleArray(
        DType dtype, long length, double fillValue,
        DoubleArray patchValues, Array patchIndices, long offset)
        implements DoubleArray {

    @Override
    public double getDouble(long i) {
        if (patchValues == null) {
            return fillValue;
        }
        int p = SparseArrays.findPatch(patchIndices, patchValues.length(), i + offset);
        return p >= 0 ? patchValues.getDouble(p) : fillValue;
    }

    @Override
    public void forEachDouble(DoubleConsumer c) {
        long numPatches = patchValues == null ? 0 : patchValues.length();
        SparseArrays.walkPatches(patchIndices, numPatches, offset, offset + length,
                () -> c.accept(fillValue),
                p -> c.accept(patchValues.getDouble(p)));
    }

    @Override
    public double fold(double identity, DoubleBinaryOperator op) {
        double[] acc = {identity};
        forEachDouble(v -> acc[0] = op.applyAsDouble(acc[0], v));
        return acc[0];
    }

    /// Writes the fill value to every row, then each in-range patch over it: one pass plus one
    /// step per patch, as Rust decodes a sparse array, instead of a patch search per row.
    ///
    /// @param arena allocator for the output segment
    /// @return a little-endian `f64` segment of `length()` elements
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate(length * 8L, 8);
        for (long i = 0; i < length; i++) {
            dst.setAtIndex(VortexFormat.LE_DOUBLE, i, fillValue);
        }
        long numPatches = patchValues == null ? 0 : patchValues.length();
        SparseArrays.forEachPatchInRange(patchIndices, numPatches, offset, offset + length,
                (p, row) -> dst.setAtIndex(VortexFormat.LE_DOUBLE, row, patchValues.getDouble(p)));
        return dst;
    }

    /// Zero-copy truncation: patches are found by absolute position, so only the row count
    /// shrinks.
    ///
    /// @param rows number of leading rows to keep
    /// @return a length-`rows` view over the same patches
    @Override
    public Array limited(long rows) {
        return rows >= length ? this : new LazySparseDoubleArray(dtype, rows, fillValue, patchValues, patchIndices, offset);
    }
}
