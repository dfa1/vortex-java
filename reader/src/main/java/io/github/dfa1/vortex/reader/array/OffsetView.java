package io.github.dfa1.vortex.reader.array;

/// A zero-copy window over another array of the same kind: row `i` is row `i + offset()` of
/// [#inner()]. Slicing and row selection look through it to the array it windows, so one case
/// covers every view.
sealed interface OffsetView
        permits OffsetBoolArray, OffsetByteArray, OffsetDoubleArray, OffsetFloat16Array, OffsetFloatArray,
        OffsetIntArray, OffsetLongArray, OffsetShortArray, VarBinSlicedArray {

    /// The array this view windows.
    ///
    /// @return the underlying array
    Array inner();

    /// The row of [#inner()] this view's row 0 reads.
    ///
    /// @return the starting index into the underlying array
    long offset();
}
