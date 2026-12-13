package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.function.LongBinaryOperator;
import java.util.function.LongConsumer;

/// Lazy Sparse-encoded [LongArray]: `getLong(i) = patches[binSearch(i + offset)]
/// or fillValue`. The `patchIndices` array is typed as [Array] because the
/// indices ptype varies — backed by one of [ByteArray], [ShortArray],
/// [IntArray], [LongArray].
///
/// `forEachLong` / `fold` walk the patches in order, emitting `fillValue`
/// for runs of unpatched positions — O(numPatches) binary-search-equivalent steps plus
/// `length` emissions, not O(length × log(numPatches)).
///
/// @param dtype         logical element type
/// @param length        total logical row count
/// @param fillValue     value at every unpatched position
/// @param patchValues   values for patched positions; length = `numPatches`
/// @param patchIndices  sorted absolute positions of patches; length = `numPatches`
/// @param offset        starting absolute position; logical row `i` maps to
///                      absolute `i + offset`
public record LazySparseLongArray(
        DType dtype, long length, long fillValue,
        LongArray patchValues, Array patchIndices, long offset)
        implements LongArray {

    @Override
    public long getLong(long i) {
        if (patchValues == null) {
            return fillValue;
        }
        int p = SparseArrays.findPatch(patchIndices, patchValues.length(), i + offset);
        return p >= 0 ? patchValues.getLong(p) : fillValue;
    }

    @Override
    public void forEachLong(LongConsumer c) {
        long numPatches = patchValues == null ? 0 : patchValues.length();
        SparseArrays.walkPatches(patchIndices, numPatches, offset, offset + length,
                () -> c.accept(fillValue),
                p -> c.accept(patchValues.getLong(p)));
    }

    @Override
    public long fold(long identity, LongBinaryOperator op) {
        long[] acc = {identity};
        forEachLong(v -> acc[0] = op.applyAsLong(acc[0], v));
        return acc[0];
    }

    /// Writes the fill value to every row, then each in-range patch over it: one pass plus one
    /// step per patch, as Rust decodes a sparse array, instead of a callback per row.
    ///
    /// @param arena allocator for the output segment
    /// @return a little-endian `i64`/`u64` segment of `length()` elements
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate(length * 8L, 8);
        for (long i = 0; i < length; i++) {
            dst.setAtIndex(VortexFormat.LE_LONG, i, fillValue);
        }
        long numPatches = patchValues == null ? 0 : patchValues.length();
        SparseArrays.forEachPatchInRange(patchIndices, numPatches, offset, offset + length,
                (p, row) -> dst.setAtIndex(VortexFormat.LE_LONG, row, patchValues.getLong(p)));
        return dst;
    }
}
