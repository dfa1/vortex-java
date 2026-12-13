package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.function.DoubleBinaryOperator;

/// Lazy ALP-RD-encoded [FloatArray]. See [LazyAlpRdDoubleArray] for the
/// dict + right + patches reconstruction model. The right payload is u32 instead of
/// u64 and the result is reinterpreted via [Float#intBitsToFloat].
///
/// @param dtype            logical element type
/// @param length           total logical row count
/// @param dict             small u16 dictionary lookup table
/// @param rightBitWidth    bit width of the right payload
/// @param leftArr          per-row u16 dict codes
/// @param rightArr         per-row u32 right payloads (raw bits)
/// @param patchIndices     sorted absolute indices of patched rows (or `null`)
/// @param patchLeftValues  actual left u16 values for patched rows
/// @param patchOffset      absolute origin subtracted from row positions before patch lookup
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
public record LazyAlpRdFloatArray(
        DType dtype, long length,
        short[] dict, int rightBitWidth,
        ShortArray leftArr, IntArray rightArr,
        Array patchIndices, short[] patchLeftValues, long patchOffset)
        implements FloatArray {

    @Override
    public float getFloat(long i) {
        return combine(lookupLeft(i), rightArr.getInt(i));
    }

    @Override
    public double fold(double identity, DoubleBinaryOperator op) {
        long np = numPatches();
        int p = SparseArrays.findFirstAtOrAfter(patchIndices, np, patchOffset);
        long next = SparseArrays.patchRow(patchIndices, np, p, patchOffset, -1);
        double acc = identity;
        for (long i = 0; i < length; i++) {
            int left;
            if (i == next) {
                left = patchLeftValues[p++];
                next = SparseArrays.patchRow(patchIndices, np, p, patchOffset, i);
            } else {
                left = dictLeft(i);
            }
            acc = op.applyAsDouble(acc, combine(left, rightArr.getInt(i)));
        }
        return acc;
    }

    /// Decodes every row through the dictionary, then overwrites the patched rows: one pass plus
    /// one step per patch, as Rust decodes ALP-RD, instead of a patch search per row.
    ///
    /// @param arena allocator for the output segment
    /// @return a little-endian `f32` segment of `length()` elements
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate(length * 4L, 4);
        for (long i = 0; i < length; i++) {
            dst.setAtIndex(VortexFormat.LE_FLOAT, i, combine(dictLeft(i), rightArr.getInt(i)));
        }
        SparseArrays.forEachPatchInRange(patchIndices, numPatches(), patchOffset, patchOffset + length,
                (p, row) -> dst.setAtIndex(VortexFormat.LE_FLOAT, row, combine(patchLeftValues[p], rightArr.getInt(row))));
        return dst;
    }

    private float combine(int left, int rightBits) {
        return Float.intBitsToFloat(((left & 0xFFFF) << rightBitWidth) | rightBits);
    }

    /// Zero-copy truncation: patches are found by absolute position and the children are read by
    /// row, so only the row count shrinks.
    ///
    /// @param rows number of leading rows to keep
    /// @return a length-`rows` view over the same children and patches
    @Override
    public Array limited(long rows) {
        return rows >= length ? this : new LazyAlpRdFloatArray(dtype, rows, dict, rightBitWidth,
                leftArr, rightArr, patchIndices, patchLeftValues, patchOffset);
    }

    private long numPatches() {
        return patchIndices == null ? 0 : patchLeftValues.length;
    }

    private int lookupLeft(long i) {
        int p = SparseArrays.findPatch(patchIndices, numPatches(), i + patchOffset);
        return p >= 0 ? patchLeftValues[p] : dictLeft(i);
    }

    private int dictLeft(long i) {
        return dict[Short.toUnsignedInt(leftArr.getShort(i))];
    }
}
