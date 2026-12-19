package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.proto.ProtoBitPackedMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/// Read-only decoder for `fastlanes.bitpacked`.
public final class BitpackedEncodingDecoder implements EncodingDecoder {
    private static final int[] FL_ORDER = {0, 4, 2, 6, 1, 5, 3, 7};

    /// Unsigned 16-bit words, for copying a block of packed `u16`s onto the heap.
    private static final ValueLayout.OfChar LE_CHAR = ValueLayout.JAVA_CHAR_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    /// Elements per FastLanes block; also the exclusive upper bound of the in-block
    /// `offset` carried in the metadata.
    private static final int FL_BLOCK_SIZE = 1024;

    /// Creates the decoder.
    public BitpackedEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.FASTLANES_BITPACKED;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        MemorySegment rawMeta = ctx.metadata();
        // proto3 elides default-valued fields, so ProtoBitPackedMetadata(0, 0, null) serializes
        // to a 0-byte payload and the writer skips the empty vector. Treat absent metadata
        // as all-defaults rather than rejecting — happens when bit_width=0 (constant
        // residuals nested under FoR / RLE).
        ProtoBitPackedMetadata meta;
        if (rawMeta.byteSize() == 0) {
            meta = new ProtoBitPackedMetadata(0, 0, null);
        } else {
            try {
                meta = ProtoBitPackedMetadata.decode(rawMeta, 0, rawMeta.byteSize());
            } catch (IOException e) {
                throw new VortexException(EncodingId.FASTLANES_BITPACKED, "invalid metadata", e);
            }
        }

