package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoChunkPatchedMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedBoolArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Read-only decoder for Rust 0.97's chunk-relative patched arrays, `vortex.patched.bool`,
/// `vortex.patched.integer` and `vortex.patched.float` (`vortex-array/src/arrays/patched/`): a
/// base array whose rows at the patch positions are replaced by the patch values, validity
/// included. One instance per wire id, each accepting only its own kind of dtype.
///
/// Children: base, then the patches' `u16` positions local to their 1024-row chunk, the patch
/// values, and per chunk the index of its first patch. No buffers.
public final class ChunkPatchedEncodingDecoder implements EncodingDecoder {

    /// Rust's `PATCH_CHUNK_SIZE`: the rows a local `u16` position is relative to.
    private static final int CHUNK = 1024;
    /// The one operation Rust defines per wire id: replace the base value.
    private static final int REPLACE = 0;

    private final EncodingId id;

    private ChunkPatchedEncodingDecoder(EncodingId id) {
        this.id = id;
    }

    /// The decoder of `vortex.patched.bool`.
    ///
    /// @return a decoder for boolean bases
    public static ChunkPatchedEncodingDecoder bool() {
        return new ChunkPatchedEncodingDecoder(EncodingId.VORTEX_PATCHED_BOOL);
    }

    /// The decoder of `vortex.patched.integer`.
    ///
    /// @return a decoder for integer bases
    public static ChunkPatchedEncodingDecoder integer() {
        return new ChunkPatchedEncodingDecoder(EncodingId.VORTEX_PATCHED_INTEGER);
    }

    /// The decoder of `vortex.patched.float`.
    ///
    /// @return a decoder for floating-point bases
    public static ChunkPatchedEncodingDecoder floating() {
        return new ChunkPatchedEncodingDecoder(EncodingId.VORTEX_PATCHED_FLOAT);
    }

    @Override
    public EncodingId encodingId() {
        return id;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        return new Decoder(id, ctx).decode();
    }

    private static final class Decoder {

        private final EncodingId id;
        private final DecodeContext ctx;
        private final long n;

        Decoder(EncodingId id, DecodeContext ctx) {
            this.id = id;
            this.ctx = ctx;
            this.n = ctx.rowCount();
        }

        Array decode() {
            checkDtype();
            int buffers = ctx.node().bufferIndices().length;
            if (buffers != 0) {
                throw fail("expected no buffers, got " + buffers);
            }
            if (ctx.node().children().length < 4) {
                throw fail("expected 4 children, got " + ctx.node().children().length);
            }
            ProtoPatchesMetadata meta = metadata();
            long count = meta.len();
            // rows are gathered into a heap array, and a broadcast positions child does not bound them
            if (count < 1 || count > n || count > Integer.MAX_VALUE) {
                throw fail("patch count " + count + " out of range for " + n + " row(s)");
            }
            if (meta.chunk_offsets_ptype() == null) {
                throw fail("missing patch chunk offsets dtype");
            }
            PType offsetsPtype = PType.fromOrdinal(meta.chunk_offsets_ptype().value());
            if (!offsetsPtype.isUnsigned()) {
                throw fail("chunk offsets must be unsigned, got " + offsetsPtype);
            }
            long offset = meta.offset();
            if (offset < 0 || offset > Long.MAX_VALUE - n) {
                throw fail("patch offset " + offset + " out of range for " + n + " row(s)");
            }
            long end = offset + n;
            long chunks = Math.ceilDiv(end, CHUNK) - offset / CHUNK;
            long declaredChunks = meta.chunk_offsets_len() == null ? 0 : meta.chunk_offsets_len();
            if (declaredChunks != chunks) {
                throw fail("expected " + chunks + " chunk offsets, got " + declaredChunks);
            }
            if (PType.fromOrdinal(meta.indices_ptype().value()) != PType.U16) {
                throw fail("patch indices must be u16");
            }
            if (meta.offset_within_chunk() != null && meta.offset_within_chunk() != 0) {
                throw fail("offset_within_chunk must be 0");
            }

            MaskedArray.Unwrapped base = MaskedArray.unwrap(ctx.decodeChild(0, ctx.dtype(), n));
            MemorySegment local = ctx.decodeChildSegment(1, DTypes.U16, count);
            MaskedArray.Unwrapped values = MaskedArray.unwrap(ctx.decodeChild(2, ctx.dtype(), count));
            MemorySegment starts = ctx.decodeChildSegment(3, new DType.Primitive(offsetsPtype, false), chunks);
            // Rust's children.get checks each child's length; a one-element broadcast passes
            // decodeChildSegment, so check here, before sizing the rows by the untrusted count
            requireElements(local, 2, count, "patch positions");
            requireElements(starts, offsetsPtype.byteSize(), chunks, "chunk offsets");
            long[] rows = rows(local, starts, offsetsPtype, count, chunks, offset);

            BoolArray validity = validity(base.validity(), values.validity(), rows);
            Array inner;
            if (ctx.dtype() instanceof DType.Bool) {
                inner = bools(base.inner(), values.inner(), rows);
            } else {
                inner = primitives(base.inner(), values.inner(), rows);
            }
            return MaskedArray.wrapIfPresent(inner, validity);
        }

        private void checkDtype() {
            boolean supported;
            if (id.equals(EncodingId.VORTEX_PATCHED_BOOL)) {
                supported = ctx.dtype() instanceof DType.Bool;
            } else if (id.equals(EncodingId.VORTEX_PATCHED_INTEGER)) {
                supported = ctx.dtype() instanceof DType.Primitive p && p.ptype().isInteger();
            } else {
                supported = ctx.dtype() instanceof DType.Primitive p && p.ptype().isFloating();
            }
            if (!supported) {
                throw fail("does not support " + ctx.dtype());
            }
        }

