package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.PTypeIO;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoWidenMetadata;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.DecimalArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.WidenedDecimalArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Read-only decoder for `vortex.widen` (Rust 0.95's `preview2026.11.0`): an integer or decimal
/// stored in a strictly narrower child of the same signedness or scale, which supplies the validity.
///
/// The metadata names the child's integer `PType` or decimal precision; the parent dtype supplies
/// the rest. As Rust's `WidenPlugin::deserialize`, children after the first and node buffers are
/// ignored: a later writer may append only what does not change the decoded values.
public final class WidenEncodingDecoder implements EncodingDecoder {

    /// Creates the decoder.
    public WidenEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_WIDEN;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        return Decoder.decode(ctx);
    }

    private static final class Decoder {

        static Array decode(DecodeContext ctx) {
            if (ctx.node().children().length == 0) {
                throw new VortexException(EncodingId.VORTEX_WIDEN, "Widen must carry at least one child");
            }
            ProtoWidenMetadata meta = metadata(ctx);
            return switch (ctx.dtype()) {
                case DType.Primitive(PType logical, boolean nullable) when logical.isInteger() && meta.integer() != null ->
                        integer(ctx, logical, PType.fromOrdinal(meta.integer()), nullable);
                case DType.Decimal logical when meta.decimal_precision() != null ->
                        decimal(ctx, logical, meta.decimal_precision());
                default -> throw new VortexException(EncodingId.VORTEX_WIDEN,
                        "child metadata does not match the parent dtype " + ctx.dtype());
            };
        }

        private static ProtoWidenMetadata metadata(DecodeContext ctx) {
            MemorySegment seg = ctx.metadata();
            if (seg == null) {
                throw new VortexException(EncodingId.VORTEX_WIDEN, "metadata must name the child type");
            }
            try {
                return ProtoWidenMetadata.decode(seg, 0, seg.byteSize());
            } catch (IOException e) {
                throw new VortexException(EncodingId.VORTEX_WIDEN, "invalid metadata: " + e.getMessage());
            }
        }

        /// Decodes the narrower child and copies it out at the logical width, sign- or
        /// zero-extended by the shared signedness, as Rust's execution casts it.
        private static Array integer(DecodeContext ctx, PType logical, PType stored, boolean nullable) {
            if (!stored.isInteger() || stored.isSigned() != logical.isSigned()) {
                throw new VortexException(EncodingId.VORTEX_WIDEN,
                        "requires values with the signedness of " + logical + ", got " + stored);
            }
            if (stored.byteSize() >= logical.byteSize()) {
                throw new VortexException(EncodingId.VORTEX_WIDEN,
                        "requires values narrower than " + logical + ", got " + stored);
            }
            long n = ctx.rowCount();
            Array child = ctx.decodeChild(0, new DType.Primitive(stored, nullable), n);
            MaskedArray.Unwrapped unwrapped = MaskedArray.unwrap(child);
            MemorySegment src = ctx.materialize(unwrapped.inner());
            int width = logical.byteSize();
            MemorySegment out = ctx.arena().allocate(Math.max(n * width, 1), width);
            extend(src, stored, out, logical, n);
            Array values = MaterializedArrays.of(ctx.dtype(), logical, n, out);
            return MaskedArray.wrapIfPresent(values, unwrapped.validity());
        }

        /// One loop per stored width: the width and signedness switch is hoisted out of the loop.
        private static void extend(MemorySegment src, PType stored, MemorySegment out, PType logical, long n) {
            int width = logical.byteSize();
            boolean signed = stored.isSigned();
            switch (stored.byteSize()) {
                case 1 -> {
                    for (long i = 0; i < n; i++) {
                        byte v = src.get(ValueLayout.JAVA_BYTE, i);
                        PTypeIO.set(out, i * width, logical, signed ? v : Byte.toUnsignedLong(v));
                    }
                }
                case 2 -> {
                    for (long i = 0; i < n; i++) {
                        short v = src.get(VortexFormat.LE_SHORT, i * 2);
                        PTypeIO.set(out, i * width, logical, signed ? v : Short.toUnsignedLong(v));
                    }
                }
                case 4 -> {
                    for (long i = 0; i < n; i++) {
                        int v = src.get(VortexFormat.LE_INT, i * 4);
                        PTypeIO.set(out, i * width, logical, signed ? v : Integer.toUnsignedLong(v));
                    }
                }
                default -> throw new VortexException(EncodingId.VORTEX_WIDEN, "unreachable stored width " + stored);
            }
        }

        private static Array decimal(DecodeContext ctx, DType.Decimal logical, int precision) {
            if (precision < 1 || precision > logical.precision()) {
                throw new VortexException(EncodingId.VORTEX_WIDEN,
                        "child precision " + precision + " is out of range for " + logical);
            }
            DType.Decimal stored = DType.Decimal.of(precision, logical.scale(), logical.nullable());
            if (stored.byteWidth() >= logical.byteWidth()) {
                throw new VortexException(EncodingId.VORTEX_WIDEN,
                        "requires values narrower than " + logical + ", got " + stored);
            }
            Array child = ctx.decodeChild(0, stored, ctx.rowCount());
            MaskedArray.Unwrapped unwrapped = MaskedArray.unwrap(child);
            if (!(unwrapped.inner() instanceof DecimalArray values)) {
                throw new VortexException(EncodingId.VORTEX_WIDEN,
                        "decimal child decoded to " + unwrapped.inner().getClass().getSimpleName());
            }
            return MaskedArray.wrapIfPresent(new WidenedDecimalArray(ctx.dtype(), values), unwrapped.validity());
        }
    }
}
