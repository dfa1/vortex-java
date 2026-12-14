package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;

import java.util.function.IntConsumer;
import java.util.function.LongBinaryOperator;
import java.util.function.LongToIntFunction;

/// Package-private helpers shared by the `LazySparseXxxArray` records.
///
/// Centralizes:
/// - the patch-indices array-type switch in [#readPatchIdx(Array, long)] so all six
///   records agree on supported patch-index Array types (U8/U16/U32/U64 backed by
///   [ByteArray]/[ShortArray]/[IntArray]/[LongArray]);
/// - the two binary-search variants used by scalar / sequential accessors:
///   [#findPatch(Array, long, long)] for exact hit-or-miss and
///   [#findFirstAtOrAfter(Array, long, long)] for the forEach run-walker; and
/// - [#walkPatches(Array, long, long, long, Runnable, IntConsumer)] for sequential
///   traversal shared by the typed forEach variants, and
///   [#forEachPatchInRange(Array, long, long, long, PatchSink)] for the scatter pass of a bulk
///   materialize.
final class SparseArrays {

    private SparseArrays() {
    }

    /// Reads patch-index `k` from `idxArr` as an unsigned long.
    static long readPatchIdx(Array idxArr, long k) {
        return switch (idxArr) {
            case ByteArray ba -> Byte.toUnsignedLong(ba.getByte(k));
            case ShortArray sa -> Short.toUnsignedLong(sa.getShort(k));
            case IntArray ia -> Integer.toUnsignedLong(ia.getInt(k));
            case LongArray la -> la.getLong(k);
            default -> throw new VortexException(
                    "Sparse patch-indices: unsupported array type: " + idxArr.getClass().getSimpleName());
        };
    }

    /// Returns the index of the patch whose stored position equals `absPos`, or
    /// `-1` if no such patch exists. Binary searches over `[0, numPatches)`.
    static int findPatch(Array idxArr, long numPatches, long absPos) {
        int lo = 0;
        int hi = (int) numPatches - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            long v = readPatchIdx(idxArr, mid);
            if (v == absPos) {
                return mid;
            }
            if (v < absPos) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return -1;
    }

