package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.compute.FastLanes;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/// A FastLanes bit packer written from the layout, independently of [BitpackedEncodingDecoder],
/// so decoder tests can build bit-packed children holding real values.
final class FastLanesTestPacker {

    private FastLanesTestPacker() {
    }

    /// Packs `logical` the FastLanes way: per 1024-element block, lane `l` holds the values at
    /// `iterateIndex(row, l)` for `row` in `[0, typeBits)` as a little-endian bit stream of
    /// `bitWidth` words, interleaved so word `w` of lane `l` sits at word index `w * lanes + l`.
    static MemorySegment pack(long[] logical, int bitWidth, int typeBits) {
        int lanes = 1024 / typeBits;
        int blocks = (logical.length + 1023) / 1024;
        ByteBuffer out = ByteBuffer.allocate(blocks * 128 * bitWidth).order(ByteOrder.LITTLE_ENDIAN);
        for (int block = 0; block < blocks; block++) {
            long[][] words = new long[lanes][bitWidth];
            for (int lane = 0; lane < lanes; lane++) {
                for (int row = 0; row < typeBits; row++) {
                    int idx = block * 1024 + FastLanes.iterateIndex(row, lane);
                    long v = idx < logical.length ? logical[idx] : 0L;
                    int bitPos = row * bitWidth;
                    int word = bitPos / typeBits;
                    int shift = bitPos % typeBits;
                    words[lane][word] |= v << shift;
                    if (shift + bitWidth > typeBits) {
                        words[lane][word + 1] |= v >>> (typeBits - shift);
                    }
                }
            }
            for (int w = 0; w < bitWidth; w++) {
                for (int lane = 0; lane < lanes; lane++) {
                    long word = words[lane][w];
                    switch (typeBits) {
                        case 8 -> out.put((byte) word);
                        case 16 -> out.putShort((short) word);
                        case 32 -> out.putInt((int) word);
                        default -> out.putLong(word);
                    }
                }
            }
        }
        MemorySegment seg = Arena.ofAuto().allocate(out.capacity(), 8);
        seg.copyFrom(MemorySegment.ofArray(out.array()));
        return seg;
    }
}
