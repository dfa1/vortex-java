package io.github.dfa1.vortex.reader.array;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Bit ranges of an LSB-first bitmap (bit `i` is bit `i & 7` of byte `i >>> 3`), written a byte at a
/// time where the range covers whole bytes. Bool arrays materialize through these instead of a
/// callback per row (#921). The destination must be zeroed: only set bits are written.
final class BitRanges {

    private BitRanges() {
    }

    /// Sets bits `[from, from + count)` of `dst`.
    ///
    /// @param dst   the zeroed bitmap
    /// @param from  first bit
    /// @param count bits to set
    static void set(MemorySegment dst, long from, long count) {
        long end = from + count;
        long i = from;
        for (; i < end && (i & 7) != 0; i++) {
            setBit(dst, i);
        }
        long wholeBytes = (end - i) >>> 3;
        if (wholeBytes > 0) {
            dst.asSlice(i >>> 3, wholeBytes).fill((byte) -1);
            i += wholeBytes << 3;
        }
        for (; i < end; i++) {
            setBit(dst, i);
        }
    }

    /// Copies bits `[0, count)` of `src` to bits `[at, at + count)` of `dst`. Bits of `src` past
    /// `count` are not read into `dst`, whatever they hold.
    ///
    /// @param src   the source bitmap
    /// @param dst   the zeroed destination bitmap
    /// @param at    first destination bit
    /// @param count bits to copy
    static void copy(MemorySegment src, MemorySegment dst, long at, long count) {
        long i = 0;
        if ((at & 7) == 0) {
            long wholeBytes = count >>> 3;
            MemorySegment.copy(src, 0, dst, at >>> 3, wholeBytes);
            i = wholeBytes << 3;
        }
        for (; i < count; i++) {
            if ((src.get(ValueLayout.JAVA_BYTE, i >>> 3) & 0xff & (1 << (i & 7))) != 0) {
                setBit(dst, at + i);
            }
        }
    }

    /// Sets bit `i` of `dst`.
    ///
    /// @param dst the bitmap
    /// @param i   the bit
    static void setBit(MemorySegment dst, long i) {
        byte old = dst.get(ValueLayout.JAVA_BYTE, i >>> 3);
        dst.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) ((old & 0xff) | (1 << (i & 7))));
    }
}
