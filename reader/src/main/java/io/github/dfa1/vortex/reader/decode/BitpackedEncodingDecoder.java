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
            fastlanesUnpackToSeg(packed, bitWidth, offset, typeBits, rowCount, output);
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

    /// Unpacks every block into `output`. A block whose 1024 rows all land in the output is first
    /// copied onto the heap, into an array of the element's width, and unpacked from there: C2
    /// (JDK 25) vectorizes the lane loop of a heap array read and a segment write, but keeps a
    /// segment-to-segment loop scalar because it cannot rule out the two segments overlapping
    /// (#922). The copy is one block of packed words, `128 * bitWidth` bytes. A block the offset
    /// or the row count cuts is unpacked in place, checking each row.
    private static void fastlanesUnpackToSeg(
            MemorySegment buf, int bitWidth, int offset, int typeBits, long rowCount,
            MemorySegment output) {
        if (bitWidth == 0) {
            return;
        }
        switch (typeBits) {
            case 8 -> unpackLoop8(buf, bitWidth, offset, rowCount, output);
            case 16 -> unpackLoop16(buf, bitWidth, offset, rowCount, output);
            case 32 -> unpackLoop32(buf, bitWidth, offset, rowCount, output);
            case 64 -> unpackLoop64(buf, bitWidth, offset, rowCount, output);
            default ->
                    throw new VortexException(EncodingId.FASTLANES_BITPACKED, "unsupported typeBits: " + typeBits);
        }
    }

    /// Per-row unpack schedule for one FastLanes block, precomputed once per decode call. Every
    /// array is indexed by `row` in `[0, typeBits)`. This setup is identical for the 8/16/32/64-bit
    /// unpackers, so it lives here; the per-element unpack loops stay specialized per width because
    /// their typed `ValueLayout` access must constant-fold for the JIT to vectorize them.
    ///
    /// @param shifts            low-bit shift to apply to the current word, per row
    /// @param remainingBits     bits spilling into the next word (0 when the value fits one word)
    /// @param currentBits       bits taken from the current word (`bitWidth - remainingBits`)
    /// @param loMasks           mask for the low part read from the current word
    /// @param hiMasks           mask for the high part read from the next word
    /// @param currWordByteBase  byte offset of the current word within the block
    /// @param nextWordByteBase  byte offset of the next word within the block
    /// @param outRowByteOff     byte offset of the row within the transposed output block
    /// @param currWordIndex     element index of the current word within the block
    /// @param nextWordIndex     element index of the next word within the block
    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives that flow through the unpack loops without ever being compared.
    private record UnpackSchedule(
            int[] shifts, int[] remainingBits, int[] currentBits,
            long[] loMasks, long[] hiMasks,
            long[] currWordByteBase, long[] nextWordByteBase, long[] outRowByteOff,
            int[] currWordIndex, int[] nextWordIndex) {
    }

    private static UnpackSchedule schedule(int typeBits, int bitWidth) {
        int lanes = 1024 / typeBits;
        int elemBytes = typeBits / 8;
        int[] shifts = new int[typeBits];
        int[] remainingBits = new int[typeBits];
        int[] currentBits = new int[typeBits];
        long[] loMasks = new long[typeBits];
        long[] hiMasks = new long[typeBits];
        long[] currWordByteBase = new long[typeBits];
        long[] nextWordByteBase = new long[typeBits];
        long[] outRowByteOff = new long[typeBits];
        int[] currWordIndex = new int[typeBits];
        int[] nextWordIndex = new int[typeBits];
        for (int row = 0; row < typeBits; row++) {
            int currWord = (row * bitWidth) / typeBits;
            int nextWord = ((row + 1) * bitWidth) / typeBits;
            shifts[row] = (row * bitWidth) % typeBits;
            int rem = (nextWord > currWord) ? ((row + 1) * bitWidth) % typeBits : 0;
            remainingBits[row] = rem;
            int curr = bitWidth - rem;
            currentBits[row] = curr;
            loMasks[row] = rem > 0 ? (1L << curr) - 1L : 0L;
            hiMasks[row] = rem > 0 ? (1L << rem) - 1L : 0L;
            currWordByteBase[row] = (long) lanes * currWord * elemBytes;
            nextWordByteBase[row] = rem > 0 ? (long) lanes * nextWord * elemBytes : 0L;
            int o = row / 8;
            int s = row % 8;
            outRowByteOff[row] = (long) (FL_ORDER[o] * 16 + s * 128) * elemBytes;
            currWordIndex[row] = lanes * currWord;
            nextWordIndex[row] = rem > 0 ? lanes * nextWord : 0;
        }
        return new UnpackSchedule(shifts, remainingBits, currentBits, loMasks, hiMasks,
                currWordByteBase, nextWordByteBase, outRowByteOff, currWordIndex, nextWordIndex);
    }

    private static void unpackLoop8(MemorySegment buf, int bitWidth, int offset, long rowCount, MemorySegment out) {
        final int lanes = 128;
        long totalElems = rowCount + offset;
        int blockCount = (int) ((totalElems + 1023) / 1024);
        long bitMask = (1L << bitWidth) - 1L;
        int mask = (int) bitMask;

        UnpackSchedule sch = schedule(8, bitWidth);
        int[] shifts = sch.shifts();
        int[] remainingBits = sch.remainingBits();
        int[] currentBits = sch.currentBits();
        long[] loMasks = sch.loMasks();
        long[] hiMasks = sch.hiMasks();
        long[] currWordByteBase = sch.currWordByteBase();
        long[] nextWordByteBase = sch.nextWordByteBase();
        long[] outRowByteOff = sch.outRowByteOff();
        int[] currWordIndex = sch.currWordIndex();
        int[] nextWordIndex = sch.nextWordIndex();
        byte[] words = new byte[totalElems >= FL_BLOCK_SIZE ? 128 * bitWidth : 0];

        long blockByteOff = 0L;
        long blockByteStride = 128L * bitWidth;
        for (int block = 0; block < blockCount; block++, blockByteOff += blockByteStride) {
            long blockLogicStart = block * 1024L - offset;
            boolean fullBlock = blockLogicStart >= 0 && blockLogicStart + 1023L < rowCount;
            long blockOutByteBase = blockLogicStart;

            if (fullBlock) {
                MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, blockByteOff, words, 0, words.length);
                for (int row = 0; row < 8; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    long outBase = blockOutByteBase + outRowByteOff[row];
                    int word = currWordIndex[row];
                    if (rem > 0) {
                        int next = nextWordIndex[row];
                        int loMask = (int) loMasks[row];
                        int hiMask = (int) hiMasks[row];
                        for (int lane = 0; lane < 128; lane++) {
                            int value = (((words[word + lane] & 0xFF) >>> shift) & loMask) | (((words[next + lane] & 0xFF) & hiMask) << curr);
                            out.set(ValueLayout.JAVA_BYTE, outBase + lane, (byte) value);
                        }
                    } else {
                        for (int lane = 0; lane < 128; lane++) {
                            out.set(ValueLayout.JAVA_BYTE, outBase + lane, (byte) (((words[word + lane] & 0xFF) >>> shift) & mask));
                        }
                    }
                }
            } else {
                for (int row = 0; row < 8; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    int o = row / 8;
                    int s = row % 8;
                    long baseIdx = blockLogicStart + FL_ORDER[o] * 16 + s * 128;
                    long wordBase = blockByteOff + currWordByteBase[row];
                    long hiBase = rem > 0 ? blockByteOff + nextWordByteBase[row] : 0L;
                    long loMask = loMasks[row];
                    long hiMask = hiMasks[row];
                    for (int lane = 0; lane < lanes; lane++) {
                        long logicalIdx = baseIdx + lane;
                        if (logicalIdx < 0 || logicalIdx >= rowCount) {
                            continue;
                        }
                        long src = Byte.toUnsignedLong(buf.get(ValueLayout.JAVA_BYTE, wordBase + lane));
                        long value;
                        if (rem > 0) {
                            long lo = (src >>> shift) & loMask;
                            long hi = Byte.toUnsignedLong(buf.get(ValueLayout.JAVA_BYTE, hiBase + lane)) & hiMask;
                            value = lo | (hi << curr);
                        } else {
                            value = (src >>> shift) & bitMask;
                        }
                        out.set(ValueLayout.JAVA_BYTE, logicalIdx, (byte) value);
                    }
                }
            }
        }
    }

    private static void unpackLoop16(MemorySegment buf, int bitWidth, int offset, long rowCount, MemorySegment out) {
        final int lanes = 64;
        long totalElems = rowCount + offset;
        int blockCount = (int) ((totalElems + 1023) / 1024);
        long bitMask = (1L << bitWidth) - 1L;
        int mask = (int) bitMask;

        UnpackSchedule sch = schedule(16, bitWidth);
        int[] shifts = sch.shifts();
        int[] remainingBits = sch.remainingBits();
        int[] currentBits = sch.currentBits();
        long[] loMasks = sch.loMasks();
        long[] hiMasks = sch.hiMasks();
        long[] currWordByteBase = sch.currWordByteBase();
        long[] nextWordByteBase = sch.nextWordByteBase();
        long[] outRowByteOff = sch.outRowByteOff();
        int[] currWordIndex = sch.currWordIndex();
        int[] nextWordIndex = sch.nextWordIndex();
        char[] words = new char[totalElems >= FL_BLOCK_SIZE ? 64 * bitWidth : 0];

        long blockByteOff = 0L;
        long blockByteStride = 128L * bitWidth;
        for (int block = 0; block < blockCount; block++, blockByteOff += blockByteStride) {
            long blockLogicStart = block * 1024L - offset;
            boolean fullBlock = blockLogicStart >= 0 && blockLogicStart + 1023L < rowCount;
            long blockOutByteBase = blockLogicStart * 2L;

            if (fullBlock) {
                MemorySegment.copy(buf, LE_CHAR, blockByteOff, words, 0, words.length);
                for (int row = 0; row < 16; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    long outBase = blockOutByteBase + outRowByteOff[row];
                    int word = currWordIndex[row];
                    if (rem > 0) {
                        int next = nextWordIndex[row];
                        int loMask = (int) loMasks[row];
                        int hiMask = (int) hiMasks[row];
                        for (int lane = 0; lane < 64; lane++) {
                            int value = ((words[word + lane] >>> shift) & loMask) | ((words[next + lane] & hiMask) << curr);
                            out.set(VortexFormat.LE_SHORT, outBase + (long) lane * 2, (short) value);
                        }
                    } else {
                        for (int lane = 0; lane < 64; lane++) {
                            out.set(VortexFormat.LE_SHORT, outBase + (long) lane * 2, (short) ((words[word + lane] >>> shift) & mask));
                        }
                    }
                }
            } else {
                for (int row = 0; row < 16; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    int o = row / 8;
                    int s = row % 8;
                    long baseIdx = blockLogicStart + FL_ORDER[o] * 16 + s * 128;
                    long wordBase = blockByteOff + currWordByteBase[row];
                    long hiBase = rem > 0 ? blockByteOff + nextWordByteBase[row] : 0L;
                    long loMask = loMasks[row];
                    long hiMask = hiMasks[row];
                    for (int lane = 0; lane < lanes; lane++) {
                        long logicalIdx = baseIdx + lane;
                        if (logicalIdx < 0 || logicalIdx >= rowCount) {
                            continue;
                        }
                        long src = Short.toUnsignedLong(buf.get(VortexFormat.LE_SHORT, wordBase + (long) lane * 2));
                        long value;
                        if (rem > 0) {
                            long lo = (src >>> shift) & loMask;
                            long hi = Short.toUnsignedLong(buf.get(VortexFormat.LE_SHORT, hiBase + (long) lane * 2)) & hiMask;
                            value = lo | (hi << curr);
                        } else {
                            value = (src >>> shift) & bitMask;
                        }
                        out.set(VortexFormat.LE_SHORT, logicalIdx * 2, (short) value);
                    }
                }
            }
        }
    }

    private static void unpackLoop32(MemorySegment buf, int bitWidth, int offset, long rowCount, MemorySegment out) {
        final int lanes = 32;
        long totalElems = rowCount + offset;
        int blockCount = (int) ((totalElems + 1023) / 1024);
        long bitMask = (1L << bitWidth) - 1L;
        int mask = (int) bitMask;

        UnpackSchedule sch = schedule(32, bitWidth);
        int[] shifts = sch.shifts();
        int[] remainingBits = sch.remainingBits();
        int[] currentBits = sch.currentBits();
        long[] loMasks = sch.loMasks();
        long[] hiMasks = sch.hiMasks();
        long[] currWordByteBase = sch.currWordByteBase();
        long[] nextWordByteBase = sch.nextWordByteBase();
        long[] outRowByteOff = sch.outRowByteOff();
        int[] currWordIndex = sch.currWordIndex();
        int[] nextWordIndex = sch.nextWordIndex();
        int[] words = new int[totalElems >= FL_BLOCK_SIZE ? 32 * bitWidth : 0];

        long blockByteOff = 0L;
        long blockByteStride = 128L * bitWidth;
        for (int block = 0; block < blockCount; block++, blockByteOff += blockByteStride) {
            long blockLogicStart = block * 1024L - offset;
            boolean fullBlock = blockLogicStart >= 0 && blockLogicStart + 1023L < rowCount;
            long blockOutByteBase = blockLogicStart * 4L;

            if (fullBlock) {
                MemorySegment.copy(buf, VortexFormat.LE_INT, blockByteOff, words, 0, words.length);
                for (int row = 0; row < 32; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    long outBase = blockOutByteBase + outRowByteOff[row];
                    int word = currWordIndex[row];
                    if (rem > 0) {
                        int next = nextWordIndex[row];
                        int loMask = (int) loMasks[row];
                        int hiMask = (int) hiMasks[row];
                        for (int lane = 0; lane < 32; lane++) {
                            int value = ((words[word + lane] >>> shift) & loMask) | ((words[next + lane] & hiMask) << curr);
                            out.set(VortexFormat.LE_INT, outBase + (long) lane * 4, value);
                        }
                    } else {
                        for (int lane = 0; lane < 32; lane++) {
                            out.set(VortexFormat.LE_INT, outBase + (long) lane * 4, ((words[word + lane] >>> shift) & mask));
                        }
                    }
                }
            } else {
                for (int row = 0; row < 32; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    int o = row / 8;
                    int s = row % 8;
                    long baseIdx = blockLogicStart + FL_ORDER[o] * 16 + s * 128;
                    long wordBase = blockByteOff + currWordByteBase[row];
                    long hiBase = rem > 0 ? blockByteOff + nextWordByteBase[row] : 0L;
                    long loMask = loMasks[row];
                    long hiMask = hiMasks[row];
                    for (int lane = 0; lane < lanes; lane++) {
                        long logicalIdx = baseIdx + lane;
                        if (logicalIdx < 0 || logicalIdx >= rowCount) {
                            continue;
                        }
                        long src = Integer.toUnsignedLong(buf.get(VortexFormat.LE_INT, wordBase + (long) lane * 4));
                        long value;
                        if (rem > 0) {
                            long lo = (src >>> shift) & loMask;
                            long hi = Integer.toUnsignedLong(buf.get(VortexFormat.LE_INT, hiBase + (long) lane * 4)) & hiMask;
                            value = lo | (hi << curr);
                        } else {
                            value = (src >>> shift) & bitMask;
                        }
                        out.set(VortexFormat.LE_INT, logicalIdx * 4, (int) value);
                    }
                }
            }
        }
    }

    private static void unpackLoop64(MemorySegment buf, int bitWidth, int offset, long rowCount, MemorySegment out) {
        final int lanes = 16;
        long totalElems = rowCount + offset;
        int blockCount = (int) ((totalElems + 1023) / 1024);
        long bitMask = bitWidth == 64 ? -1L : (1L << bitWidth) - 1L;

        UnpackSchedule sch = schedule(64, bitWidth);
        int[] shifts = sch.shifts();
        int[] remainingBits = sch.remainingBits();
        int[] currentBits = sch.currentBits();
        long[] loMasks = sch.loMasks();
        long[] hiMasks = sch.hiMasks();
        long[] currWordByteBase = sch.currWordByteBase();
        long[] nextWordByteBase = sch.nextWordByteBase();
        long[] outRowByteOff = sch.outRowByteOff();
        int[] currWordIndex = sch.currWordIndex();
        int[] nextWordIndex = sch.nextWordIndex();
        long[] words = new long[totalElems >= FL_BLOCK_SIZE ? 16 * bitWidth : 0];

        long blockByteOff = 0L;
        long blockByteStride = 128L * bitWidth;
        for (int block = 0; block < blockCount; block++, blockByteOff += blockByteStride) {
            long blockLogicStart = block * 1024L - offset;
            boolean fullBlock = blockLogicStart >= 0 && blockLogicStart + 1023L < rowCount;
            long blockOutByteBase = blockLogicStart * 8L;

            if (fullBlock) {
                MemorySegment.copy(buf, VortexFormat.LE_LONG, blockByteOff, words, 0, words.length);
                for (int row = 0; row < 64; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    long outBase = blockOutByteBase + outRowByteOff[row];
                    int word = currWordIndex[row];
                    if (rem > 0) {
                        int next = nextWordIndex[row];
                        long loMask = loMasks[row];
                        long hiMask = hiMasks[row];
                        for (int lane = 0; lane < 16; lane++) {
                            long value = ((words[word + lane] >>> shift) & loMask) | ((words[next + lane] & hiMask) << curr);
                            out.set(VortexFormat.LE_LONG, outBase + (long) lane * 8, value);
                        }
                    } else {
                        for (int lane = 0; lane < 16; lane++) {
                            out.set(VortexFormat.LE_LONG, outBase + (long) lane * 8, ((words[word + lane] >>> shift) & bitMask));
                        }
                    }
                }
            } else {
                for (int row = 0; row < 64; row++) {
                    int shift = shifts[row];
                    int rem = remainingBits[row];
                    int curr = currentBits[row];
                    int o = row / 8;
                    int s = row % 8;
                    long baseIdx = blockLogicStart + FL_ORDER[o] * 16 + s * 128;
                    long wordBase = blockByteOff + currWordByteBase[row];
                    long hiBase = rem > 0 ? blockByteOff + nextWordByteBase[row] : 0L;
                    long loMask = loMasks[row];
                    long hiMask = hiMasks[row];
                    for (int lane = 0; lane < lanes; lane++) {
                        long logicalIdx = baseIdx + lane;
                        if (logicalIdx < 0 || logicalIdx >= rowCount) {
                            continue;
                        }
                        long src = buf.get(VortexFormat.LE_LONG, wordBase + (long) lane * 8);
                        long value;
                        if (rem > 0) {
                            long lo = (src >>> shift) & loMask;
                            long hi = buf.get(VortexFormat.LE_LONG, hiBase + (long) lane * 8) & hiMask;
                            value = lo | (hi << curr);
                        } else {
                            value = (src >>> shift) & bitMask;
                        }
                        out.set(VortexFormat.LE_LONG, logicalIdx * 8, value);
                    }
                }
            }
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

        MemorySegment idxSeg = ctx.decodeChildSegment(0, new DType.Primitive(idxPtype, false), numPatches);
        MemorySegment valSeg = ctx.decodeChildSegment(1, ctx.dtype(), numPatches);

        int idxBytes = idxPtype.byteSize();
        long n = ctx.rowCount();
        for (long i = 0; i < numPatches; i++) {
            long absIdx = readUnsignedIdx(idxSeg, SegmentBroadcast.elementOffset(idxSeg, i, idxBytes), idxPtype) - offset;
            if (absIdx < 0 || absIdx >= n) {
                throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                        "patch index " + absIdx + " out of range [0," + n + ")");
            }
            MemorySegment.copy(valSeg, SegmentBroadcast.elementOffset(valSeg, i, elemBytes),
                    out, absIdx * elemBytes, elemBytes);
        }
    }

    private static long readUnsignedIdx(MemorySegment seg, long off, PType ptype) {
        return switch (ptype) {
            case U8 -> Byte.toUnsignedLong(seg.get(ValueLayout.JAVA_BYTE, off));
            case U16 -> Short.toUnsignedLong(seg.get(VortexFormat.LE_SHORT, off));
            case U32 -> Integer.toUnsignedLong(seg.get(VortexFormat.LE_INT, off));
            case U64 -> seg.get(VortexFormat.LE_LONG, off);
            default -> throw new VortexException(EncodingId.FASTLANES_BITPACKED,
                    "non-unsigned patch index ptype " + ptype);
        };
    }

    private static PType ptypeFromProto(io.github.dfa1.vortex.core.proto.ProtoPType proto) {
        return PType.fromOrdinal(proto.value());
    }
}