        private ProtoPatchesMetadata metadata() {
            MemorySegment raw = ctx.metadata();
            ProtoChunkPatchedMetadata meta;
            try {
                meta = ProtoChunkPatchedMetadata.decode(raw, 0, raw.byteSize());
            } catch (IOException e) {
                throw new VortexException(id, "invalid metadata", e);
            }
            if (meta.operation() == null) {
                throw fail("missing patch operation");
            }
            if (meta.operation() != REPLACE) {
                throw fail("unsupported patch operation " + meta.operation());
            }
            if (meta.chunk_relative() == null) {
                throw fail("missing or unsupported patch index layout");
            }
            return meta.chunk_relative();
        }

        /// Rust's `visit_positions`: each chunk's local positions, strictly ascending and inside
        /// the array, turned into the logical rows they patch.
        private long[] rows(MemorySegment local, MemorySegment starts, PType offsetsPtype, long count, long chunks,
                long offset) {
            if (unsigned(starts, offsetsPtype, 0) != 0) {
                throw fail("the first chunk offset must be 0");
            }
            long[] rows = new long[(int) count];
            long firstChunk = offset / CHUNK;
            long end = offset + n;
            long start = 0;
            for (long chunk = 0; chunk < chunks; chunk++) {
                long stop = chunk + 1 < chunks ? unsigned(starts, offsetsPtype, chunk + 1) : count;
                if (stop < start || stop > count) {
                    throw fail("invalid patch chunk range " + start + ".." + stop);
                }
                long base = (firstChunk + chunk) * CHUNK;
                int previous = -1;
                for (long p = start; p < stop; p++) {
                    int position = Short.toUnsignedInt(local.get(VortexFormat.LE_SHORT, p * 2));
                    long row = base + position;
                    if (position <= previous || position >= CHUNK || row < offset || row >= end) {
                        throw fail("patch position " + position + " out of order or range in chunk " + chunk);
                    }
                    previous = position;
                    rows[(int) p] = row - offset;
                }
                start = stop;
            }
            return rows;
        }

        private Array primitives(Array base, Array values, long[] rows) {
            PType ptype = ((DType.Primitive) ctx.dtype()).ptype();
            int elemBytes = ptype.byteSize();
            MemorySegment out = ctx.arena().allocate(n * elemBytes, elemBytes);
            SegmentBroadcast.broadcastCopy(ctx.materialize(base), out, n, elemBytes);
            MemorySegment patches = ctx.materialize(values);
            requireElements(patches, elemBytes, rows.length, "patch values");
            for (int p = 0; p < rows.length; p++) {
                MemorySegment.copy(patches, (long) p * elemBytes, out, rows[p] * elemBytes, elemBytes);
            }
            return MaterializedArrays.of(ctx.dtype(), ptype, n, out);
        }

        private Array bools(Array base, Array values, long[] rows) {
            BoolArray baseBits = MaskedArray.requireBoolArray(base, id, "base");
            BoolArray patchBits = MaskedArray.requireBoolArray(values, id, "patch values");
            MemorySegment bits = copyOf(baseBits);
            for (int p = 0; p < rows.length; p++) {
                setBit(bits, rows[p], patchBits.getBoolean(p));
            }
            return new MaterializedBoolArray(ctx.dtype(), n, bits);
        }

        /// The rows' validity: the base's, with each patch row taking its patch value's. `null`
        /// when neither side has nulls.
        private BoolArray validity(BoolArray base, BoolArray values, long[] rows) {
            if (base == null && values == null) {
                return null;
            }
            MemorySegment bits;
            if (base == null) {
                bits = ctx.arena().allocate((n + 7) / 8);
                bits.fill((byte) 0xFF);
            } else {
                bits = copyOf(base);
            }
            for (int p = 0; p < rows.length; p++) {
                setBit(bits, rows[p], values == null || values.getBoolean(p));
            }
            return new MaterializedBoolArray(DTypes.BOOL, n, bits);
        }

        /// A writable copy of `bits`' packed bitmap: a buffer-backed array materializes zero-copy.
        private MemorySegment copyOf(BoolArray bits) {
            MemorySegment out = ctx.arena().allocate((n + 7) / 8);
            MemorySegment.copy(bits.materialize(ctx.arena()), 0, out, 0, out.byteSize());
            return out;
        }

        private static void setBit(MemorySegment bits, long i, boolean value) {
            byte b = bits.get(ValueLayout.JAVA_BYTE, i >>> 3);
            int mask = 1 << (i & 7);
            bits.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) (value ? b | mask : b & ~mask));
        }

        private static long unsigned(MemorySegment seg, PType ptype, long i) {
            long at = i * ptype.byteSize();
            return switch (ptype) {
                case U8 -> Byte.toUnsignedLong(seg.get(ValueLayout.JAVA_BYTE, at));
                case U16 -> Short.toUnsignedLong(seg.get(VortexFormat.LE_SHORT, at));
                case U32 -> Integer.toUnsignedLong(seg.get(VortexFormat.LE_INT, at));
                default -> seg.get(VortexFormat.LE_LONG, at);
            };
        }

        private void requireElements(MemorySegment seg, int elemBytes, long count, String role) {
            if (seg.byteSize() < count * elemBytes) {
                throw fail(role + " hold " + seg.byteSize() / elemBytes + " element(s), " + count + " declared");
            }
        }

        private VortexException fail(String message) {
            return new VortexException(id, message);
        }
    }
}
