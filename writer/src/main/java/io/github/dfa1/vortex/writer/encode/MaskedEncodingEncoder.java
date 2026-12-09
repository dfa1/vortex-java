package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.proto.ProtoNullValue;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.error.VortexException;

import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/// Write-only encoder for `vortex.masked`. Wraps the payload encode in a values + validity
/// pair driven by a [NullableData] carrier.
///
/// When the context carries cascade depth (positive [EncodeContext#allowedCascading]) the inner
/// non-nullable values are compressed through the full [CascadingCompressor] built from the
/// registry, so nullable columns get the same Dict/FSST/ALP/bitpack selection as dense columns.
/// Without cascade depth the values fall back to a fixed first-match encoder: the canonical
/// encoding of a primitive, bool, string or binary, list, struct or decimal column.
public final class MaskedEncodingEncoder implements EncodingEncoder {

    private static final byte[] EMPTY_BYTES = new byte[0];

    // Bool and Struct were missing, so an uncompressed write of a nullable bool or struct column
    // failed with "no inner encoding" (a Parquet import of finepdfs and oasst1)
    private static final List<EncodingEncoder> INNER_FALLBACK = List.of(
            new PrimitiveEncodingEncoder(),
            new BoolEncodingEncoder(),
            new VarBinEncodingEncoder(),
            new FixedSizeListEncodingEncoder(),
            new ListEncodingEncoder(),
            new StructEncodingEncoder(),
            new DecimalEncodingEncoder());

