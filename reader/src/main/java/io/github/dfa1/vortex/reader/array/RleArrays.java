package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Package-private constants and helpers shared by the `LazyRleXxxArray` records.
///
/// FastLanes RLE works in fixed 1024-row chunks; per-row decode is
/// `chunkIdx = absRow >> 10`, `rowInChunk = absRow & 1023`. The chunk's
/// local value count comes from `valuesIdxOffsets[chunkIdx+1] - valuesIdxOffsets[chunkIdx]`;
/// the per-row local index sits in `indices[chunkIdx * 1024 + rowInChunk]` and
/// must be clamped to `numChunkValues - 1` (the writer encodes the constant-run
/// case with a single value and may leave the slot's bits as 0).
///
/// Both `values` and `indices` are raw little-endian [MemorySegment] views of the
/// mmapped file, already sized to their element count by the decoder — so the per-row
/// loops read straight through them with neither a heap copy nor a broadcast modulo.
final class RleArrays {

    /// Fixed FastLanes chunk size in rows.
    static final int FL_CHUNK_SIZE = 1024;

    /// `log2(FL_CHUNK_SIZE)` — used for cheap shift-based chunk indexing.
    static final int FL_LOG2 = 10;

    /// Mask for `absRow % FL_CHUNK_SIZE`.
    static final int FL_MASK = FL_CHUNK_SIZE - 1;

    private RleArrays() {
    }

    /// Returns the number of distinct values in `chunkIdx`.
    ///
    /// @param chunkIdx         chunk index in `[0, numChunks)`
    /// @param numChunks        total chunk count
    /// @param valuesIdxOffsets per-chunk starting offsets into the global values pool
    ///                         (length = `numChunks`)
    /// @param firstOffset      absolute origin of the pool (subtracted before lookup)
    /// @param valuesLen        total length of the values pool
    /// @return distinct value count for `chunkIdx`
    static int chunkValueCount(int chunkIdx, int numChunks, long[] valuesIdxOffsets,
            long firstOffset, long valuesLen) {
        long start = valuesIdxOffsets[chunkIdx] - firstOffset;
        long end = chunkIdx + 1 < numChunks
                ? valuesIdxOffsets[chunkIdx + 1] - firstOffset
                : valuesLen;
        return (int) (end - start);
    }

    /// Reads the per-row local index at absolute slot `i` out of the packed indices segment.
    ///
    /// FastLanes stores the index table as `u8` or `u16` depending on the widest run count
    /// in the array. This scalar accessor serves the single-row `getXxx` path; the chunk
    /// loops branch-split on `wideIndices` themselves so the width test stays out of their
    /// bodies.
    ///
    /// @param indices      packed index table, `u8` or `u16` little-endian
    /// @param wideIndices  `true` when `indices` holds `u16` elements, `false` for `u8`
    /// @param i            absolute slot, i.e. `chunkIdx * 1024 + rowInChunk`
    /// @return the unsigned local index at slot `i`
    static int localIndex(MemorySegment indices, boolean wideIndices, long i) {
        if (wideIndices) {
            return Short.toUnsignedInt(indices.getAtIndex(VortexFormat.LE_SHORT, i));
        }
        return Byte.toUnsignedInt(indices.get(ValueLayout.JAVA_BYTE, i));
    }

    /// Visitor for [#walkChunks]: one chunk's local row span `[rowInChunk, end)`, with the
    /// bookkeeping every chunk loop needs, so the implementation holds only its typed inner loops.
    @FunctionalInterface
    interface ChunkVisitor {

        /// Processes one chunk's row span.
        ///
        /// @param chunkBase      absolute slot of the chunk's row 0 in the indices segment
        /// @param rowInChunk     first local row to emit (inclusive)
        /// @param end            one past the last local row to emit
        /// @param base           output index of the chunk's row 0: row `r` is output row `base + r`
        /// @param valueIdxOffset index of the chunk's first value in the values pool
        /// @param numChunkValues distinct value count of the chunk
        void visit(long chunkBase, int rowInChunk, int end, long base, long valueIdxOffset, int numChunkValues);
    }

    /// Walks the logical range `[offset, offset + length)` chunk by chunk, calling `visitor` once
    /// per chunk with its local row span, its output position (rows land back to back from
    /// index 0) and its values-pool bookkeeping.
    ///
    /// Centralizes the FastLanes chunk-boundary arithmetic shared by every `LazyRleXxxArray`
    /// record's `forEach` / `fold` / `materialize`. The visitor — not this method — owns the
    /// per-row loop, so the typed `values[...]` read stays a direct, monomorphic array access;
    /// this call fires once per chunk (≈ `length / 1024` times), never per row.
    ///
    /// @param length           logical row count to emit
    /// @param offset           starting absolute position
    /// @param numChunks        total chunk count
    /// @param valuesIdxOffsets per-chunk starting offsets into the values pool
    /// @param firstOffset      absolute origin of the pool
    /// @param valuesLen        total length of the values pool
    /// @param visitor          receives each chunk's row span
    static void walkChunks(long length, int offset, int numChunks, long[] valuesIdxOffsets,
            long firstOffset, long valuesLen, ChunkVisitor visitor) {
        long emitted = 0;
        int absRow = offset;
        int startChunk = absRow >>> FL_LOG2;
        for (int chunkIdx = startChunk; chunkIdx < numChunks && emitted < length; chunkIdx++) {
            int rowInChunk = absRow - chunkIdx * FL_CHUNK_SIZE;
            int end = Math.min(FL_CHUNK_SIZE, rowInChunk + (int) (length - emitted));
            visitor.visit((long) chunkIdx * FL_CHUNK_SIZE, rowInChunk, end, emitted - rowInChunk,
                    valuesIdxOffsets[chunkIdx] - firstOffset,
                    chunkValueCount(chunkIdx, numChunks, valuesIdxOffsets, firstOffset, valuesLen));
            int count = end - rowInChunk;
            emitted += count;
            absRow += count;
        }
    }
}
