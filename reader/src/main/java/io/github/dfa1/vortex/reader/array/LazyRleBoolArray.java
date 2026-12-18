package io.github.dfa1.vortex.reader.array;

import java.lang.foreign.SegmentAllocator;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Lazy FastLanes-RLE-encoded [BoolArray].
///
/// Mirrors [LazyRleLongArray] — see its doc for the chunk/values/indices layout — with `values`
/// a [BoolArray] (at most 2 distinct values per 1024-row chunk) instead of a numeric segment.
///
/// @param dtype             logical Bool type
/// @param length            total logical row count
/// @param values            concatenated distinct values per chunk
/// @param indices           per-row local index table, as a `u8`/`u16` segment of `indices_len`
///                          elements (at least `numChunks * 1024`)
/// @param wideIndices       `true` when `indices` holds `u16` elements, `false` for `u8`
/// @param valuesIdxOffsets  per-chunk values-pool start offsets; length `numChunks`
/// @param firstOffset       absolute origin of the values pool
/// @param valuesLen         total values pool length
/// @param numChunks         number of FastLanes chunks covered
/// @param offset            starting absolute position; logical row `i` maps to
///                          absolute `i + offset`
@SuppressWarnings("java:S6218") // internal data carrier; the long[] offsets component is never compared.
public record LazyRleBoolArray(
        DType dtype, long length, BoolArray values, MemorySegment indices, boolean wideIndices,
        long[] valuesIdxOffsets, long firstOffset, long valuesLen,
        int numChunks, int offset)
        implements BoolArray {

    @Override
    public boolean getBoolean(long i) {
        int absRow = (int) (i + offset);
        int chunkIdx = absRow >>> RleArrays.FL_LOG2;
        int rowInChunk = absRow & RleArrays.FL_MASK;
        long valueIdxOffset = valuesIdxOffsets[chunkIdx] - firstOffset;
        int numChunkValues = RleArrays.chunkValueCount(chunkIdx, numChunks, valuesIdxOffsets, firstOffset, valuesLen);
        if (numChunkValues <= 1) {
            return numChunkValues == 1 && values.getBoolean(valueIdxOffset);
        }
        int localIdx = RleArrays.localIndex(indices, wideIndices,
                (long) chunkIdx * RleArrays.FL_CHUNK_SIZE + rowInChunk);
        return values.getBoolean(valueIdxOffset + Math.min(localIdx, numChunkValues - 1));
    }

    @Override
    public void forEachBoolean(BooleanConsumer c) {
        RleArrays.walkChunks(length, offset, numChunks,
                (chunkIdx, rowInChunk, end) -> processChunk(chunkIdx, rowInChunk, end, c));
    }

    /// Emits one chunk's rows. The `u8`/`u16` index width is hoisted into its own loop
    /// (rather than tested per row) so each body stays uniform — see the AGENTS.md hot-loop rule.
    private void processChunk(int chunkIdx, int rowInChunk, int end, BooleanConsumer c) {
        long chunkBase = (long) chunkIdx * RleArrays.FL_CHUNK_SIZE;
        long valueIdxOffset = valuesIdxOffsets[chunkIdx] - firstOffset;
        int numChunkValues = RleArrays.chunkValueCount(chunkIdx, numChunks, valuesIdxOffsets, firstOffset, valuesLen);
        int maxIdx = numChunkValues - 1;
        if (numChunkValues <= 1) {
            boolean v = numChunkValues == 1 && values.getBoolean(valueIdxOffset);
            for (int r = rowInChunk; r < end; r++) {
                c.accept(v);
            }
        } else if (wideIndices) {
            for (int r = rowInChunk; r < end; r++) {
                int localIdx = Short.toUnsignedInt(indices.getAtIndex(VortexFormat.LE_SHORT, chunkBase + r));
                c.accept(values.getBoolean(valueIdxOffset + Math.min(localIdx, maxIdx)));
            }
        } else {
            for (int r = rowInChunk; r < end; r++) {
                int localIdx = Byte.toUnsignedInt(indices.get(ValueLayout.JAVA_BYTE, chunkBase + r));
                c.accept(values.getBoolean(valueIdxOffset + Math.min(localIdx, maxIdx)));
            }
        }
    }

    // chunk by chunk, straight into the bitmap: the interface default walks a callback per row (#921)
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        // an allocator need not zero its memory, and only the set bits are written
        MemorySegment dst = arena.allocate((length + 7) / 8).fill((byte) 0);
        long[] at = {0};
        RleArrays.walkChunks(length, offset, numChunks, (chunkIdx, rowInChunk, end) -> {
            writeChunk(chunkIdx, rowInChunk, end, dst, at[0] - rowInChunk);
            at[0] += end - rowInChunk;
        });
        return dst;
    }

    /// Sets the bits of the true rows `[rowInChunk, end)` of chunk `chunkIdx`, row `r` at bit `base + r`.
    private void writeChunk(int chunkIdx, int rowInChunk, int end, MemorySegment dst, long base) {
        long chunkBase = (long) chunkIdx * RleArrays.FL_CHUNK_SIZE;
        long valueIdxOffset = valuesIdxOffsets[chunkIdx] - firstOffset;
        int numChunkValues = RleArrays.chunkValueCount(chunkIdx, numChunks, valuesIdxOffsets, firstOffset, valuesLen);
        int maxIdx = numChunkValues - 1;
        // branch-split as processChunk is: a constant chunk is one range, then one loop per index width
        if (numChunkValues <= 1) {
            if (numChunkValues == 1 && values.getBoolean(valueIdxOffset)) {
                BitRanges.set(dst, base + rowInChunk, (long) end - rowInChunk);
            }
        } else if (wideIndices) {
            for (int r = rowInChunk; r < end; r++) {
                int localIdx = Short.toUnsignedInt(indices.getAtIndex(VortexFormat.LE_SHORT, chunkBase + r));
                if (values.getBoolean(valueIdxOffset + Math.min(localIdx, maxIdx))) {
                    BitRanges.setBit(dst, base + r);
                }
            }
        } else {
            for (int r = rowInChunk; r < end; r++) {
                int localIdx = Byte.toUnsignedInt(indices.get(ValueLayout.JAVA_BYTE, chunkBase + r));
                if (values.getBoolean(valueIdxOffset + Math.min(localIdx, maxIdx))) {
                    BitRanges.setBit(dst, base + r);
                }
            }
        }
    }
}
