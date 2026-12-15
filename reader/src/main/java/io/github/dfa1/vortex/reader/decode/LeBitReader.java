package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static io.github.dfa1.vortex.core.io.VortexFormat.LE_LONG;

/// Little-endian bit reader over a [MemorySegment].
///
/// Bits are packed LSB-first within each byte (pcodec wire format convention).
/// Bit 0 of the stream is the LSB of byte 0; bit 8 is the LSB of byte 1.
final class LeBitReader {

    private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;
    /// Widest read one 8-byte load serves: the load starts at the current byte, so up to 7 of its
    /// 64 bits sit before the read.
    static final int FAST_MAX_BITS = 56;

    private final MemorySegment data;
    /// Last byte index an 8-byte load can start at; negative when the data is shorter than 8 bytes.
    private final long fastLimit;
    private long bitPos;

    /// Wrap `data` for LSB-first sequential reads from bit position 0.
    ///
    /// @param data backing segment
    public LeBitReader(MemorySegment data) {
        this.data = data;
        this.fastLimit = data.byteSize() - Long.BYTES;
        this.bitPos = 0;
    }

    /// Read `n` bits (0 ≤ n ≤ 64) from the stream, LSB-first.
    ///
    /// @param n bit count, 0..64 inclusive
    /// @return value with low `n` bits set from the stream
    public long readBits(int n) {
        long byteIndex = bitPos >>> 3;
        // unsigned: a negative n from a corrupt stream takes the byte-by-byte path, which reads nothing
        if (Integer.compareUnsigned(n, FAST_MAX_BITS) <= 0 && byteIndex <= fastLimit) {
            long value = peek(data, bitPos, n);
            bitPos += n;
            return value;
        }
        return readBitsByByte(n);
    }

    /// The `n` bits (0 ≤ n ≤ 56) at bit `bitPos` of `data`, with one unaligned 8-byte load, as
    /// pcodec's `BitReader`; the caller guarantees the load is in bounds.
    ///
    /// @param data   the stream
    /// @param bitPos bit position of the first bit, LSB-first
    /// @param n      bit count, 0..56
    /// @return the bits
    static long peek(MemorySegment data, long bitPos, int n) {
        long word = data.get(LE_LONG, bitPos >>> 3);
        return (word >>> (bitPos & 7)) & ((1L << n) - 1);
    }

    /// The `n` bits (0 ≤ n ≤ 64) at bit `bitPos` of `data` with two loads, for a run of reads some of
    /// which are wider than one load serves (a float's 64-bit offsets): the low 32 bits, then the
    /// rest, with no branch on the width. The caller guarantees both loads are in bounds: each starts
    /// before `bitPos + n` or at `bitPos + 32`, within 8 bytes of the last bit read.
    ///
    /// @param data   the stream
    /// @param bitPos bit position of the first bit, LSB-first
    /// @param n      bit count, 0..64
    /// @return the bits
    static long peekTwoLoads(MemorySegment data, long bitPos, int n) {
        int low = Math.min(n, 32);
        return peek(data, bitPos, low) | peek(data, bitPos + 32, n - low) << 32;
    }

    /// Whether every [#peek(MemorySegment, long, int)] and [#peekTwoLoads(MemorySegment, long, int)]
    /// that starts before `bits` past the current position stays inside the data: a caller that
    /// bounds a run of reads by `bits` then reads them unchecked.
    ///
    /// @param bits an upper bound on how far past the current position the run's reads start
    /// @return `true` when none of those loads can run past the data
    boolean fitsUnchecked(long bits) {
        // a two-load read's second load starts up to 32 bits past the last bit read
        return ((bitPos + bits) >>> 3) + Integer.BYTES <= fastLimit;
    }

    /// The backing segment, for a caller that decodes a run of reads with the position in a local.
    ///
    /// @return the segment
    MemorySegment data() {
        return data;
    }

    /// The current position, in bits from the start.
    ///
    /// @return the bit position
    long bitPosition() {
        return bitPos;
    }

    /// Moves to `bitPos`, after a caller read up to there itself.
    ///
    /// @param bitPos the new bit position
    void seek(long bitPos) {
        this.bitPos = bitPos;
    }

    // Byte by byte: reads wider than 56 bits, and the last 7 bytes, where an 8-byte load would
    // run past the data and a truncated stream must fail as VortexException.
    private long readBitsByByte(int n) {
        long result = 0L;
        int remaining = n;
        int shift = 0;
        while (remaining > 0) {
            int byteIndex = (int) (bitPos >>> 3);
            int bitInByte = (int) (bitPos & 7);
            int available = 8 - bitInByte;
            int take = Math.min(remaining, available);
            int b;
            try {
                b = data.get(BYTE, byteIndex) & 0xFF;
            } catch (IndexOutOfBoundsException e) {
                throw new VortexException("pco: truncated data at bit " + bitPos, e);
            }
            result |= (long) ((b >>> bitInByte) & ((1 << take) - 1)) << shift;
            shift += take;
            remaining -= take;
            bitPos += take;
        }
        return result;
    }

    /// Discard bits to align the stream to the next byte boundary.
    public void alignToByte() {
        int bitsInCurrentByte = (int) (bitPos & 7);
        if (bitsInCurrentByte != 0) {
            bitPos += 8 - bitsInCurrentByte;
        }
    }
}
