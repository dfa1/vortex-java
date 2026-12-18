package io.github.dfa1.vortex.reader.array;

import java.lang.foreign.Arena;

import java.lang.foreign.SegmentAllocator;

import java.lang.foreign.MemorySegment;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.error.VortexException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/// Multi-chunk [BoolArray] record. ADR 0012 shape.
///
/// Bit-packed boolean columns store one bit per row across the children's
/// segments; this record dispatches each scalar read to the chunk that
/// owns the row and lets the chunk handle the bit unpacking.
///
/// @param dtype    logical element type (Bool)
/// @param length   total logical row count
/// @param children chunk arrays in scan order
/// @param offsets  cumulative row counts; length = `children.length + 1`
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
public record ChunkedBoolArray(DType dtype, long length, BoolArray[] children, long[] offsets) implements BoolArray {

    /// Builds a [ChunkedBoolArray].
    ///
    /// @param dtype     logical element type
    /// @param totalRows expected total row count
    /// @param chunks    non-empty list of chunk arrays
    /// @return a new [ChunkedBoolArray]
    /// @throws VortexException on empty input, non-[BoolArray] chunks, or row-count mismatch
    public static ChunkedBoolArray of(DType dtype, long totalRows, List<? extends Array> chunks) {
        if (chunks.isEmpty()) {
            throw new VortexException("ChunkedBoolArray: empty chunk list");
        }
        var typed = new ArrayList<BoolArray>(chunks.size());
        for (Array c : chunks) {
            flatten(c, typed);
        }
        long[] off = new long[typed.size() + 1];
        for (int i = 0; i < typed.size(); i++) {
            off[i + 1] = off[i] + typed.get(i).length();
        }
        if (off[off.length - 1] != totalRows) {
            throw new VortexException("ChunkedBoolArray: chunk rows sum to " + off[off.length - 1]
                    + ", expected " + totalRows);
        }
        return new ChunkedBoolArray(dtype, totalRows, typed.toArray(BoolArray[]::new), off);
    }

    private static void flatten(Array chunk, List<BoolArray> out) {
        Array data = chunk instanceof MaskedArray m ? m.inner() : chunk;
        if (data instanceof ChunkedBoolArray nested) {
            Collections.addAll(out, nested.children);
        } else if (data instanceof BoolArray ba) {
            out.add(ba);
        } else {
            throw new VortexException("ChunkedBoolArray: chunk is not a BoolArray: "
                    + data.getClass().getSimpleName());
        }
    }

    @Override
    public boolean getBoolean(long i) {
        int c = ChunkedLongArray.findChunk(offsets, i);
        return children[c].getBoolean(i - offsets[c]);
    }

    @Override
    public void forEachBoolean(BooleanConsumer c) {
        for (BoolArray child : children) {
            child.forEachBoolean(c);
        }
    }

    @Override
    public Array limited(long rows) {
        return ChunkedBoolArray.of(dtype, rows, ChunkedArrays.limitedChildren(children, offsets, rows));
    }

    // each chunk's bitmap copied in: the interface default walks a callback per row (#921)
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate((length + 7) / 8).fill((byte) 0);
        // the children's bitmaps are read once: a scratch arena keeps them out of the caller's, which
        // may hand the same memory out again (a prefix allocator) and so alias dst
        try (Arena scratch = Arena.ofConfined()) {
            for (int c = 0; c < children.length; c++) {
                BitRanges.copy(children[c].materialize(scratch), dst, offsets[c], children[c].length());
            }
        }
        return dst;
    }
}
