package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.LazyConstantBoolArray;
import io.github.dfa1.vortex.reader.array.LazyConstantByteArray;
import io.github.dfa1.vortex.reader.array.LazyConstantDecimalArray;
import io.github.dfa1.vortex.reader.array.LazyConstantDoubleArray;
import io.github.dfa1.vortex.reader.array.LazyConstantFloat16Array;
import io.github.dfa1.vortex.reader.array.LazyConstantFloatArray;
import io.github.dfa1.vortex.reader.array.LazyConstantIntArray;
import io.github.dfa1.vortex.reader.array.LazyConstantLongArray;
import io.github.dfa1.vortex.reader.array.LazyConstantShortArray;
import io.github.dfa1.vortex.reader.array.LazyDecimalArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.NullArray;
import io.github.dfa1.vortex.reader.array.VarBinConstantArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.util.Arrays;

/// Read-only decoder for `vortex.constant`.
public final class ConstantEncodingDecoder implements EncodingDecoder {

    /// A scalar with no value set: decodes as `0`, `false` or empty bytes, the placeholder under
    /// a null constant's all-invalid validity.
    private static final ProtoScalarValue NO_VALUE = ScalarArrays.NO_VALUE;

    /// Creates the decoder.
    public ConstantEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_CONSTANT;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        MemorySegment scalarBuf = ctx.buffer(0);
        ProtoScalarValue scalar;
        try {
            scalar = ProtoScalarValue.decode(scalarBuf, 0, scalarBuf.byteSize());
        } catch (IOException e) {
            throw new VortexException(EncodingId.VORTEX_CONSTANT, "invalid scalar value", e);
        }

