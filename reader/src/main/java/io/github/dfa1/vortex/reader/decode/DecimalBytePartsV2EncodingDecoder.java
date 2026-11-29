package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoDecimalBytePartsV2Metadata;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.LazyDecimalBytePartsArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/// Read-only decoder for `vortex.decimal_byte_parts.v2` (Rust 0.95's `preview2026.11.0`): byte
/// parts with lower parts. The first child is the signed most significant part, with the decimal's
/// nullability; one to three non-nullable `u64` children follow, most significant first, each a
/// 64-bit window of the value. A precision up to 38 allows one lower part, a wider one three, as
/// Rust's `max_lower_parts`. As Rust's `v2::deserialize`, children after the declared ones and node
/// buffers are ignored.
public final class DecimalBytePartsV2EncodingDecoder implements EncodingDecoder {

    private static final int MAX_LOWER_PARTS = 3;

    /// Creates the decoder.
    public DecimalBytePartsV2EncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        if (!(ctx.dtype() instanceof DType.Decimal decimal)) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2, "expected a decimal dtype, got " + ctx.dtype());
        }
        ProtoDecimalBytePartsV2Metadata meta = metadata(ctx);
        int lowerPartCount = meta.lower_part_ptypes().size();
        if (lowerPartCount < 1 || lowerPartCount > MAX_LOWER_PARTS) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2,
                    "v2 carries 1 to " + MAX_LOWER_PARTS + " lower parts, got " + lowerPartCount);
        }
        int maxForPrecision = maxLowerParts(decimal);
        if (lowerPartCount > maxForPrecision) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2,
                    decimal + " allows at most " + maxForPrecision + " lower parts, got " + lowerPartCount);
        }
        if (ctx.node().children().length < 1 + lowerPartCount) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2,
                    "v2 expects the msp child plus one child per lower part, got " + ctx.node().children().length
                            + " children for " + lowerPartCount + " lower parts");
        }
        PType mspPtype = PType.fromOrdinal(meta.msp_ptype().value());
        if (!mspPtype.isInteger() || !mspPtype.isSigned()) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2,
                    "MSP must have a signed integer dtype, got " + mspPtype);
        }
        long n = ctx.rowCount();
        Array msp = ctx.decodeChild(0, new DType.Primitive(mspPtype, decimal.nullable()), n);
        List<Array> lowerParts = new ArrayList<>(lowerPartCount);
        for (int idx = 0; idx < lowerPartCount; idx++) {
            PType ptype = PType.fromOrdinal(meta.lower_part_ptypes().get(idx));
            if (ptype != PType.U64) {
                throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2,
                        "lower part " + idx + " ptype must be U64, got " + ptype);
            }
            lowerParts.add(ctx.decodeChild(1 + idx, DTypes.U64, n));
        }
        // A nullable decimal carries its validity on the msp child; hoisted to the outside, as the
        // v1 decoder does, so consumers see null rows instead of reading them.
        MaskedArray.Unwrapped unwrapped = MaskedArray.unwrap(msp);
        return MaskedArray.wrapIfPresent(
                new LazyDecimalBytePartsArray(ctx.dtype(), n, unwrapped.inner(), lowerParts), unwrapped.validity());
    }

    private static ProtoDecimalBytePartsV2Metadata metadata(DecodeContext ctx) {
        MemorySegment seg = ctx.metadata();
        if (seg == null) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2, "missing metadata");
        }
        try {
            return ProtoDecimalBytePartsV2Metadata.decode(seg, 0, seg.byteSize());
        } catch (IOException e) {
            throw new VortexException(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2, "invalid metadata: " + e.getMessage());
        }
    }

    /// Rust's `max_lower_parts`: none up to an `i64` value, one for an `i128`, three for an `i256`.
    private static int maxLowerParts(DType.Decimal decimal) {
        return switch (decimal.byteWidth()) {
            case 16 -> 1;
            case 32 -> MAX_LOWER_PARTS;
            default -> 0;
        };
    }
}
