package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;

/// Lazy Sparse-encoded [BoolArray]. See [LazySparseLongArray] for semantics.
///
/// @param dtype         logical Bool type
/// @param length        total logical row count
/// @param fillValue     value at every unpatched position (typically `false`)
/// @param patchValues   boolean values for patched positions
/// @param patchIndices  sorted absolute positions of patches
/// @param offset        starting absolute position
public record LazySparseBoolArray(
        DType dtype, long length, boolean fillValue,
        BoolArray patchValues, Array patchIndices, long offset)
        implements BoolArray {

    @Override
    public boolean getBoolean(long i) {
        int p = SparseArrays.findPatch(patchIndices, patchValues.length(), i + offset);
        return p >= 0 ? patchValues.getBoolean(p) : fillValue;
    }

    @Override
    public void forEachBoolean(BooleanConsumer c) {
        long numPatches = patchValues.length();
        SparseArrays.walkPatches(patchIndices, numPatches, offset, offset + length,
                () -> c.accept(fillValue),
                p -> c.accept(patchValues.getBoolean(p)));
    }

    /// Fills the bitmap with the fill value, then sets or clears each in-range patch's bit: one
    /// pass plus one step per patch, as Rust decodes a sparse array, instead of a callback per row.
    ///
    /// @param arena allocator for the output bitmap
    /// @return an LSB-first bitmap of `length()` bits, padding bits clear
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        long bytes = (length + 7) >>> 3;
        MemorySegment dst = arena.allocate(bytes);
        if (fillValue && bytes > 0) {
            dst.fill((byte) 0xFF);
            int tail = (int) (length & 7);
            if (tail != 0) {
                dst.set(ValueLayout.JAVA_BYTE, bytes - 1, (byte) ((1 << tail) - 1));
            }
        }
        SparseArrays.forEachPatchInRange(patchIndices, patchValues.length(), offset, offset + length,
                (p, row) -> {
                    long at = row >>> 3;
                    int bit = 1 << (row & 7);
                    int cur = dst.get(ValueLayout.JAVA_BYTE, at);
                    int next = patchValues.getBoolean(p) ? cur | bit : cur & ~bit;
                    dst.set(ValueLayout.JAVA_BYTE, at, (byte) next);
                });
        return dst;
    }
}
