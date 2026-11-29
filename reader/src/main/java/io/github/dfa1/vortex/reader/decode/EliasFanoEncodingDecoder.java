package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoEliasFanoMetadata;
import io.github.dfa1.vortex.reader.array.Array;

import java.io.IOException;
import java.lang.foreign.MemorySegment;

/// Read-only decoder for `vortex.elias_fano` (Rust 0.95's `vortex-elias-fano` crate, in no
/// edition): sorted unsigned integers split into a high part, kept as the number of values in each
/// bucket, and a low part of `lower_bits` bits per value.
///
/// Child 0, `upper`, holds one U64 count per bucket (Rust's encoder writes it as `vortex.unary`);
/// child 1, `lower`, holds each value's low bits at the array's own dtype. Value `i` is
/// `(bucket << lower_bits) | lower[i]`, its bucket the one whose counts reach past `i`.
///
/// Validation as Rust's `EliasFano::validate`, `EliasFanoPlugin::deserialize` and the decode's own
/// checks: a non-nullable unsigned dtype, no buffers and two children, `lower_bits` below the bit
/// width, at most `2^(bit width - lower_bits)` buckets, counts summing to the row count, and no
/// low value above `lower_bits`.
public final class EliasFanoEncodingDecoder implements EncodingDecoder {

    private static final DType UPPER_DTYPE = new DType.Primitive(PType.U64, false);

    /// Creates the decoder.
    public EliasFanoEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_ELIAS_FANO;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        return Decoder.decode(ctx);
    }

    private static final class Decoder {

        static Array decode(DecodeContext ctx) {
            PType ptype = UnaryEncodingDecoder.unsignedPType(ctx.dtype(), EncodingId.VORTEX_ELIAS_FANO);
            int buffers = ctx.node().bufferIndices().length;
            if (buffers != 0 || ctx.node().children().length != 2) {
                throw new VortexException(EncodingId.VORTEX_ELIAS_FANO, "requires no buffers and two children, got "
                        + buffers + " buffers and " + ctx.node().children().length + " children");
            }
            ProtoEliasFanoMetadata meta = metadata(ctx);
            int width = ptype.byteSize() * 8;
            int lowerBits = meta.lower_bits();
            if (Integer.compareUnsigned(lowerBits, width) >= 0) {
                throw new VortexException(EncodingId.VORTEX_ELIAS_FANO, "lower_bits must be below the bit width of "
                        + ptype + ", got " + Integer.toUnsignedString(lowerBits));
            }
            long numBuckets = meta.num_buckets();
            int highBits = width - lowerBits;
            if (highBits < Long.SIZE && Long.compareUnsigned(numBuckets, 1L << highBits) > 0) {
                throw new VortexException(EncodingId.VORTEX_ELIAS_FANO, "can have at most 2^" + highBits
                        + " buckets, got " + Long.toUnsignedString(numBuckets));
            }
            int buckets = UnaryEncodingDecoder.scratchLength(numBuckets, EncodingId.VORTEX_ELIAS_FANO);
            int n = UnaryEncodingDecoder.scratchLength(ctx.rowCount(), EncodingId.VORTEX_ELIAS_FANO);

            Array upper = ctx.decodeChild(0, UPPER_DTYPE, buckets);
            Array lower = ctx.decodeChild(1, ctx.dtype(), n);
            long[] counts = PrimitiveArrays.toLongs(ctx.materialize(upper), 0, buckets, PType.U64,
                    EncodingId.VORTEX_ELIAS_FANO);
            // the low parts, rewritten in place into the values
            long[] values = PrimitiveArrays.toLongs(ctx.materialize(lower), 0, n, ptype, EncodingId.VORTEX_ELIAS_FANO);
            join(counts, values, lowerBits);
            return MaterializedArrays.of(ctx.dtype(), ptype, n, PrimitiveArrays.fromLongs(values, ptype, ctx.arena()));
        }

        private static ProtoEliasFanoMetadata metadata(DecodeContext ctx) {
            MemorySegment seg = ctx.metadata();
            if (seg == null) {
                // prost decodes absent metadata to its defaults, as Rust's deserialize does
                return new ProtoEliasFanoMetadata(0, 0L);
            }
            try {
                return ProtoEliasFanoMetadata.decode(seg, 0, seg.byteSize());
            } catch (IOException e) {
                throw new VortexException(EncodingId.VORTEX_ELIAS_FANO, "invalid metadata: " + e.getMessage());
            }
        }

        /// Rewrites each low part in `values` as `(bucket << lowerBits) | low`. A count is checked
        /// before its run is written, so a malformed file cannot run past `values`.
        private static void join(long[] counts, long[] values, int lowerBits) {
            int n = values.length;
            int i = 0;
            long stray = 0;
            for (int bucket = 0; bucket < counts.length; bucket++) {
                long count = counts[bucket];
                if (count < 0 || count > n - i) {
                    throw new VortexException(EncodingId.VORTEX_ELIAS_FANO,
                            "bucket counts sum past the array's " + n + " values");
                }
                long high = (long) bucket << lowerBits;
                for (int end = i + (int) count; i < end; i++) {
                    stray |= values[i];
                    values[i] |= high;
                }
            }
            if (i != n) {
                throw new VortexException(EncodingId.VORTEX_ELIAS_FANO,
                        "bucket counts sum to " + i + ", not the array's " + n + " values");
            }
            if ((stray >>> lowerBits) != 0) {
                throw new VortexException(EncodingId.VORTEX_ELIAS_FANO, "low bits must fit in lower_bits");
            }
        }
    }
}