        int bitWidth = meta.bit_width();
        int offset = meta.offset();
        if (!(ctx.dtype() instanceof DType.Primitive p)) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED, "expected primitive dtype, got " + ctx.dtype());
        }
        PType ptype = p.ptype();
        if (ptype.isFloating()) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED, "unsupported ptype " + ptype);
        }
        int typeBits = ptype.bits();
        long rowCount = ctx.rowCount();

        // bit_width and offset come straight off the wire and drive every byte offset the
        // unpack loops compute, so both are range-checked up front (O(1), outside any
        // loop). The width bound is the column's own element width, not a flat 64: a
        // 40-bit width on an I8 column is just as malformed as a 65-bit one. The offset is
        // a position inside the first 1024-element FastLanes block, and an oversized one
        // would spin through billions of skipped lanes before failing.
        if (bitWidth < 0 || bitWidth > typeBits) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                    "bit width " + bitWidth + " out of range [0," + typeBits + "] for " + ptype);
        }
        if (offset < 0 || offset >= FL_BLOCK_SIZE) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                    "offset " + offset + " out of range [0," + FL_BLOCK_SIZE + ")");
        }

        MemorySegment packed = ctx.buffer(0);
        MemorySegment output = ctx.arena().allocate(rowCount * ptype.byteSize());
        // A packed buffer shorter than the block/lane math requires overruns `packed`.
        // Computing the exact required length here would duplicate that math for every
        // width, so the overrun is caught at the call boundary and reported as a
        // VortexException instead of a raw IndexOutOfBoundsException (ADR 0003).
        try {
            unpackBlocks(packed, bitWidth, offset, typeBits, rowCount, output);
        } catch (IndexOutOfBoundsException e) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                    "packed buffer of " + packed.byteSize() + " bytes is too small for "
                            + rowCount + " rows at bit width " + bitWidth, e);
        }

        if (meta.patches() != null) {
            applyPatches(ctx, meta.patches(), output, ptype.byteSize());
        }

        Array values = MaterializedArrays.of(ctx.dtype(), ptype, rowCount, output);
        return wrapValidity(ctx, meta, values, rowCount);
    }

    /// Row validity mirrors the Rust reference (`BitPacked` vtable `deserialize`): the
    /// children are `[patch_indices, patch_values, patch_chunk_offsets?]` (present only
    /// with patches) followed by an optional trailing bool validity child. Encodings
    /// stacked above bitpacked (ALP, FoR, …) delegate their validity here
    /// (`ValidityChild`), so dropping this child silently un-nulls rows (#210).
    ///
    /// @param ctx      decode context
    /// @param meta     bitpacked metadata (patch shape determines the validity index)
    /// @param values   the unpacked (and patched) values array
    /// @param rowCount logical row count
    /// @return `values`, wrapped in a [MaskedArray] when a validity child is present
    private static Array wrapValidity(DecodeContext ctx, ProtoBitPackedMetadata meta, Array values, long rowCount) {
        int validityIdx = validityChildIndex(meta);
        int childCount = ctx.node().children().length;
        if (childCount == validityIdx) {
            return values;
        }
        if (childCount != validityIdx + 1) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                    "expected " + validityIdx + " or " + (validityIdx + 1) + " children, got " + childCount);
        }
        Array va = ctx.decodeChild(validityIdx, DTypes.BOOL, rowCount);
        BoolArray validity = MaskedArray.requireBoolArray(va, EncodingId.FASTLANES_BITPACKED, "validity child");
        return new MaskedArray(values, validity);
    }

    private static int validityChildIndex(ProtoBitPackedMetadata meta) {
        if (meta.patches() == null) {
            return 0;
        }
        return meta.patches().chunk_offsets_ptype() != null ? 3 : 2;
    }

    /// Unpacks every block into `out`. A block whose 1024 rows all land in the output is first
    /// copied onto the heap, into an array of the element's width, and unpacked from there: C2
    /// (JDK 25) vectorizes the lane loop of a heap array read and a segment write, but keeps a
    /// segment-to-segment loop scalar because it cannot rule out the two segments overlapping
    /// (#922). The copy is one block of packed words, `128 * bitWidth` bytes. A block the offset
    /// or the row count cuts is unpacked in place, checking each row.
    private static void unpackBlocks(MemorySegment buf, int bitWidth, int offset, int typeBits, long rowCount,
            MemorySegment out) {
        if (bitWidth == 0) {
            return;
        }
        long totalElems = rowCount + offset;
        int blockCount = (int) ((totalElems + FL_BLOCK_SIZE - 1) / FL_BLOCK_SIZE);
        // One block of packed words is `1024 / typeBits` lanes times `bitWidth` words.
        int wordCount = totalElems >= FL_BLOCK_SIZE ? (FL_BLOCK_SIZE / typeBits) * bitWidth : 0;
        Object words = switch (typeBits) {
            case 8 -> new byte[wordCount];
            case 16 -> new char[wordCount];
            case 32 -> new int[wordCount];
            default -> new long[wordCount];
        };
        UnpackSchedule sch = schedule(typeBits, bitWidth);

        long blockByteOff = 0L;
        long blockByteStride = 128L * bitWidth;
        for (int block = 0; block < blockCount; block++, blockByteOff += blockByteStride) {
            long blockLogicStart = (long) block * FL_BLOCK_SIZE - offset;
            if (blockLogicStart < 0 || blockLogicStart + FL_BLOCK_SIZE > rowCount) {
                unpackPartialBlock(buf, sch, blockByteOff, blockLogicStart, rowCount, out);
            } else {
                unpackFullBlock(buf, sch, blockByteOff, words, blockLogicStart, out);
            }
        }
    }

    /// Per-row unpack schedule for one FastLanes block, precomputed once per decode call. Every
    /// array is indexed by `row` in `[0, typeBits)`.
    ///
    /// @param shifts         low-bit shift to apply to the current word, per row
    /// @param remainingBits  bits spilling into the next word (0 when the value fits one word)
    /// @param hiMasks        mask for the high part read from the next word
    /// @param outRow         element offset of the row within the transposed output block
    /// @param currWordIndex  element index of the current word within the block
    /// @param nextWordIndex  element index of the next word within the block
    /// @param typeBits       element width: 8, 16, 32 or 64
    /// @param bitMask        the low `bitWidth` bits set (all 64 for a 64-bit width)
    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives that flow through the unpack loops without ever being compared.
    private record UnpackSchedule(
            int[] shifts, int[] remainingBits, long[] hiMasks, int[] outRow,
            int[] currWordIndex, int[] nextWordIndex, int typeBits, long bitMask) {
    }

    private static UnpackSchedule schedule(int typeBits, int bitWidth) {
        int lanes = FL_BLOCK_SIZE / typeBits;
        int[] shifts = new int[typeBits];
        int[] remainingBits = new int[typeBits];
        long[] hiMasks = new long[typeBits];
        int[] outRow = new int[typeBits];
        int[] currWordIndex = new int[typeBits];
        int[] nextWordIndex = new int[typeBits];
        for (int row = 0; row < typeBits; row++) {
            int currWord = (row * bitWidth) / typeBits;
            int nextWord = ((row + 1) * bitWidth) / typeBits;
            shifts[row] = (row * bitWidth) % typeBits;
            int rem = (nextWord > currWord) ? ((row + 1) * bitWidth) % typeBits : 0;
            remainingBits[row] = rem;
            hiMasks[row] = rem > 0 ? (1L << rem) - 1L : 0L;
            outRow[row] = FL_ORDER[row / 8] * 16 + (row % 8) * 128;
            currWordIndex[row] = lanes * currWord;
            nextWordIndex[row] = rem > 0 ? lanes * nextWord : 0;
        }
        long bitMask = bitWidth == 64 ? -1L : (1L << bitWidth) - 1L;
        return new UnpackSchedule(shifts, remainingBits, hiMasks, outRow, currWordIndex, nextWordIndex,
                typeBits, bitMask);
    }

    /// Unpacks a block a cut leaves out of the output partly (the offset or the row count), row by
    /// row, writing only the rows that land in `[0, rowCount)`. At most the first and the last block
    /// of a chunk come here, so one loop serves every width, reading and writing each element
    /// through a switch on it; the full blocks keep the per-width loops the JIT vectorizes.
    ///
    /// @param buf             the packed words
    /// @param sch             the unpack schedule of this width and bit width
    /// @param blockByteOff    byte offset of the block in `buf`
    /// @param blockLogicStart output row of the block's first value (negative inside the offset)
    /// @param rowCount        rows in the output
    /// @param out             the output, `rowCount` elements of the width
    private static void unpackPartialBlock(MemorySegment buf, UnpackSchedule sch, long blockByteOff,
            long blockLogicStart, long rowCount, MemorySegment out) {
        int typeBits = sch.typeBits();
        int lanes = FL_BLOCK_SIZE / typeBits;
        int elemBytes = typeBits / 8;
        for (int row = 0; row < typeBits; row++) {
            int shift = sch.shifts()[row];
            int rem = sch.remainingBits()[row];
            long baseIdx = blockLogicStart + sch.outRow()[row];
            long wordBase = blockByteOff + (long) sch.currWordIndex()[row] * elemBytes;
            long hiBase = blockByteOff + (long) sch.nextWordIndex()[row] * elemBytes;
            long hiMask = sch.hiMasks()[row];
            for (int lane = 0; lane < lanes; lane++) {
                long logicalIdx = baseIdx + lane;
                if (logicalIdx < 0 || logicalIdx >= rowCount) {
                    continue;
                }
                long src = readUnsigned(buf, typeBits, wordBase + (long) lane * elemBytes);
                long value;
                if (rem > 0) {
                    // src is zero-extended, so the shift leaves exactly the typeBits - shift low bits
                    long hi = readUnsigned(buf, typeBits, hiBase + (long) lane * elemBytes) & hiMask;
                    value = (src >>> shift) | (hi << (typeBits - shift));
                } else {
                    value = (src >>> shift) & sch.bitMask();
                }
                write(out, typeBits, logicalIdx, value);
            }
        }
    }

    /// The `typeBits`-wide element at `byteOffset`, zero-extended.
    private static long readUnsigned(MemorySegment buf, int typeBits, long byteOffset) {
        return switch (typeBits) {
            case 8 -> Byte.toUnsignedLong(buf.get(ValueLayout.JAVA_BYTE, byteOffset));
            case 16 -> Short.toUnsignedLong(buf.get(VortexFormat.LE_SHORT, byteOffset));
            case 32 -> Integer.toUnsignedLong(buf.get(VortexFormat.LE_INT, byteOffset));
            default -> buf.get(VortexFormat.LE_LONG, byteOffset);
        };
    }

    /// Writes the low `typeBits` bits of `value` as element `index` of `out`.
    private static void write(MemorySegment out, int typeBits, long index, long value) {
        switch (typeBits) {
            case 8 -> out.set(ValueLayout.JAVA_BYTE, index, (byte) value);
            case 16 -> out.set(VortexFormat.LE_SHORT, index * 2, (short) value);
            case 32 -> out.set(VortexFormat.LE_INT, index * 4, (int) value);
            default -> out.set(VortexFormat.LE_LONG, index * 8, value);
        }
    }

    /// Unpacks a block whose 1024 rows all land in the output: copies its packed words onto the heap,
    /// then runs each row through the lane loop of its width (`unpackRow8` … `unpackSpanningRow64`),
    /// which reads a typed array and writes a constant layout so C2 vectorizes it. The width
    /// switch runs once per row, not per lane.
    ///
    /// @param buf             the packed words
    /// @param sch             the unpack schedule of this width and bit width
    /// @param blockByteOff    byte offset of the block in `buf`
    /// @param words           heap scratch of one block of packed words, typed by the width
    /// @param blockLogicStart output row of the block's first value
    /// @param out             the output
    private static void unpackFullBlock(MemorySegment buf, UnpackSchedule sch, long blockByteOff, Object words,
            long blockLogicStart, MemorySegment out) {
        copyBlock(buf, blockByteOff, words);
        int typeBits = sch.typeBits();
        long elemBytes = typeBits / 8;
        long mask = sch.bitMask();
        int[] shifts = sch.shifts();
        int[] remainingBits = sch.remainingBits();
        int[] currWordIndex = sch.currWordIndex();
        int[] nextWordIndex = sch.nextWordIndex();
        int[] outRow = sch.outRow();
        long[] hiMasks = sch.hiMasks();
        for (int row = 0; row < typeBits; row++) {
            int shift = shifts[row];
            int word = currWordIndex[row];
            long outBase = (blockLogicStart + outRow[row]) * elemBytes;
            if (remainingBits[row] > 0) {
                int next = nextWordIndex[row];
                long hiMask = hiMasks[row];
                switch (typeBits) {
                    case 8 -> unpackSpanningRow8((byte[]) words, word, next, shift, (int) hiMask, out, outBase);
                    case 16 -> unpackSpanningRow16((char[]) words, word, next, shift, (int) hiMask, out, outBase);
                    case 32 -> unpackSpanningRow32((int[]) words, word, next, shift, (int) hiMask, out, outBase);
                    default -> unpackSpanningRow64((long[]) words, word, next, shift, hiMask, out, outBase);
                }
            } else {
                switch (typeBits) {
                    case 8 -> unpackRow8((byte[]) words, word, shift, (int) mask, out, outBase);
                    case 16 -> unpackRow16((char[]) words, word, shift, (int) mask, out, outBase);
                    case 32 -> unpackRow32((int[]) words, word, shift, (int) mask, out, outBase);
                    default -> unpackRow64((long[]) words, word, shift, mask, out, outBase);
                }
            }
        }
    }

    /// Copies one block of packed words from `buf` onto the heap, into `words`.
    private static void copyBlock(MemorySegment buf, long blockByteOff, Object words) {
        switch (words) {
            case byte[] w -> MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, blockByteOff, w, 0, w.length);
            case char[] w -> MemorySegment.copy(buf, LE_CHAR, blockByteOff, w, 0, w.length);
            case int[] w -> MemorySegment.copy(buf, VortexFormat.LE_INT, blockByteOff, w, 0, w.length);
            case long[] w -> MemorySegment.copy(buf, VortexFormat.LE_LONG, blockByteOff, w, 0, w.length);
            default -> throw new IllegalStateException("unexpected word array " + words.getClass());
        }
    }

    private static void unpackRow8(byte[] w, int word, int shift, int mask, MemorySegment out, long outBase) {
        for (int lane = 0; lane < 128; lane++) {
            out.set(ValueLayout.JAVA_BYTE, outBase + lane, (byte) (((w[word + lane] & 0xFF) >>> shift) & mask));
        }
    }

    private static void unpackRow16(char[] w, int word, int shift, int mask, MemorySegment out, long outBase) {
        for (int lane = 0; lane < 64; lane++) {
            out.set(VortexFormat.LE_SHORT, outBase + (long) lane * 2, (short) ((w[word + lane] >>> shift) & mask));
        }
    }

    private static void unpackRow32(int[] w, int word, int shift, int mask, MemorySegment out, long outBase) {
        for (int lane = 0; lane < 32; lane++) {
            out.set(VortexFormat.LE_INT, outBase + (long) lane * 4, (w[word + lane] >>> shift) & mask);
        }
    }

    private static void unpackRow64(long[] w, int word, int shift, long mask, MemorySegment out, long outBase) {
        for (int lane = 0; lane < 16; lane++) {
            out.set(VortexFormat.LE_LONG, outBase + (long) lane * 8, (w[word + lane] >>> shift) & mask);
        }
    }

    private static void unpackSpanningRow8(byte[] w, int word, int next, int shift, int hiMask,
            MemorySegment out, long outBase) {
        int up = 8 - shift;
        for (int lane = 0; lane < 128; lane++) {
            int value = ((w[word + lane] & 0xFF) >>> shift) | ((w[next + lane] & hiMask) << up);
            out.set(ValueLayout.JAVA_BYTE, outBase + lane, (byte) value);
        }
    }

    private static void unpackSpanningRow16(char[] w, int word, int next, int shift, int hiMask,
            MemorySegment out, long outBase) {
        int up = 16 - shift;
        for (int lane = 0; lane < 64; lane++) {
            int value = (w[word + lane] >>> shift) | ((w[next + lane] & hiMask) << up);
            out.set(VortexFormat.LE_SHORT, outBase + (long) lane * 2, (short) value);
        }
    }

    private static void unpackSpanningRow32(int[] w, int word, int next, int shift, int hiMask,
            MemorySegment out, long outBase) {
        int up = 32 - shift;
        for (int lane = 0; lane < 32; lane++) {
            int value = (w[word + lane] >>> shift) | ((w[next + lane] & hiMask) << up);
            out.set(VortexFormat.LE_INT, outBase + (long) lane * 4, value);
        }
    }

    private static void unpackSpanningRow64(long[] w, int word, int next, int shift, long hiMask,
            MemorySegment out, long outBase) {
        int up = 64 - shift;
        for (int lane = 0; lane < 16; lane++) {
            long value = (w[word + lane] >>> shift) | ((w[next + lane] & hiMask) << up);
            out.set(VortexFormat.LE_LONG, outBase + (long) lane * 8, value);
        }
    }

    private static void applyPatches(DecodeContext ctx, ProtoPatchesMetadata pm,
            MemorySegment out, int elemBytes) {
        long numPatches = pm.len();
        if (numPatches == 0) {
            return;
        }
        long offset = pm.offset();
        PType idxPtype = ptypeFromProto(pm.indices_ptype());
        if (!idxPtype.isUnsigned()) {
            throw new VortexException(EncodingId.FASTLANES_BITPACKED, "non-unsigned patch index ptype " + idxPtype);
        }

        MemorySegment idxSeg = ctx.decodeChildSegment(0, new DType.Primitive(idxPtype, false), numPatches);
        MemorySegment valSeg = ctx.decodeChildSegment(1, ctx.dtype(), numPatches);

        int idxBytes = idxPtype.byteSize();
        long n = ctx.rowCount();
        for (long i = 0; i < numPatches; i++) {
            long absIdx = readUnsigned(idxSeg, idxPtype.bits(), SegmentBroadcast.elementOffset(idxSeg, i, idxBytes)) - offset;
            if (absIdx < 0 || absIdx >= n) {
                throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                        "patch index " + absIdx + " out of range [0," + n + ")");
            }
            MemorySegment.copy(valSeg, SegmentBroadcast.elementOffset(valSeg, i, elemBytes),
                    out, absIdx * elemBytes, elemBytes);
        }
    }

    private static PType ptypeFromProto(io.github.dfa1.vortex.core.proto.ProtoPType proto) {
        return PType.fromOrdinal(proto.value());
    }
}