    /// Creates the encoder.
    public MaskedEncodingEncoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_MASKED;
    }

    @Override
    public boolean accepts(DType dtype) {
        return false;
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        if (!(data instanceof NullableData(var values, var validity))) {
            throw new VortexException(EncodingId.VORTEX_MASKED,
                    "expected NullableData, got " + (data == null ? "null" : data.getClass().getName()));
        }
        if (isNullConstant(validity, ctx)) {
            return nullConstant();
        }
        DType nonNullable = dtype.withNullable(false);
        EncodeResult valuesResult = encodeValues(nonNullable, values, ctx);
        EncodeResult validityResult = encodeValidity(validity, ctx);

        int valuesBufCount = valuesResult.buffers().size();
        EncodeNode validityNode = EncodeNode.remapBufferIndices(validityResult.rootNode(), valuesBufCount);

        List<EncodedBuffer> buffers = new ArrayList<>(valuesBufCount + validityResult.buffers().size());
        buffers.addAll(valuesResult.encodedBuffers());
        buffers.addAll(validityResult.encodedBuffers());

        EncodeNode root = new EncodeNode(
                EncodingId.VORTEX_MASKED,
                null,
                new EncodeNode[]{valuesResult.rootNode(), validityNode},
                new int[0]);
        MinMax stats = maskedMinMaxStats(nonNullable, values, validity);
        ProtoScalarValue statsMin = stats == null ? null : stats.min();
        ProtoScalarValue statsMax = stats == null ? null : stats.max();
        EncodeResult masked = new EncodeResult(root, buffers, statsMin, statsMax);

        // Rust never wraps a dict-encoded nullable string column in a row mask: its dict builder
        // makes null one more (invalid) pool entry. Offer that shape too and keep the smaller.
        if (ctx.allowedCascading() > 0 && nonNullable instanceof DType.Utf8
                && !DictEncodingEncoder.dictExcluded(nonNullable, ctx.excluded())) {
            EncodeResult dict = DictEncodingEncoder.encodeNullableUtf8(dtype, values, validity, ctx);
            if (dict != null && totalBytes(dict) < totalBytes(masked)) {
                return new EncodeResult(dict.rootNode(), dict.encodedBuffers(), statsMin, statsMax);
            }
        }
        return masked;
    }

    /// Computes MIN/MAX over only the row-valid elements of `values`, never `valuesResult`'s own
    /// stats. A primitive `NullableData` values array is always dense (a `long[]`/`int[]`/... has
    /// no way to represent "no value"), so its invalid slots carry some placeholder — commonly `0`
    /// — supplied by the caller; blindly reusing whichever inner encoder's stats (e.g.
    /// [PrimitiveEncodingEncoder], [FrameOfReferenceEncodingEncoder], [DictEncodingEncoder]) ran over
    /// that dense array folds the placeholder into MIN/MAX as if it were real data. A `String[]`
    /// carries a real `null` at invalid positions (validity is redundant there, [#denseValues] only
    /// substitutes `""` in a separate copy fed to the cascade, never in `values` itself), so
    /// [VarBinEncodingEncoder#minMaxStats(String[])]'s existing null-skip is already correct and is
    /// reused as-is. Binary and nested (List/FixedSizeList) values have no zone-map min/max
    /// ([io.github.dfa1.vortex.writer.ZoneMapStatCodec#zoneMinMaxDtype]), so `null` there is a no-op.
    ///
    /// @param nonNullable the values' own dtype (validity stripped)
    /// @param values      the dense values array from the [NullableData] carrier
    /// @param validity    per-row validity, aligned with `values`
    /// @return the [MinMax] of encoded scalars, or `null` when no row is valid
    private static MinMax maskedMinMaxStats(DType nonNullable, Object values, boolean[] validity) {
        return ZoneMapStats.of(nonNullable, new NullableData(values, validity));
    }

    /// Encodes the non-null values of a masked column.
    ///
    /// With cascade depth available, runs the full [CascadingCompressor] over the registry's
    /// encoders so low-cardinality strings pick Dict, high-cardinality strings pick FSST, and
    /// numeric values pick ALP/FOR/bitpacking — the same selection dense columns receive. Without
    /// cascade depth, falls back to the fixed first-match encoder. Either way [MaskedEncodingEncoder]
    /// never selects itself: its [#accepts] returns `false`, so the compressor cannot recurse into it.
    private static EncodeResult encodeValues(DType nonNullable, Object values, EncodeContext ctx) {
        if (nonNullable instanceof DType.Bool) {
            // Rust's bool schemes match a non-null bool only: a nullable one stays vortex.bool
            return new BoolEncodingEncoder().encode(nonNullable, values, ctx);
        }
        if (ctx.allowedCascading() > 0) {
            // The NullableData Utf8/Binary carrier keeps null elements at null positions in the
            // String[]/byte[][] (validity masks them). Dict/FSST/Zstd call getBytes()/read the row
            // bytes of every element, so substitute an empty placeholder for nulls first —
            // matching VarBinEncodingEncoder, which encodes a null as a zero-length slot. Those
            // slots are never read: the enclosing vortex.masked validity bitmap marks the rows null.
            Object dense = denseValues(values);
            List<EncodingEncoder> candidates =
                    List.copyOf(ctx.registry().encoderMap().values());
            return new CascadingCompressor(candidates).encode(nonNullable, dense, ctx);
        }
        return pickInner(nonNullable).encode(nonNullable, values, ctx);
    }

    /// Encodes a masked column's validity bitmap.
    ///
    /// The validity child of a masked array, a nullable struct or a nullable list. The writer drops
    /// a batch's validity without a null where it enters, so an all-valid one here is Rust's bitmap,
    /// cut from a batch with nulls elsewhere: a `vortex.constant` only when that is smaller, as
    /// Rust's `compress_as_constant` keeps it, from 17 rows on (#856). An all-null one is Rust's
    /// `Validity::AllInvalid`, a constant at any length. Neither is a constant with
    /// `vortex.constant` excluded, where Rust writes the bitmap. Otherwise the bitmap is compressed
    /// as Rust compresses it ([BitmapCompressor]: run-end or sparse by Rust's estimates, kept only
    /// when smaller than the bitmap, #828), or left a plain `vortex.bool` when the write does not
    /// compress.
    ///
    /// ponytail: an all-null bitmap of 16 rows or fewer cut from a batch with valid rows elsewhere
    /// is a constant here, where Rust keeps the bitmap; telling it from an all-null batch needs the
    /// batch's validity kind carried through the repartition.
    ///
    /// @param validity per-row validity bitmap
    /// @param ctx      the encode context
    /// @return the encoded validity child
    static EncodeResult encodeValidity(boolean[] validity, EncodeContext ctx) {
        boolean constantPays = (validity.length + 7) / 8 > CascadingCompressor.CONSTANT_BOOL_BYTES
                || validity.length > 0 && !validity[0];
        if (constantPays && !ctx.excluded().contains(EncodingId.VORTEX_CONSTANT)
                && SimdOperationsSupport.preferred().allEqual(validity)) {
            return new ConstantEncodingEncoder().encode(DTypes.BOOL, validity, ctx);
        }
        if (ctx.allowedCascading() <= 0) {
            return new BoolEncodingEncoder().encode(DTypes.BOOL, validity, ctx);
        }
        return BitmapCompressor.compress(validity, ctx);
    }

    /// Whether a chunk with `validity` is written as [#nullConstant()]: Rust's compressor turns
    /// an all-invalid array into one null-scalar constant before trying any scheme
    /// (`compressor/cascade.rs`), where masking a values child would store nothing useful.
    ///
    /// @param validity per-row validity
    /// @param ctx      the encode context; an uncompressed write (no cascade depth) keeps the mask
    /// @return `true` when every row is null and the write compresses
    static boolean isNullConstant(boolean[] validity, EncodeContext ctx) {
        return ctx.allowedCascading() > 0 && validity.length > 0 && !validity[0]
                && SimdOperationsSupport.preferred().allEqual(validity);
    }

    /// Rust's `compress_constant` for a nullable primitive whose valid rows all hold one value: a
    /// `vortex.constant` of that value masked by the validity, stored as a plain `vortex.bool`, or
    /// the bare constant when every row is valid (a short all-valid bitmap, #856). As
    /// `compress_as_constant`, the canonical array, its bitmap counted, is kept when the constant
    /// is not smaller.
    ///
    /// @param dtype the column's nullable primitive dtype
    /// @param data  the column
    /// @param valid the valid rows' values, all equal and at least one
    /// @param ctx   the encode context
    /// @return the masked constant, or the canonical primitive with its validity
    static EncodeResult maskedConstant(DType dtype, NullableData data, Object valid, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        boolean[] validity = data.validity();
        EncodeResult constant = new ConstantEncodingEncoder().encode(dtype, valid, ctx);
        long canonical = (long) validity.length * ptype.byteSize() + (validity.length + 7) / 8;
        if (constant.buffers().getFirst().byteSize() >= canonical) {
            return new PrimitiveEncodingEncoder().encode(dtype, data, ctx);
        }
        if (data.nullCount() == 0) {
            return constant;
        }
        return masked(constant, validity, ctx);
    }

    /// `constant` masked by `validity`, stored as a plain `vortex.bool`: Rust's `compress_constant`
    /// for an array with some nulls.
    ///
    /// @param constant the encoded constant of the valid rows' value
    /// @param validity per-row validity
    /// @param ctx      the encode context
    /// @return the masked constant, with the constant's bounds
    static EncodeResult masked(EncodeResult constant, boolean[] validity, EncodeContext ctx) {
        EncodeResult bool = new BoolEncodingEncoder().encode(DTypes.BOOL, validity, ctx);
        EncodeNode validityNode = EncodeNode.remapBufferIndices(bool.rootNode(), constant.buffers().size());
        List<EncodedBuffer> buffers = new ArrayList<>(constant.encodedBuffers());
        buffers.addAll(bool.encodedBuffers());
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_MASKED, null,
                new EncodeNode[]{constant.rootNode(), validityNode}, new int[0]);
        return new EncodeResult(root, buffers, constant.statsMin(), constant.statsMax());
    }

    /// A `vortex.constant` whose scalar is null: every row null, and no min/max.
    ///
    /// @return the encoded constant
    static EncodeResult nullConstant() {
        byte[] scalar = ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE).encode();
        return EncodeResult.simple(EncodingId.VORTEX_CONSTANT, EncodedBuffer.bytes(MemorySegment.ofArray(scalar)));
    }

    private static long totalBytes(EncodeResult result) {
        long total = 0;
        for (MemorySegment buf : result.buffers()) {
            total += buf.byteSize();
        }
        return total;
    }

    /// Returns `values` unchanged, except a `String[]`/`byte[][]` with null elements is copied
    /// with each null replaced by an empty placeholder so cascade encoders (Dict, FSST, Zstd,
    /// VarBinView) can read every element's bytes safely.
    ///
    /// @param values the non-nullable values carrier extracted from the [NullableData]
    /// @return the same array, or a null-free copy when it is a `String[]`/`byte[][]` containing nulls
    private static Object denseValues(Object values) {
        if (values instanceof String[] strings) {
            return densifyStrings(strings);
        }
        if (values instanceof byte[][] raw) {
            return densifyBytes(raw);
        }
        return values;
    }

    private static String[] densifyStrings(String[] strings) {
        String[] out = null;
        for (int i = 0; i < strings.length; i++) {
            if (strings[i] == null) {
                if (out == null) {
                    out = strings.clone();
                }
                out[i] = "";
            }
        }
        return out != null ? out : strings;
    }

    private static byte[][] densifyBytes(byte[][] raw) {
        byte[][] out = null;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == null) {
                if (out == null) {
                    out = raw.clone();
                }
                out[i] = EMPTY_BYTES;
            }
        }
        return out != null ? out : raw;
    }

    private static EncodingEncoder pickInner(DType nonNullable) {
        return FallbackEncodings.find(INNER_FALLBACK, nonNullable)
                .orElseThrow(() -> new VortexException(EncodingId.VORTEX_MASKED, "no inner encoding for " + nonNullable));
    }
}