    /// Returns the smallest index `k` such that `idxArr[k] >= absPos`, or
    /// `(int) numPatches` when no such `k` exists. Used by the forEach
    /// run-walker to locate the first patch that could fall inside the iteration range.
    static int findFirstAtOrAfter(Array idxArr, long numPatches, long absPos) {
        int lo = 0;
        int hi = (int) numPatches;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (readPatchIdx(idxArr, mid) < absPos) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /// Walks all positions in `[absStart, absEnd)`, calling `fillSlot` for each fill
    /// position and `patchSlot` (with patch index `p`) for each patch in range.
    ///
    /// @param patchIndices sorted absolute patch positions
    /// @param numPatches   number of patches
    /// @param absStart     inclusive start of the output range
    /// @param absEnd       exclusive end of the output range
    /// @param fillSlot     invoked once per fill position
    /// @param patchSlot    invoked with patch index `p` for each in-range patch
    static void walkPatches(Array patchIndices, long numPatches, long absStart, long absEnd,
            Runnable fillSlot, IntConsumer patchSlot) {
        int p = findFirstAtOrAfter(patchIndices, numPatches, absStart);
        long pos = absStart;
        while (pos < absEnd && p < numPatches) {
            long patchAbs = readPatchIdx(patchIndices, p);
            if (patchAbs >= absEnd) {
                break;
            }
            requireAscending(patchAbs, p, pos);
            for (long r = pos; r < patchAbs; r++) {
                fillSlot.run();
            }
            patchSlot.accept(p);
            pos = patchAbs + 1;
            p++;
        }
        for (long r = pos; r < absEnd; r++) {
            fillSlot.run();
        }
    }

    /// Receives one in-range patch from [#forEachPatchInRange(Array, long, long, long, PatchSink)].
    @FunctionalInterface
    interface PatchSink {

        /// Accepts patch `p`, which lands on output row `row`.
        ///
        /// @param p   the patch index, into the patch values
        /// @param row the output row, `patchIndex - absStart`, in `[0, absEnd - absStart)`
        void accept(int p, long row);
    }

    /// [#forEachPatchInRange(Array, long, long, long, PatchSink)] over the `length` rows of a sparse
    /// array starting at absolute position `offset`, whose patch values may be `null` (no patches).
    ///
    /// @param patchIndices sorted absolute patch positions
    /// @param patchValues  the patch values, or `null` when the array has none
    /// @param offset       absolute position of the first row
    /// @param length       number of rows
    /// @param sink         invoked with each in-range patch and its output row
    /// @throws VortexException if the patch indices are not strictly ascending
    static void forEachPatchInRange(Array patchIndices, Array patchValues, long offset, long length, PatchSink sink) {
        long numPatches = patchValues == null ? 0 : patchValues.length();
        forEachPatchInRange(patchIndices, numPatches, offset, offset + length, sink);
    }

    /// Visits every patch whose absolute position lies in `[absStart, absEnd)`, once each and in
    /// order, without touching the fill positions: the scatter half of a bulk decode that first
    /// writes the fill value (or the unpatched decode) to every row, as Rust's sparse and ALP-RD
    /// decoders do. Costs a binary search plus one step per in-range patch.
    ///
    /// @param patchIndices sorted absolute patch positions
    /// @param numPatches   number of patches
    /// @param absStart     inclusive start of the output range
    /// @param absEnd       exclusive end of the output range
    /// @param sink         invoked with each in-range patch and its output row
    /// @throws VortexException if the patch indices are not strictly ascending
    static void forEachPatchInRange(Array patchIndices, long numPatches, long absStart, long absEnd,
            PatchSink sink) {
        int p = findFirstAtOrAfter(patchIndices, numPatches, absStart);
        long pos = absStart;
        for (; p < numPatches; p++) {
            long patchAbs = readPatchIdx(patchIndices, p);
            if (patchAbs >= absEnd) {
                break;
            }
            requireAscending(patchAbs, p, pos);
            sink.accept(p, patchAbs - absStart);
            pos = patchAbs + 1;
        }
    }

    /// The output row of patch `p`, for a row loop that keeps a cursor on the next patch instead of
    /// searching per row: `Long.MAX_VALUE` once the patches run out, so the loop's `i == next` never
    /// matches again.
    ///
    /// @param patchIndices sorted absolute patch positions (may be `null` when `numPatches == 0`)
    /// @param numPatches   number of patches
    /// @param p            the patch to locate
    /// @param origin       the absolute position of output row 0
    /// @param prevRow      the output row of patch `p - 1`, or `-1` for the first patch
    /// @return the output row of patch `p`, or `Long.MAX_VALUE` when `p >= numPatches`
    /// @throws VortexException if the patch indices are not strictly ascending
    static long patchRow(Array patchIndices, long numPatches, int p, long origin, long prevRow) {
        if (p >= numPatches) {
            return Long.MAX_VALUE;
        }
        long patchAbs = readPatchIdx(patchIndices, p);
        requireAscending(patchAbs, p, origin + prevRow + 1);
        return patchAbs - origin;
    }

    /// Rejects patch `p` at `patchAbs` when it lies before `pos`, the position just past the
    /// previous patch. `patchIndices` is wire-supplied and untrusted, and the format requires it
    /// sorted ascending: [#findFirstAtOrAfter(Array, long, long)]'s binary search assumes it, and
    /// every walker advances to `patchAbs + 1` on each patch. A patch going backwards would re-cover
    /// emitted rows, or land outside the output range, as a raw IndexOutOfBoundsException rather
    /// than a VortexException (ADR 0003). Called once per patch, not per row.
    private static void requireAscending(long patchAbs, int p, long pos) {
        if (patchAbs < pos) {
            throw new VortexException(
                    "Sparse patch indices not sorted: index " + patchAbs + " at patch " + p
                            + " precedes position " + pos);
        }
    }

    /// Resolves the int value at absolute position `absPos`: the patch value when a
    /// patch lands there, otherwise `fillInt`. Shared by the byte/short/int sparse
    /// records whose `getInt` differs only in the patch-value accessor.
    ///
    /// @param patchIndices sorted absolute patch positions (may be `null` when `numPatches == 0`)
    /// @param numPatches   number of patches; `0` for a no-patch array
    /// @param absPos       absolute position to resolve
    /// @param patchGetInt  reads patch value `p` as an int
    /// @param fillInt      value at unpatched positions
    /// @return the resolved int value
    static int patchedInt(Array patchIndices, long numPatches, long absPos,
            LongToIntFunction patchGetInt, int fillInt) {
        int p = findPatch(patchIndices, numPatches, absPos);
        return p >= 0 ? patchGetInt.applyAsInt(p) : fillInt;
    }

    /// Folds the int view of a sparse range, emitting `fillInt` for unpatched
    /// positions and the patch value for patched ones. Shared by the byte/short/int
    /// sparse records.
    ///
    /// @param patchIndices sorted absolute patch positions (may be `null` when `numPatches == 0`)
    /// @param numPatches   number of patches; `0` for a no-patch array
    /// @param offset       starting absolute position
    /// @param length       logical row count
    /// @param patchGetInt  reads patch value `p` as an int
    /// @param fillInt      value at unpatched positions
    /// @param identity     initial accumulator
    /// @param op           reduction operator
    /// @return the accumulated result
    static long foldInt(Array patchIndices, long numPatches, long offset, long length,
            LongToIntFunction patchGetInt, int fillInt, long identity, LongBinaryOperator op) {
        long[] acc = {identity};
        walkPatches(patchIndices, numPatches, offset, offset + length,
                () -> acc[0] = op.applyAsLong(acc[0], fillInt),
                p -> acc[0] = op.applyAsLong(acc[0], patchGetInt.applyAsInt(p)));
        return acc[0];
    }
}
