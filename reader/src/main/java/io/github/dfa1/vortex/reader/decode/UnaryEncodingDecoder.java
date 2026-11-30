package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoUnaryMetadata;
import io.github.dfa1.vortex.reader.array.Array;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Read-only decoder for `vortex.unary` (Rust 0.95's `vortex-elias-fano` crate, in no edition):
/// unsigned integers written as runs of set bits, each closed by one unset bit, in one LSB-first
/// bit buffer. A value `v` takes `v + 1` bits, so `n` values summing to `num_ones` take exactly
/// `n + num_ones` bits.
///
/// Validation as Rust's `UnaryData::from_buffer` and `UnaryData::validate`: a non-nullable unsigned
/// dtype, one buffer and no children, a bit offset below 8, a buffer holding every bit, the last
/// bit unset, exactly `num_ones` set bits, and every value fitting the ptype.
public final class UnaryEncodingDecoder implements EncodingDecoder {

    /// Creates the decoder.
    public UnaryEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_UNARY;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        return Decoder.decode(ctx);
    }

    /// The ptype of a non-nullable unsigned integer `dtype`, the only dtype `vortex.unary` and
    /// `vortex.elias_fano` take (neither has validity yet).
    static PType unsignedPType(DType dtype, EncodingId encoding) {
        if (dtype instanceof DType.Primitive(PType ptype, boolean nullable) && !nullable && ptype.isUnsigned()) {
            return ptype;
        }
        throw new VortexException(encoding, "requires a non-nullable unsigned integer dtype, got " + dtype);
    }

    /// The row count as a scratch-array length: these decoders widen to a `long[]`.
    static int scratchLength(long rows, EncodingId encoding) {
        if (rows < 0 || rows > Integer.MAX_VALUE - 8) {
            throw new VortexException(encoding, "cannot decode " + rows + " values in one array");
        }
        return (int) rows;
    }

    private static final class Decoder {

        static Array decode(DecodeContext ctx) {
            PType ptype = unsignedPType(ctx.dtype(), EncodingId.VORTEX_UNARY);
            int buffers = ctx.node().bufferIndices().length;
            if (buffers != 1 || ctx.node().children().length != 0) {
                throw new VortexException(EncodingId.VORTEX_UNARY, "requires one buffer and no children, got "
                        + buffers + " buffers and " + ctx.node().children().length + " children");
            }
            ProtoUnaryMetadata meta = metadata(ctx);
            int n = scratchLength(ctx.rowCount(), EncodingId.VORTEX_UNARY);
            long numOnes = meta.num_ones();
            int offset = meta.offset();
            if (Integer.compareUnsigned(offset, 8) >= 0) {
                throw new VortexException(EncodingId.VORTEX_UNARY,
                        "bit offset must be below 8, got " + Integer.toUnsignedString(offset));
            }
            // n + num_ones as a non-negative long: the bit count of the buffer
            if (Long.compareUnsigned(numOnes, Long.MAX_VALUE - n) > 0) {
                throw new VortexException(EncodingId.VORTEX_UNARY, n + " values with "
                        + Long.toUnsignedString(numOnes) + " set bits overflow the bit count");
            }
            long bits = n + numOnes;
            MemorySegment buf = ctx.buffer(0);
            if (buf.byteSize() * 8 - offset < bits) {
                throw new VortexException(EncodingId.VORTEX_UNARY, "needs " + bits + " bits from bit " + offset
                        + ", but its buffer holds " + buf.byteSize() + " bytes");
            }
            long[] values = new long[n];
            walk(buf, offset, bits, values);
            checkFits(values, ptype, numOnes);
            return MaterializedArrays.of(ctx.dtype(), ptype, n, PrimitiveArrays.fromLongs(values, ptype, ctx.arena()));
        }

        private static ProtoUnaryMetadata metadata(DecodeContext ctx) {
            MemorySegment seg = ctx.metadata();
            if (seg == null) {
                // prost decodes absent metadata to its defaults, as Rust's deserialize does
                return new ProtoUnaryMetadata(0L, 0);
            }
            try {
                return ProtoUnaryMetadata.decode(seg, 0, seg.byteSize());
            } catch (IOException e) {
                throw new VortexException(EncodingId.VORTEX_UNARY, "invalid metadata: " + e.getMessage());
            }
        }

        /// Fills `values` from the bits `[offset, offset + bits)`: each unset bit closes a value,
        /// whose length is the run of set bits before it. A word at a time, unset bits found with
        /// `numberOfTrailingZeros`. Exactly `values.length` unset bits, the last of them the last
        /// bit, is what leaves exactly `num_ones` set bits and an unset last bit, as Rust checks.
        private static void walk(MemorySegment buf, int offset, long bits, long[] values) {
            long end = offset + bits;
            long start = 0;
            int found = 0;
            for (long base = 0; base < end; base += Long.SIZE) {
                long unset = ~word(buf, base >>> 3);
                if (base == 0) {
                    unset &= -1L << offset;
                }
                if (end - base < Long.SIZE) {
                    unset &= (1L << (end - base)) - 1;
                }
                while (unset != 0) {
                    if (found == values.length) {
                        throw new VortexException(EncodingId.VORTEX_UNARY,
                                "holds more unset bits than its " + values.length + " values");
                    }
                    long pos = base + Long.numberOfTrailingZeros(unset) - offset;
                    values[found++] = pos - start;
                    start = pos + 1;
                    unset &= unset - 1;
                }
            }
            if (found != values.length || start != bits) {
                throw new VortexException(EncodingId.VORTEX_UNARY, "bits must close each of its " + values.length
                        + " values with an unset bit, ending with one; found " + found + " values");
            }
        }

        /// The 64 bits from byte `at`, little-endian, zero-padded past the buffer's end.
        private static long word(MemorySegment buf, long at) {
            if (at + Long.BYTES <= buf.byteSize()) {
                return buf.get(VortexFormat.LE_LONG, at);
            }
            long w = 0;
            for (long i = at; i < buf.byteSize(); i++) {
                w |= Byte.toUnsignedLong(buf.get(ValueLayout.JAVA_BYTE, i)) << ((i - at) * 8);
            }
            return w;
        }

        /// As Rust: values can only exceed the ptype when they sum past its maximum, so they are
        /// walked only then.
        private static void checkFits(long[] values, PType ptype, long numOnes) {
            if (ptype.byteSize() == Long.BYTES) {
                return;
            }
            long max = (1L << (ptype.byteSize() * 8)) - 1;
            if (Long.compareUnsigned(numOnes, max) <= 0) {
                return;
            }
            for (long v : values) {
                if (v > max) {
                    throw new VortexException(EncodingId.VORTEX_UNARY, "holds a value that does not fit " + ptype);
                }
            }
        }
    }
}
