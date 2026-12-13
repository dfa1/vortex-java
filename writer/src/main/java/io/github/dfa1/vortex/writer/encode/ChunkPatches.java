package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoChunkPatchedMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;

import java.lang.foreign.MemorySegment;

/// Rust 0.97's `Patched::from_array_and_patches` (`vortex-array/src/arrays/patched/`): patch rows
/// as the chunk-relative layout of `vortex.patched.{bool,integer,float}`, each row's position
/// local to its 1024-row chunk as `u16`, plus per chunk the index of its first patch, narrowed to
/// the smallest unsigned type that holds the last.
///
/// @param local        each patch's position within its chunk
/// @param starts       per chunk, the index of its first patch
/// @param offsetsPtype the narrowed type of `starts`
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
record ChunkPatches(int[] local, long[] starts, PType offsetsPtype) {

    /// Rust's `PATCH_CHUNK_SIZE`, as a shift: a row's chunk is `row >>> CHUNK_BITS`.
    private static final int CHUNK_BITS = 10;
    private static final int CHUNK = 1 << CHUNK_BITS;

    /// The layout of patches at `rows` of an array of `n` rows.
    ///
    /// @param n    the array's row count, at least 1
    /// @param rows the patched rows, strictly ascending, at least one
    /// @return the chunk-relative layout
    static ChunkPatches of(int n, int[] rows) {
        int chunks = Math.ceilDiv(n, CHUNK);
        long[] starts = new long[chunks];
        for (int chunk = 0, p = 0; chunk < chunks; chunk++) {
            starts[chunk] = p;
            while (p < rows.length && rows[p] >>> CHUNK_BITS == chunk) {
                p++;
            }
        }
        int[] local = new int[rows.length];
        for (int p = 0; p < rows.length; p++) {
            local[p] = rows[p] & (CHUNK - 1);
        }
        return new ChunkPatches(local, starts, PType.narrowestUnsigned(starts[chunks - 1]));
    }

    /// The node metadata: the chunk-relative index layout and the replace operation (0).
    ///
    /// @return the encoded `ChunkPatchedMetadata` (Rust's `PatchedMetadata` for these ids)
    MemorySegment metadata() {
        ProtoPatchesMetadata patches = new ProtoPatchesMetadata(local.length, 0L,
                ProtoPType.fromValue(PType.U16.ordinal()), (long) starts.length,
                ProtoPType.fromValue(offsetsPtype.ordinal()), null);
        return MemorySegment.ofArray(new ProtoChunkPatchedMetadata(patches, 0).encode());
    }

    /// The positions as a `u16` array, for a slot to compress or [#indices(EncodeContext)].
    ///
    /// @return the positions
    Object localArray() {
        return PrimitiveArrays.fromIntsArray(local, PType.U16, EncodingId.VORTEX_PRIMITIVE);
    }

    /// The positions, uncompressed.
    ///
    /// @param ctx the encode context
    /// @return a `vortex.primitive` of `u16`
    EncodeResult indices(EncodeContext ctx) {
        return EncodeResult.simple(EncodingId.VORTEX_PRIMITIVE,
                EncodedBuffer.of(PrimitiveArrays.toSegment(localArray(), PType.U16, ctx.arena()), PType.U16));
    }

    /// The chunk starts, uncompressed, as Rust keeps them.
    ///
    /// @param ctx the encode context
    /// @return a `vortex.primitive` of [#offsetsPtype()]
    EncodeResult offsets(EncodeContext ctx) {
        return EncodeResult.simple(EncodingId.VORTEX_PRIMITIVE,
                EncodedBuffer.of(PrimitiveArrays.fromLongs(starts, offsetsPtype, ctx.arena()), offsetsPtype));
    }
}
