package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.compute.FastLanes;
import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.simd.SimdOperations;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;
import io.github.dfa1.vortex.core.proto.ProtoBitPackedMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Write-only encoder for `fastlanes.bitpacked`.
public final class BitpackedEncodingEncoder implements EncodingEncoder {

    /// Creates the encoder.
    public BitpackedEncodingEncoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.FASTLANES_BITPACKED;
    }

    /// Rust's `BitPackingScheme` verdict (`vortex-btrblocks` `schemes/integer/bitpacking.rs`):
    /// skip negative arrays, which bit-pack only at full width, else defer to the sample.
    @Override
    public Estimate expectedRatio(DType dtype, ArrayAndStats data, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        return data.stats().minIsNegative(ptype) ? Estimate.SKIP : Estimate.COMPLETE;
    }

    @Override
    public boolean accepts(DType dtype) {
        if (!(dtype instanceof DType.Primitive p)) {
            return false;
        }
        return p.ptype().isInteger();
    }

    /// A nullable array keeps its validity as a trailing `vortex.bool` child, after any patches,
    /// as Rust's `BitPackedArray` does.
    @Override
    public boolean acceptsNullable(DType dtype) {
        return accepts(dtype);
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        if (data instanceof NullableData nullable) {
            return encodeNullable(dtype, nullable, ctx);
        }
        PType ptype = ((DType.Primitive) dtype).ptype();
        long[] longs = PrimitiveArrays.toLongs(data, ptype, EncodingId.FASTLANES_BITPACKED);
        EncodeResult packed = encodeLongs(ptype, longs, ctx);
        return packed != null ? packed : new PrimitiveEncodingEncoder().encode(dtype, data, ctx);
    }

    /// Bits a packed width must save over the native one: Rust's `MIN_BITS_SAVED` (0.96,
    /// vortex-data/vortex#12179). Saving one bit does not pay for the FastLanes padding.
    private static final int MIN_BITS_SAVED = 2;

    /// Rust's `should_pack`: whether packing at `bitWidth` saves at least [#MIN_BITS_SAVED] bits.
    static boolean shouldPack(PType ptype, int bitWidth) {
        return ptype.bits() - bitWidth >= MIN_BITS_SAVED;
    }

    /// Rust's `BitPackingScheme::compress` run directly, as FoR runs it on its residuals: packed
    /// at one global width, or kept a `vortex.primitive` when that width saves too few bits
    /// (`compress_global` returns `None`).
    ///
    /// @param dtype the non-negative integer dtype
    /// @param data  the values, dense or a [NullableData]
    /// @param ctx   the encode context
    /// @return the bit-packed or canonical array
    static EncodeResult encodeLeaf(DType dtype, Object data, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData(Object values1, boolean[] validity1)) {
            validity = validity1;
            values = values1;
        }
        long[] longs = PrimitiveArrays.toLongs(values, ptype, EncodingId.FASTLANES_BITPACKED);
        long typeMask = FastLanes.lowMask(ptype.bits());
        int[] bitWidthFreq = new int[ptype.bits() + 1];
        for (int i = 0; i < longs.length; i++) {
            int width = validity == null || validity[i] ? Long.SIZE - Long.numberOfLeadingZeros(longs[i] & typeMask) : 0;
            bitWidthFreq[width]++;
        }
        if (!shouldPack(ptype, bestBitWidth(bitWidthFreq, ptype.byteSize() + 4, longs.length))) {
            return new PrimitiveEncodingEncoder().encode(dtype, data, ctx);
        }
        return new BitpackedEncodingEncoder().encode(dtype, data, ctx);
    }

    /// Rust's `bitpack_encode_unchecked`: every value packed at `bitWidth`, without patches or
    /// stats, and a nullable array's validity as the last child. The caller guarantees the values
    /// fit, as ALP-RD's dictionary codes and right parts do by construction.
    ///
    /// @param dtype    the unsigned integer dtype of the values
    /// @param data     the values, dense or a [NullableData]
    /// @param bitWidth the width every value is packed at
    /// @param ctx      the encode context
    /// @return the bit-packed array
    static EncodeResult encodeAtWidth(DType dtype, Object data, int bitWidth, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData(Object values1, boolean[] validity1)) {
            validity = validity1;
            values = values1;
        }
        long[] longs = PrimitiveArrays.toLongs(values, ptype, EncodingId.FASTLANES_BITPACKED);
        MemorySegment packed = packFastLanes(longs, longs.length, bitWidth, ptype.bits(), ctx.arena());
        byte[] metaBytes = new ProtoBitPackedMetadata(bitWidth, 0, null).encode();
        EncodeNode root = new EncodeNode(EncodingId.FASTLANES_BITPACKED, MemorySegment.ofArray(metaBytes),
                new EncodeNode[0], new int[]{0});
        EncodeResult result = new EncodeResult(root, List.of(EncodedBuffer.of(packed, ptype)), null, null);
        return validity == null ? result : result.withValidity(validity, ctx);
    }

    /// Rust's `bitpack_encode` on a nullable array: the bit-width histogram counts a null at width
    /// 0 and only valid values become patches (`bit_width_histogram`, `gather_patches`). A null slot
    /// is zeroed first, which gives both, and packs as Rust packs the zero an Arrow null holds.
    private static EncodeResult encodeNullable(DType dtype, NullableData data, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        long[] longs = PrimitiveArrays.toLongs(data.values(), ptype, EncodingId.FASTLANES_BITPACKED).clone();
        boolean[] validity = data.validity();
        for (int i = 0; i < longs.length; i++) {
            if (!validity[i]) {
                longs[i] = 0;
            }
        }
        EncodeResult packed = encodeLongs(ptype, longs, ctx);
        if (packed == null) {
            return new PrimitiveEncodingEncoder().encode(dtype, data, ctx);
        }
        MinMax stats = ZoneMapStats.of(dtype.withNullable(false), data);
        return new EncodeResult(packed.rootNode(), packed.encodedBuffers(), PrimitiveEncodingEncoder.minOf(stats),
                PrimitiveEncodingEncoder.maxOf(stats)).withValidity(validity, ctx);
    }

    /// @return the bit-packed array, or `null` when packing would not save enough bits
    private static EncodeResult encodeLongs(PType ptype, long[] longs, EncodeContext ctx) {
        int n = longs.length;
        int typeBits = ptype.bits();
        long typeMask = FastLanes.lowMask(typeBits);
        boolean unsign = ptype.isUnsigned();

        long signedMin = 0L;
        long signedMax = 0L;
        int[] bitWidthFreq = new int[typeBits + 1];

        if (n > 0) {
            // Min/max and the histogram in one pass: the loop is memory-bound, so reading the
            // values once beats a separately vectorized min/max pass (measured, #475). Unsigned
            // order is signed order with the sign bit flipped, so one branch-free body serves both
            // signednesses. A width of 0 needs no branch either: numberOfLeadingZeros(0) is 64.
            //
            // Four interleaved histograms and four bounds per side: neighboring values mostly share a
            // width, so a single histogram increments the same counter back to back and each row
            // waits on the previous row's store; one running bound is likewise a dependency chain
            // (NEON has no 64-bit min/max). Independent copies, merged once, measured 1.55x.
            long flip = unsign ? Long.MIN_VALUE : 0L;
            int stride = typeBits + 1;
            int[] freq = new int[4 * stride];
            long min0 = Long.MAX_VALUE;
            long min1 = Long.MAX_VALUE;
            long min2 = Long.MAX_VALUE;
            long min3 = Long.MAX_VALUE;
            long max0 = Long.MIN_VALUE;
            long max1 = Long.MIN_VALUE;
            long max2 = Long.MIN_VALUE;
            long max3 = Long.MIN_VALUE;
            int i = 0;
            for (; i + 4 <= n; i += 4) {
                long v0 = longs[i];
                long v1 = longs[i + 1];
                long v2 = longs[i + 2];
                long v3 = longs[i + 3];
                min0 = Math.min(min0, v0 ^ flip);
                min1 = Math.min(min1, v1 ^ flip);
                min2 = Math.min(min2, v2 ^ flip);
                min3 = Math.min(min3, v3 ^ flip);
                max0 = Math.max(max0, v0 ^ flip);
                max1 = Math.max(max1, v1 ^ flip);
                max2 = Math.max(max2, v2 ^ flip);
                max3 = Math.max(max3, v3 ^ flip);
                freq[Long.SIZE - Long.numberOfLeadingZeros(v0 & typeMask)]++;
                freq[stride + Long.SIZE - Long.numberOfLeadingZeros(v1 & typeMask)]++;
                freq[2 * stride + Long.SIZE - Long.numberOfLeadingZeros(v2 & typeMask)]++;
                freq[3 * stride + Long.SIZE - Long.numberOfLeadingZeros(v3 & typeMask)]++;
            }
            for (; i < n; i++) {
                long v = longs[i];
                min0 = Math.min(min0, v ^ flip);
                max0 = Math.max(max0, v ^ flip);
                freq[Long.SIZE - Long.numberOfLeadingZeros(v & typeMask)]++;
            }
            for (int w = 0; w < stride; w++) {
                bitWidthFreq[w] = freq[w] + freq[stride + w] + freq[2 * stride + w] + freq[3 * stride + w];
            }
            signedMin = Math.min(Math.min(min0, min1), Math.min(min2, min3)) ^ flip;
            signedMax = Math.max(Math.max(max0, max1), Math.max(max2, max3)) ^ flip;
        }
        boolean hasNegative = !unsign && signedMin < 0;

        // Match Rust's bitpack_encode: refuse signed arrays with negatives. The cascade is
        // expected to FoR-shift them to non-negative first. Fall back to full type width here
        // so callers without FoR still produce a valid (un-compressed) result.
        if (hasNegative) {
            MemorySegment widePacked = packFastLanes(longs, n, typeBits, typeBits, ctx.arena());
            byte[] wideMeta = new ProtoBitPackedMetadata(typeBits, 0, null).encode();
            ProtoScalarValue wideMin = statsBytes(ptype, signedMin);
            ProtoScalarValue wideMax = statsBytes(ptype, signedMax);
            EncodeNode wideRoot = new EncodeNode(EncodingId.FASTLANES_BITPACKED,
                    MemorySegment.ofArray(wideMeta), new EncodeNode[0], new int[]{0});
            return new EncodeResult(wideRoot, List.of(EncodedBuffer.of(widePacked, ptype)), wideMin, wideMax);
        }

        int bitWidth = bestBitWidth(bitWidthFreq, ptype.byteSize() + 4, n);
        if (!shouldPack(ptype, bitWidth)) {
            return null;
        }

        MemorySegment packed = packFastLanes(longs, n, bitWidth, typeBits, ctx.arena());

        ProtoScalarValue statsMin = n > 0 ? statsBytes(ptype, signedMin) : null;
        ProtoScalarValue statsMax = n > 0 ? statsBytes(ptype, signedMax) : null;

        // The histogram already counts the values wider than bitWidth: the patches.
        int numPatches = 0;
        for (int width = bitWidth + 1; width < bitWidthFreq.length; width++) {
            numPatches += bitWidthFreq[width];
        }

        if (numPatches == 0) {
            byte[] metaBytes = new ProtoBitPackedMetadata(bitWidth, 0, null).encode();
            EncodeNode root = new EncodeNode(EncodingId.FASTLANES_BITPACKED, MemorySegment.ofArray(metaBytes),
                    new EncodeNode[0], new int[]{0});
            return new EncodeResult(root, List.of(EncodedBuffer.of(packed, ptype)), statsMin, statsMax);
        }

        long[] patchIdx = new long[numPatches];
        long[] patchVal = new long[numPatches];
        long packCap = 1L << bitWidth;
        for (int i = 0, p = 0; p < numPatches; i++) {
            if (Long.compareUnsigned(longs[i] & typeMask, packCap) >= 0) {
                patchIdx[p] = i;
                patchVal[p] = longs[i];
                p++;
            }
        }

        // Rust's gather_patches records each 1024-value chunk's first patch, and compress_patches
        // narrows the indices and those chunk offsets and keeps equal values as a constant
        // (vortex-btrblocks schemes/patches.rs): children [indices, values, chunk_offsets]
        PatchBuffers patchBuffers = PatchBuffers.of(patchIdx, n, ctx);
        List<EncodedBuffer> buffers = new ArrayList<>(List.of(EncodedBuffer.of(packed, ptype)));
        EncodeNode[] patchNodes = patchBuffers.append(patchVal, ptype, buffers, ctx);
        patchNodes[0] = patchNodes[0].withStats(patchIndexStats(patchIdx, n, patchBuffers.indexType()));
        byte[] metaBytes = new ProtoBitPackedMetadata(bitWidth, 0, patchBuffers.meta(numPatches)).encode();
        EncodeNode root = new EncodeNode(EncodingId.FASTLANES_BITPACKED, MemorySegment.ofArray(metaBytes),
                patchNodes, new int[]{0});
        return new EncodeResult(root, buffers, statsMin, statsMax);
    }

    /// The stats Rust leaves on the patch indices of a bit-packed array (#821). They come from two steps:
    ///
    /// 1. `gather_patches` stores the indices in a type picked by the array's length
    ///    ([#gatheredIndexType(int)]).
    /// 2. `compress_patches` narrows them to the smallest unsigned type that holds the largest index.
    ///    Finding that type computes the indices' min, max and null count, which Rust caches on the array.
    ///
    /// When the narrowed type is the gathered one, Rust keeps the same array, and the stats with it.
    /// When it is smaller, the cast builds a new array, which has none.
    ///
    /// @param indices     the patch positions, ascending, at least one
    /// @param length      the number of values in the bit-packed array
    /// @param narrowed    the type the indices are written in, the narrowest that holds the largest
    /// @return min, max and a null count of 0, or [NodeStats#NONE] when the indices were narrowed
    static NodeStats patchIndexStats(long[] indices, int length, PType narrowed) {
        if (narrowed != gatheredIndexType(length)) {
            return NodeStats.NONE;
        }
        // ascending, so the first index is the smallest and the last the largest
        ProtoScalarValue min = ProtoScalarValue.ofUint64Value(indices[0]);
        ProtoScalarValue max = ProtoScalarValue.ofUint64Value(indices[indices.length - 1]);
        long nullCount = 0;
        return new NodeStats(min, max, null, null, null, nullCount, null, null);
    }

    /// The type Rust's `gather_patches` stores patch indices in, by the array's length
    /// (`bitpack_compress/global.rs`): U8 under 255 values, U16 under 65,535, else U32 (an `int`
    /// length never reaches Rust's U64).
    ///
    /// @param length the number of values in the bit-packed array
    /// @return the index type before narrowing
    static PType gatheredIndexType(int length) {
        if (length < 0xFF) {
            return PType.U8;
        }
        if (length < 0xFFFF) {
            return PType.U16;
        }
        return PType.U32;
    }

    /// Picks the bit-width that minimizes `packed_bytes + exceptions_bytes`.
    /// Mirrors `vortex-fastlanes::bitpack_compress::best_bit_width`.
    static int bestBitWidth(int[] bitWidthFreq, int bytesPerException, int n) {
        if (n == 0) {
            return 0;
        }
        long bestCost = (long) n * bytesPerException;
        int bestWidth = 0;
        long numPacked = 0;
        for (int width = 0; width < bitWidthFreq.length; width++) {
            long packedCost = ((long) width * n + 7L) / 8L;
            numPacked += bitWidthFreq[width];
            long exceptionsCost = (n - numPacked) * bytesPerException;
            long cost = packedCost + exceptionsCost;
            if (cost < bestCost) {
                bestCost = cost;
                bestWidth = width;
            }
        }
        return bestWidth;
    }

    private static MemorySegment packFastLanes(long[] values, int n, int bitWidth, int typeBits, Arena arena) {
        if (bitWidth == 0 || n == 0) {
            return MemorySegment.ofArray(new byte[0]);
        }
        int lanes = 1024 / typeBits;
        int blockCount = (n + 1023) / 1024;
        int wordsPerBlock = bitWidth * lanes;
        MemorySegment seg = arena.allocate((long) blockCount * 128 * bitWidth);
        // One block's packed words, stored once each: the segment is never read back, and the
        // per-width store switch runs once per block, not once per word.
        long[] words = new long[wordsPerBlock];
        // The kernel packs full blocks only; a partial tail block is zero-padded into scratch.
        long[] tail = null;
        SimdOperations ops = SimdOperationsSupport.preferred();

        for (int block = 0; block < blockCount; block++) {
            int blockStart = block * 1024;
            if (blockStart + 1024 <= n) {
                ops.packBlock(values, blockStart, bitWidth, typeBits, words);
            } else {
                if (tail == null) {
                    tail = new long[1024];
                }
                int remaining = n - blockStart;
                System.arraycopy(values, blockStart, tail, 0, remaining);
                Arrays.fill(tail, remaining, 1024, 0L);
                ops.packBlock(tail, 0, bitWidth, typeBits, words);
            }
            storeWords(seg, (long) block * 128 * bitWidth, words, typeBits);
        }
        return seg;
    }

    // Stores one block's words at their type width, little-endian.
    private static void storeWords(MemorySegment seg, long off, long[] words, int typeBits) {
        switch (typeBits) {
            case 8 -> {
                for (int i = 0; i < words.length; i++) {
                    seg.set(ValueLayout.JAVA_BYTE, off + i, (byte) words[i]);
                }
            }
            case 16 -> {
                for (int i = 0; i < words.length; i++) {
                    seg.set(VortexFormat.LE_SHORT, off + 2L * i, (short) words[i]);
                }
            }
            case 32 -> {
                for (int i = 0; i < words.length; i++) {
                    seg.set(VortexFormat.LE_INT, off + 4L * i, (int) words[i]);
                }
            }
            case 64 -> MemorySegment.copy(words, 0, seg, VortexFormat.LE_LONG, off, words.length);
            default ->
                    throw new VortexException(EncodingId.FASTLANES_BITPACKED, "unsupported typeBits: " + typeBits);
        }
    }

    private static ProtoScalarValue statsBytes(PType ptype, long value) {
        if (ptype.isUnsigned()) {
            return ProtoScalarValue.ofUint64Value(value);
        }
        return ProtoScalarValue.ofInt64Value(value);
    }
}
