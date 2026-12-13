package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// Row windows: the rows `[offset, offset + length)` of another array as a zero-copy view, as Rust's
/// `slice`. A scan decodes a chunk once and cuts it into the windows it spans this way when columns
/// chunk on different boundaries. Leaf arrays become offset views, a dictionary slices its codes and
/// keeps its pool, and composite arrays slice their children; [SelectedArrays] is the same
/// recursion for a row mask.
public final class SlicedArrays {

    private SlicedArrays() {
    }

    /// The rows `[offset, offset + length)` of `full`.
    ///
    /// @param full   the array to slice
    /// @param offset the first row of the window
    /// @param length the rows in the window
    /// @param dtype  the dtype of the window's leaf views, `full`'s column dtype
    /// @return a `length`-row view of `full`
    /// @throws VortexException if `full`'s array type has no slice
    public static Array slice(Array full, long offset, long length, DType dtype) {
        Optional<Array> rebuilt = RowAlignedArrays.map(full, length, c -> slice(c, offset, length, c.dtype()))
                .or(() -> DictArrays.mapCodes(full, length, c -> slice(c, offset, length, c.dtype())));
        if (rebuilt.isPresent()) {
            return rebuilt.get();
        }
        return switch (full) {
            // a view of a view reads the array it windows, at the sum of the offsets
            case OffsetView o -> slice(o.inner(), offset + o.offset(), length, dtype);
            // Patched floats stay themselves over the window, so its bulk decode keeps the fill pass
            // and patch scatter: an offset view would fall back to a patch search per row (#905).
            // Patches are found by absolute position, so the window only moves the origin.
            case LazySparseDoubleArray a -> new LazySparseDoubleArray(dtype, length, a.fillValue(),
                    a.patchValues(), a.patchIndices(), a.offset() + offset);
            case LazySparseFloatArray a -> new LazySparseFloatArray(dtype, length, a.fillValue(),
                    a.patchValues(), a.patchIndices(), a.offset() + offset);
            case LazyAlpRdDoubleArray a -> new LazyAlpRdDoubleArray(dtype, length, a.dict(), a.rightBitWidth(),
                    (ShortArray) slice(a.leftArr(), offset, length, a.leftArr().dtype()),
                    (LongArray) slice(a.rightArr(), offset, length, a.rightArr().dtype()),
                    a.patchIndices(), a.patchLeftValues(), a.patchOffset() + offset);
            case LazyAlpRdFloatArray a -> new LazyAlpRdFloatArray(dtype, length, a.dict(), a.rightBitWidth(),
                    (ShortArray) slice(a.leftArr(), offset, length, a.leftArr().dtype()),
                    (IntArray) slice(a.rightArr(), offset, length, a.rightArr().dtype()),
                    a.patchIndices(), a.patchLeftValues(), a.patchOffset() + offset);
            case LongArray a -> new OffsetLongArray(dtype, length, a, offset);
            case IntArray a -> new OffsetIntArray(dtype, length, a, offset);
            case DoubleArray a -> new OffsetDoubleArray(dtype, length, a, offset);
            case FloatArray a -> new OffsetFloatArray(dtype, length, a, offset);
            case Float16Array a -> new OffsetFloat16Array(dtype, length, a, offset);
            case ShortArray a -> new OffsetShortArray(dtype, length, a, offset);
            case ByteArray a -> new OffsetByteArray(dtype, length, a, offset);
            case BoolArray a -> new OffsetBoolArray(dtype, length, a, offset);
            case NullArray _ -> new NullArray(dtype, length);
            case VarBinArray a -> new VarBinSlicedArray(dtype, length, a, offset);
            // Offsets store absolute positions into the shared elements array, so only the offsets
            // sub-range needs slicing (length+1 entries for the window's row boundaries); elements
            // stay shared unchanged, same as ListArray#limited.
            case ListArray a -> new ListArray((DType.List) a.dtype(), length, a.elements(),
                    slice(a.offsets(), offset, length + 1, a.offsets().dtype()));
            // Unlike ListArray, element position is computed from the local row index
            // (row * fixedSize), so the elements sub-range itself must be sliced to the window's
            // absolute position rather than shared unchanged.
            case FixedSizeListArray a -> {
                int fixedSize = a.fixedSize();
                yield new FixedSizeListArray((DType.FixedSizeList) a.dtype(), length,
                        slice(a.elements(), offset * fixedSize, length * fixedSize, a.elements().dtype()));
            }
            // Decimals: rebuild each representation over the window - a byte-parts array slices its
            // mantissa children, a buffer-backed one its buffer (zero-copy), a constant just its length.
            case LazyDecimalBytePartsArray a -> {
                List<Array> lowerParts = new ArrayList<>(a.lowerParts().size());
                for (Array part : a.lowerParts()) {
                    lowerParts.add(slice(part, offset, length, part.dtype()));
                }
                yield new LazyDecimalBytePartsArray(dtype, length,
                        slice(a.msp(), offset, length, a.msp().dtype()), lowerParts);
            }
            case WidenedDecimalArray a -> new WidenedDecimalArray(dtype,
                    (DecimalArray) slice(a.values(), offset, length, a.values().dtype()));
            case LazyDecimalArray a -> new LazyDecimalArray(dtype, length,
                    a.buf().asSlice(offset * a.byteWidth(), length * a.byteWidth()), a.byteWidth());
            case LazyConstantDecimalArray a -> new LazyConstantDecimalArray(dtype, length, a.value(), a.byteWidth());
            // Generic and Unknown arrays have no slice yet; they fail loudly here.
            default -> throw new VortexException(
                    "scan: cannot slice shared array of type " + full.getClass().getSimpleName());
        };
    }
}
