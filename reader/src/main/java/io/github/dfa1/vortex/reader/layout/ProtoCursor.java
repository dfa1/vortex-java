package io.github.dfa1.vortex.reader.layout;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Minimal forward cursor over a protobuf byte range within a [MemorySegment]. Reads only the
/// varints and length-delimited fields the zoned and dict layout metadata use; any malformed or
/// unexpected wire shape is reported as a failure so the caller can bail rather than misread.
final class ProtoCursor {
    static final int WIRE_VARINT = 0;
    static final int WIRE_I64 = 1;
    static final int WIRE_LEN = 2;
    static final int WIRE_I32 = 5;

    private final MemorySegment segment;
    private long pos;
    private final long end;

    ProtoCursor(MemorySegment segment, long start, long end) {
        this.segment = segment;
        this.pos = start;
        this.end = end;
    }

    boolean hasRemaining() {
        return pos < end;
    }

    /// Reads a base-128 varint, or `-1` when it runs past the end or does not fit 64 bits (a 10th
    /// byte may only carry bit 0).
    ///
    /// `-1` is also the decoding of a valid `u64::MAX`; callers treat any negative result as an
    /// error, which is right for tags and lengths, where such huge values are invalid anyway.
    long readVarint() {
        long result = 0;
        for (int shift = 0; shift < 64 && pos < end; shift += 7) {
            int b = segment.get(ValueLayout.JAVA_BYTE, pos++) & 0xff;
            if (shift == 63 && b > 1) {
                return -1;
            }
            result |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        return -1;
    }

    /// Skips a field of the given wire type, returning `false` on an unknown type or overrun.
    boolean skipField(int wireType) {
        return switch (wireType) {
            case WIRE_VARINT -> readVarint() >= 0;
            case WIRE_I64 -> advance(8);
            case WIRE_I32 -> advance(4);
            case WIRE_LEN -> {
                long len = readVarint();
                yield len >= 0 && advance(len);
            }
            default -> false;
        };
    }

    /// Reads an `AggregateSpecProto` length-delimited message and returns its `id` (field 1),
    /// or `null` if the message is malformed or carries no id.
    String readAggregateSpecId() {
        long len = readVarint();
        // Overflow-safe bound: pos <= end holds throughout, so end - pos never overflows; a
        // varint-derived len up to Long.MAX_VALUE would overflow pos + len to negative and slip
        // past a pos + len > end guard, then advance pos past the segment.
        if (len < 0 || len > end - pos) {
            return null;
        }
        long messageEnd = pos + len;
        String id = null;
        while (pos < messageEnd) {
            long tag = readVarint();
            if (tag < 0) {
                return null;
            }
            int fieldNumber = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7);
            if (fieldNumber == 1 && wireType == WIRE_LEN) {
                id = readString(messageEnd);
                if (id == null) {
                    return null;
                }
            } else if (!skipField(wireType)) {
                return null;
            }
        }
        return id;
    }

    private String readString(long limit) {
        long len = readVarint();
        // Overflow-safe bound (see readAggregateSpecId): compare against limit - pos, never
        // pos + len. If a prior varint pushed pos past limit, limit - pos is negative and any
        // non-negative len is rejected, so we never size new byte[(int) len] from an
        // attacker-controlled, overflowed length.
        if (len < 0 || len > limit - pos) {
            return null;
        }
        byte[] bytes = new byte[(int) len];
        MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, pos, bytes, 0, (int) len);
        pos += len;
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private boolean advance(long count) {
        // Overflow-safe bound: pos <= end holds throughout, so end - pos never overflows,
        // whereas pos + count could overflow to negative for a varint-derived count near
        // Long.MAX_VALUE and slip past a pos + count > end guard.
        if (count < 0 || count > end - pos) {
            return false;
        }
        pos += count;
        return true;
    }
}
