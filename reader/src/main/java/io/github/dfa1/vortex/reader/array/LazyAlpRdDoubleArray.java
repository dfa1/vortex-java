package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleConsumer;

/// Lazy ALP-RD-encoded [DoubleArray].
///
/// ALP-RD splits each f64 into a "left" u16 dictionary code and a "right" u64 payload
/// (the low `rightBitWidth` bits of the original bit pattern). Reconstruction is
/// `Double.longBitsToDouble((dict[left[i]] << rightBitWidth) | right[i])`. A small
/// patches table overrides the dict lookup at specific absolute indices for outlier
/// values that don't compress through the dictionary.
///
/// `getDouble(i)` resolves on demand: read left/right children, dispatch through
/// dict (or patch if `i + patchOffset` hits a patch index), shift+or, then bits-to-double.
///
/// @param dtype            logical element type
/// @param length           total logical row count
/// @param dict             small u16 dictionary lookup table (length typically ≤ 16)
/// @param rightBitWidth    bit width of the right payload
/// @param leftArr          per-row u16 dict codes
/// @param rightArr         per-row u64 right payloads (raw bits)
/// @param patchIndices     sorted absolute indices of patched rows (or `null` when no patches)
/// @param patchLeftValues  actual left u16 values for patched rows; aligned with
///                         `patchIndices`
/// @param patchOffset      absolute origin subtracted from row positions before patch lookup
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
public record LazyAlpRdDoubleArray(
        DType dtype, long length,
        short[] dict, int rightBitWidth,
        ShortArray leftArr, LongArray rightArr,
        Array patchIndices, short[] patchLeftValues, long patchOffset)
        implements DoubleArray {

    @Override
    public double getDouble(long i) {
        return combine(lookupLeft(i), rightArr.getLong(i));
    }

    /// One pass over the rows with a cursor on the next patch, instead of a patch search per row.
    ///
    /// @param c consumer receiving each value in row order
    @Override
    public void forEachDouble(DoubleConsumer c) {
        long np = numPatches();
        int p = SparseArrays.findFirstAtOrAfter(patchIndices, np, patchOffset);
        long next = SparseArrays.patchRow(patchIndices, np, p, patchOffset, -1);
        for (long i = 0; i < length; i++) {
            int left;
            if (i == next) {
                left = patchLeftValues[p++];
                next = SparseArrays.patchRow(patchIndices, np, p, patchOffset, i);
            } else {
                left = dictLeft(i);
            }
            c.accept(combine(left, rightArr.getLong(i)));
        }
    }

    @Override
    public double fold(double identity, DoubleBinaryOperator op) {
        double[] acc = {identity};
        forEachDouble(v -> acc[0] = op.applyAsDouble(acc[0], v));
        return acc[0];
    }

    /// Decodes every row through the dictionary, then overwrites the patched rows: one pass plus
    /// one step per patch, as Rust decodes ALP-RD, instead of a patch search per row.
    ///
    /// @param arena allocator for the output segment
    /// @return a little-endian `f64` segment of `length()` elements
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate(length * 8L, 8);
        for (long i = 0; i < length; i++) {
            dst.setAtIndex(VortexFormat.LE_DOUBLE, i, combine(dictLeft(i), rightArr.getLong(i)));
        }
        SparseArrays.forEachPatchInRange(patchIndices, numPatches(), patchOffset, patchOffset + length,
                (p, row) -> dst.setAtIndex(VortexFormat.LE_DOUBLE, row, combine(patchLeftValues[p], rightArr.getLong(row))));
        return dst;
    }

    private double combine(int left, long rightBits) {
        return Double.longBitsToDouble((((long) (left & 0xFFFF)) << rightBitWidth) | rightBits);
    }

    /// Zero-copy truncation: patches are found by absolute position and the children are read by
    /// row, so only the row count shrinks.
    ///
    /// @param rows number of leading rows to keep
    /// @return a length-`rows` view over the same children and patches
    @Override
    public Array limited(long rows) {
        return rows >= length ? this : new LazyAlpRdDoubleArray(dtype, rows, dict, rightBitWidth,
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