        return arrayFromScalar(ctx, scalar, ctx.dtype(), ctx.rowCount());
    }

    /// Builds the constant array for `scalar` interpreted as `dtype`, broadcast to `n` rows.
    /// Recurses for Extension (its storage dtype) and Variant (the wrapped inner scalar).
    private static Array arrayFromScalar(DecodeContext ctx, ProtoScalarValue scalar, DType dtype, long n) {
        if (dtype instanceof DType.Null) {
            return new NullArray(dtype, n);
        }
        // Null scalar (proto null_value tag present) means every row is null (#246). Rust
        // canonicalizes it to the dtype's own array with every row invalid, so a reader sees an
        // all-null I64? chunk as any other masked I64? chunk, not as a NullArray it cannot cast.
        if (scalar.null_value() != null) {
            Array placeholder = placeholder(ctx, dtype.withNullable(false), n);
            if (placeholder == null) {
                return new NullArray(dtype, n);
            }
            return new MaskedArray(placeholder, new LazyConstantBoolArray(DTypes.BOOL, n, false));
        }
        if (dtype instanceof DType.Variant) {
            // A constant variant wraps a typed inner scalar (Scalar::variant(inner)); the
            // physical storage is the inner-typed constant array. The VariantArray wrapper
            // re-applies the logical Variant dtype.
            io.github.dfa1.vortex.core.proto.ProtoScalar inner = scalar.variant_value();
            if (inner == null || inner.value() == null) {
                throw new VortexException(EncodingId.VORTEX_CONSTANT, "constant variant missing variant_value");
            }
            DType innerDtype = VariantEncodingDecoder.dtypeFromProto(inner.dtype(), ctx.registry());
            return arrayFromScalar(ctx, inner.value(), innerDtype, n);
        }
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            return decodeString(scalar, dtype, n);
        }
        if (dtype instanceof DType.Bool) {
            return decodeBool(dtype, scalar, n);
        }
        if (dtype instanceof DType.Decimal) {
            return decodeDecimal(dtype, scalar, n);
        }
        if (ScalarArrays.isNested(dtype)) {
            // Rust 0.95 writes a constant chunk of a list, fixed-size list, map or struct column
            return ScalarArrays.build(ctx.arena(), dtype, repeat(scalar, n));
        }
        if (dtype instanceof DType.Extension ext) {
            if (!(ext.storageDType() instanceof DType.Primitive sp)) {
                // an extension scalar is its storage's scalar (Rust's ExtScalar): a constant uuid,
                // json or geometry column decodes as its constant storage
                return arrayFromScalar(ctx, scalar, ext.storageDType(), n);
            }
            // Build the constant storage directly under the Extension dtype. No materialization:
            // extension consumers read storage through its family typed-getter (see
            // ExtensionStorage.epochInteger), so a lazy constant array works and stays O(1).
            return constantPrimitive(dtype, sp.ptype(), scalar, n);
        }
        if (!(dtype instanceof DType.Primitive p)) {
            throw new VortexException(EncodingId.VORTEX_CONSTANT, "unsupported dtype " + dtype);
        }
        return constantPrimitive(dtype, p.ptype(), scalar, n);
    }

    /// Builds a metadata-only constant primitive array carrying `outDtype` — used for both
    /// bare primitive constants and extension constants (whose primitive storage is relabeled
    /// with the extension's logical dtype). O(1): no buffer is allocated.
    ///
    /// @param outDtype logical dtype the returned array reports
    /// @param ptype    physical storage ptype of the constant value
    /// @param scalar   the constant scalar value
    /// @param n        row count
    /// @return a lazy constant array of length `n`
    private static Array constantPrimitive(DType outDtype, PType ptype, ProtoScalarValue scalar, long n) {
        long rawBits = scalarToRawBits(scalar);
        return switch (ptype) {
            case I64, U64 -> new LazyConstantLongArray(outDtype, n, rawBits);
            case I32, U32 -> new LazyConstantIntArray(outDtype, n, (int) rawBits);
            case F64 -> new LazyConstantDoubleArray(outDtype, n, Double.longBitsToDouble(rawBits));
            case F32 -> new LazyConstantFloatArray(outDtype, n, Float.intBitsToFloat((int) rawBits));
            case F16 -> new LazyConstantFloat16Array(outDtype, n, (short) rawBits);
            case I16, U16 -> new LazyConstantShortArray(outDtype, n, (short) rawBits);
            case I8, U8 -> new LazyConstantByteArray(outDtype, n, (byte) rawBits);
            default -> throw new VortexException(EncodingId.VORTEX_CONSTANT, "unsupported ptype " + ptype);
        };
    }

    /// The value under a null constant's all-invalid validity: a constant `0`, `false`, `""` or
    /// zero decimal of `dtype`, empty lists and zeroed fixed-size lists and structs, or `null` for
    /// a dtype with no such scalar.
    ///
    /// ponytail: a variant (or an extension over Null, Variant or Union storage) has no placeholder
    /// and stays a NullArray; a nested placeholder is built row by row (a uuid's 16 bytes a row),
    /// one zeroed segment would do when an all-null chunk's size matters.
    private static Array placeholder(DecodeContext ctx, DType dtype, long n) {
        return switch (dtype) {
            case DType.Bool _, DType.Primitive _, DType.Utf8 _, DType.Binary _ -> arrayFromScalar(ctx, NO_VALUE, dtype, n);
            case DType.Decimal decimal -> new LazyConstantDecimalArray(dtype, n,
                    BigDecimal.ZERO.setScale(decimal.scale()), decimal.byteWidth());
            case DType.Extension ext when ext.storageDType() instanceof DType.Primitive ->
                    arrayFromScalar(ctx, NO_VALUE, dtype, n);
            // any other extension is its storage, as a constant one decodes (a uuid's fixed-size
            // list, a json's Utf8), rather than a NullArray no typed reader can take
            case DType.Extension ext -> placeholder(ctx, ext.storageDType().withNullable(false), n);
            case DType d when ScalarArrays.isNested(d) -> ScalarArrays.build(ctx.arena(), d, repeat(NO_VALUE, n));
            default -> null;
        };
    }

    private static ProtoScalarValue[] repeat(ProtoScalarValue scalar, long n) {
        ProtoScalarValue[] rows = new ProtoScalarValue[Math.toIntExact(n)];
        Arrays.fill(rows, scalar);
        return rows;
    }

    private static Array decodeDecimal(DType dtype, ProtoScalarValue scalar, long n) {
        byte[] elemBytes = scalar.bytes_value();
        if (elemBytes == null) {
            // A scalar whose oneof tag doesn't match the declared Decimal dtype (e.g. only
            // int64_value set) leaves bytes_value() null; without this guard the length read
            // below is a raw NullPointerException instead of a VortexException (ADR 0003).
            throw new VortexException(EncodingId.VORTEX_CONSTANT,
                    "constant decimal scalar missing bytes_value");
        }
        int elemLen = elemBytes.length;
        // Decode the single scalar value via LazyDecimalArray (reuses its LE byte-order logic),
        // then wrap in a constant array — O(1) allocation regardless of row count.
        var value = new LazyDecimalArray(dtype, 1, MemorySegment.ofArray(elemBytes), elemLen).getDecimal(0);
        return new LazyConstantDecimalArray(dtype, n, value, elemLen);
    }

    private static Array decodeBool(DType dtype, ProtoScalarValue scalar, long n) {
        boolean value = scalar.bool_value() != null && scalar.bool_value();
        return new LazyConstantBoolArray(dtype, n, value);
    }

    /// Builds a metadata-only constant Utf8/Binary array — [VarBinConstantArray] returns
    /// the same shared bytes for every row, so this stays O(1) regardless of `n` like every
    /// other constant type, instead of eagerly writing `n` copies into a real buffer.
    ///
    /// @param scalar the constant scalar value
    /// @param dtype  logical dtype (Utf8 or Binary)
    /// @param n      row count
    /// @return a lazy constant array of length `n`
    private static Array decodeString(ProtoScalarValue scalar, DType dtype, long n) {
        return new VarBinConstantArray(dtype, n, ScalarArrays.bytes(scalar));
    }

    /// Raw bits of a primitive scalar as a `long`: floats by their IEEE bit pattern, `0` when the
    /// scalar carries no primitive value. Shared with [SparseEncodingDecoder]'s fill value.
    ///
    /// @param scalar the scalar to read
    /// @return the value's raw bits
    static long scalarToRawBits(ProtoScalarValue scalar) {
        if (scalar.int64_value() != null) {
            return scalar.int64_value();
        }
        if (scalar.uint64_value() != null) {
            return scalar.uint64_value();
        }
        if (scalar.f16_value() != null) {
            // Rust writes an f16 as its 16 bits in a u64; the legacy uint64_value form is read above
            return scalar.f16_value();
        }
        if (scalar.f32_value() != null) {
            return Float.floatToRawIntBits(scalar.f32_value());
        }
        if (scalar.f64_value() != null) {
            return Double.doubleToRawLongBits(scalar.f64_value());
        }
        return 0L;
    }

}
