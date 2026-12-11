package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;

/// Decoded fixed-size list array: holds a flat elements [Array] of length `outerLen * fixedSize`.
///
/// List `i` covers elements `[i*fixedSize, (i+1)*fixedSize)`.
public final class FixedSizeListArray implements Array {

    private final DType.FixedSizeList dtype;
    private final long outerLen;
    private final Array elements;

    /// Constructs a `FixedSizeListArray` from a flat elements array.
    ///
    /// @param dtype    logical fixed-size list type (provides element type and fixed size)
    /// @param outerLen number of outer list elements
    /// @param elements flat array of `outerLen * fixedSize` element values
    public FixedSizeListArray(DType.FixedSizeList dtype, long outerLen, Array elements) {
        this.dtype = dtype;
        this.outerLen = outerLen;
        this.elements = elements;
    }

    @Override
    public long length() {
        return outerLen;
    }

    @Override
    public DType dtype() {
        return dtype;
    }

    /// Returns the flat elements array containing `outerLen * fixedSize` values.
    ///
    /// @return the flat elements array
    public Array elements() {
        return elements;
    }

    /// Returns the fixed number of elements per outer list entry.
    ///
    /// @return the fixed size from the dtype
    public int fixedSize() {
        return dtype.fixedSize();
    }

    /// Returns the bytes of list `i` of a list of bytes (a `vortex.uuid`'s storage), the value Rust
    /// orders such a list by.
    ///
    /// @param i the list's index, `0 <= i < length()`
    /// @return a copy of its `fixedSize()` bytes
    /// @throws VortexException if the elements are not a non-null byte array
    public byte[] getBytes(long i) {
        if (!(elements instanceof ByteArray bytes) || !isU8(bytes.dtype())) {
            throw new VortexException("FixedSizeListArray: expected non-null u8 elements, got "
                    + elements.dtype());
        }
        int size = fixedSize();
        byte[] out = new byte[size];
        long base = i * size;
        for (int j = 0; j < size; j++) {
            out[j] = bytes.getByte(base + j);
        }
        return out;
    }

    /// Whether this is a list of non-null `u8`, the lists Rust orders by their bytes.
    ///
    /// @return `true` when [#getBytes(long)] reads its rows
    public boolean isByteList() {
        return elements instanceof ByteArray && isU8(elements.dtype());
    }

    private static boolean isU8(DType dtype) {
        return dtype instanceof DType.Primitive(PType ptype, boolean nullable) && ptype == PType.U8 && !nullable;
    }

    /// Returns the elements child array.
    ///
    /// @param i must be 0
    /// @return the child [Array] at index `i`
    public Array child(int i) {
        if (i != 0) {
            throw new ArrayIndexOutOfBoundsException("FixedSizeListArray child index " + i);
        }
        return elements;
    }

    @Override
    public Array limited(long rows) {
        // Each outer row spans `fixedSize` contiguous elements, so the first `rows`
        // rows are the first `rows * fixedSize` elements.
        return new FixedSizeListArray(dtype, rows, Array.limited(elements, rows * fixedSize()));
    }

    /// Always throws: a fixed-size list wraps a flat elements child, not a single
    /// primary segment of its own. Materialize [#elements()] instead.
    ///
    /// @param arena unused
    /// @return never returns
    /// @throws VortexException always
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        throw new VortexException("FixedSizeListArray has no primary segment");
    }
}
