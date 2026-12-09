package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoListValue;
import io.github.dfa1.vortex.core.proto.ProtoNullValue;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/// Write-only encoder for `vortex.constant`.
public final class ConstantEncodingEncoder implements EncodingEncoder {

    /// Creates the encoder.
    public ConstantEncodingEncoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_CONSTANT;
    }

    @Override
    public boolean accepts(DType dtype) {
        return dtype instanceof DType.Primitive || dtype instanceof DType.Bool || dtype instanceof DType.Utf8
                || dtype instanceof DType.Binary;
    }

    @Override
    public StatsOptions statsOptions() {
        return StatsOptions.defaults().withCountDistinct(true);
    }

    @Override
    public Estimate expectedRatio(DType dtype, ArrayAndStats data, EncodeContext ctx) {
        // Rust detects constants in the compressor itself, never on a sample: a constant sample
        // does not imply a constant array (`compressor/cascade.rs`).
        if (ctx.sample()) {
            return Estimate.SKIP;
        }
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            // Text carries no stats; Rust's constant check is one pass over the array
            return isConstantText(data.data()) ? Estimate.ALWAYS_USE : Estimate.SKIP;
        }
        ArrayStats stats = data.stats();
        if (stats.valueCount() == 0) {
            return Estimate.ALWAYS_USE;
        }
        if (!stats.hasDistinctCount()) {
            return Estimate.COMPLETE;
        }
        if (stats.distinctCount() == 1) {
            return Estimate.ALWAYS_USE;
        }
        return Estimate.SKIP;
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        if (dtype instanceof DType.Bool) {
            return encodeBool((boolean[]) data);
        }
        if (dtype instanceof DType.Utf8) {
            return encodeUtf8(data);
        }
        if (dtype instanceof DType.Binary) {
            return encodeBinary(data);
        }
        if (!(dtype instanceof DType.Primitive p)) {
            throw new VortexException(EncodingId.VORTEX_CONSTANT, "encode only supports Primitive, Bool, Utf8 or Binary dtype, got " + dtype);
        }
        return encodeIfConstant(p.ptype(), data)
                .orElseThrow(() -> new VortexException(EncodingId.VORTEX_CONSTANT, "not a constant array"));
    }

    /// Encodes a decimal column as a `vortex.constant` when every value is equal. The scalar is the
    /// unscaled value little-endian at the column's storage width, as Rust encodes a decimal scalar.
    ///
    /// @param dtype  the decimal dtype
    /// @param values the decimals, none `null`
    /// @return the constant array, or empty when `values` is empty or the values differ
    static Optional<EncodeResult> encodeDecimalIfConstant(DType.Decimal dtype, BigDecimal[] values) {
        if (!isConstantDecimal(values)) {
            return Optional.empty();
        }
        ProtoScalarValue scalar = decimalScalar(dtype, values[0]);
        return Optional.of(EncodeResult.simple(EncodingId.VORTEX_CONSTANT,
                EncodedBuffer.bytes(MemorySegment.ofArray(scalar.encode())), scalar, scalar));
    }

    /// The value every row of a column batch holds, as Rust's `ConstantStrategy` asks of each chunk
    /// (`is_constant`): a null scalar when every row is null, else the value when every row is valid
    /// and equal (floats by raw bits), and a null scalar for any rows of a null column. Empty when
    /// the rows differ, the batch is empty, or the dtype has no scalar this writer builds: union
    /// and variant columns, and nested ones other than a fixed-size list of primitives (or an
    /// all-null fixed-size list).
    ///
    /// @param dtype the column's dtype
    /// @param data  one batch of the column, in a carrier the writer accepts for `dtype`
    /// @return the one value of the batch, or empty
    public static Optional<ProtoScalarValue> runScalar(DType dtype, Object data) {
        // ponytail: flat dtypes and fixed-size lists of non-null primitives (uuid, #862) only; Rust
        // also detects nested (List, Map, Struct) constants and fixed-size lists of any supported
        // or nullable elements, which needs a nested-scalar builder here and nested carriers in the
        // replay (#723)
        DType storage = dtype instanceof DType.Extension ext ? ext.storageDType() : dtype;
        if (storage instanceof DType.Null) {
            // every row of a null column is null: Rust's ConstantStrategy writes it as one null
            // constant (#852)
            if (RowCount.of(data) == 0) {
                return Optional.empty();
            }
            return Optional.of(ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE));
        }
        if (!(storage instanceof DType.Primitive || storage instanceof DType.Bool || storage instanceof DType.Utf8
                || storage instanceof DType.Binary || storage instanceof DType.Decimal
                || storage instanceof DType.FixedSizeList) || !supportsConstantDetection(storage)) {
            return Optional.empty();
        }
        if (data instanceof NullableData nd) {
            boolean[] validity = nd.validity();
            if (validity.length == 0 || !SimdOperationsSupport.preferred().allEqual(validity)) {
                return Optional.empty();
            }
            if (!validity[0]) {
                return Optional.of(ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE));
            }
            return runScalar(dtype, nd.values());
        }
        Object values = data instanceof ComparableValues cv ? cv.values() : data;
        if (dtype instanceof DType.Extension ext) {
            return runScalar(ext.storageDType(), values);
        }
        if (RowCount.of(values) == 0) {
            return Optional.empty();
        }
        return Optional.ofNullable(switch (dtype) {
            case DType.Primitive p -> primitiveRunScalar(p.ptype(), values);
            case DType.Bool _ -> boolRunScalar((boolean[]) values);
            case DType.Utf8 _ -> textRunScalar(values);
            case DType.Binary _ -> binaryRunScalar((byte[][]) values);
            case DType.Decimal d -> decimalRunScalar(d, (BigDecimal[]) values);
            case DType.FixedSizeList l -> fixedSizeListRunScalar(l, (FixedSizeListData) values);
            default -> null;
        });
    }

    /// Rust's list scalar of a fixed-size list whose lists are all equal (elements by raw bits),
    /// one element scalar per slot: a constant uuid is a `FixedSizeList(U8, 16)` of `u8`s. Lists of
    /// size 0 are all equal, as Rust's `check_fixed_size_list_constant` has it. Only lists of
    /// non-null primitives; any other element carrier, or elements that are not exactly
    /// `outerLen * fixedSize` long, build no scalar and take the normal pipeline.
    private static ProtoScalarValue fixedSizeListRunScalar(DType.FixedSizeList dtype, FixedSizeListData data) {
        if (!(dtype.elementType() instanceof DType.Primitive(PType ptype, boolean _))) {
            return null;
        }
        MemorySegment elements = switch (data.elements()) {
            case byte[] a -> MemorySegment.ofArray(a);
            case short[] a -> MemorySegment.ofArray(a);
            case int[] a -> MemorySegment.ofArray(a);
            case long[] a -> MemorySegment.ofArray(a);
            case float[] a -> MemorySegment.ofArray(a);
            case double[] a -> MemorySegment.ofArray(a);
            default -> null;
        };
        long width = (long) dtype.fixedSize() * ptype.byteSize();
        long total = data.outerLen() * width;
        if (elements == null || elements.byteSize() != total) {
            return null;
        }
        // Rust's shifted comparison: every list equals the one before it
        if (total > width && MemorySegment.mismatch(elements, 0, total - width, elements, width, total) != -1) {
            return null;
        }
        List<ProtoScalarValue> values = new ArrayList<>(dtype.fixedSize());
        for (long offset = 0; offset < width; offset += ptype.byteSize()) {
            values.add(buildScalar(ptype, rawBits(elements, ptype, offset)));
        }
        return ProtoScalarValue.ofListValue(new ProtoListValue(values));
    }

    /// One element of a heap array segment as [#constantBits] widens it: unsigned types unsigned,
    /// floats as their raw bits.
    private static long rawBits(MemorySegment elements, PType ptype, long offset) {
        return switch (ptype) {
            case I8 -> elements.get(ValueLayout.JAVA_BYTE, offset);
            case U8 -> Byte.toUnsignedLong(elements.get(ValueLayout.JAVA_BYTE, offset));
            case I16, F16 -> elements.get(ValueLayout.JAVA_SHORT_UNALIGNED, offset);
            case U16 -> Short.toUnsignedLong(elements.get(ValueLayout.JAVA_SHORT_UNALIGNED, offset));
            case I32, F32 -> elements.get(ValueLayout.JAVA_INT_UNALIGNED, offset);
            case U32 -> Integer.toUnsignedLong(elements.get(ValueLayout.JAVA_INT_UNALIGNED, offset));
            case I64, U64, F64 -> elements.get(ValueLayout.JAVA_LONG_UNALIGNED, offset);
        };
    }

    /// Rust's `supports_constant_detection`: a union or variant, also as a fixed-size list's
    /// elements, is never a constant, not even an all-null one.
    private static boolean supportsConstantDetection(DType dtype) {
        return switch (dtype) {
            case DType.FixedSizeList l -> supportsConstantDetection(l.elementType());
            case DType.Union _, DType.Variant _ -> false;
            default -> true;
        };
    }

    private static ProtoScalarValue primitiveRunScalar(PType ptype, Object values) {
        OptionalLong bits = constantBits(values, ptype);
        if (bits.isEmpty()) {
            return null;
        }
        return buildScalar(ptype, bits.getAsLong());
    }

    @SuppressWarnings("javabugs:S6466") // runScalar returns before this on zero rows, so values[0] exists.
    private static ProtoScalarValue boolRunScalar(boolean[] values) {
        if (!SimdOperationsSupport.preferred().allEqual(values)) {
            return null;
        }
        return ProtoScalarValue.ofBoolValue(values[0]);
    }

    private static ProtoScalarValue textRunScalar(Object values) {
        if (!isConstantText(values)) {
            return null;
        }
        return ProtoScalarValue.ofStringValue(firstText(values));
    }

    private static ProtoScalarValue binaryRunScalar(byte[][] values) {
        for (byte[] value : values) {
            if (!Arrays.equals(value, values[0])) {
                return null;
            }
        }
        return ProtoScalarValue.ofBytesValue(values[0]);
    }

    private static ProtoScalarValue decimalRunScalar(DType.Decimal dtype, BigDecimal[] values) {
        if (!isConstantDecimal(values)) {
            return null;
        }
        return decimalScalar(dtype, values[0]);
    }

    private static boolean isConstantDecimal(BigDecimal[] values) {
        if (values.length == 0) {
            return false;
        }
        for (BigDecimal value : values) {
            if (value == null || value.compareTo(values[0]) != 0) {
                return false;
            }
        }
        return true;
    }

    /// Rust's decimal scalar: the unscaled value little-endian at the column's storage width.
    private static ProtoScalarValue decimalScalar(DType.Decimal dtype, BigDecimal value) {
        byte[] le = DecimalEncodingEncoder.pack(new BigDecimal[]{value}, dtype.byteWidth(), Arena.ofAuto())
                .toArray(ValueLayout.JAVA_BYTE);
        return ProtoScalarValue.ofBytesValue(le);
    }

    /// Encodes `data` as a `vortex.constant` when every value is equal (floats by raw bits), in
    /// one scan: checking first and then encoding would scan it twice.
    ///
    /// @param ptype the values' type
    /// @param data  a primitive array of `ptype`
    /// @return the constant array, or empty when the values differ
    static Optional<EncodeResult> encodeIfConstant(PType ptype, Object data) {
        OptionalLong bits = constantBits(data, ptype);
        if (bits.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(constant(ptype, bits.getAsLong(), Array.getLength(data) > 0));
    }

    /// The [#encodeIfConstant(PType, Object)] of integers already widened to `long`, as
    /// `PrimitiveArrays.toLongs` widens them: zero-extended when unsigned, sign-extended when signed.
    ///
    /// @param ptype   the integer type the values were widened from
    /// @param widened the widened values
    /// @return the constant array, or empty when the values differ
    static Optional<EncodeResult> encodeIfConstantWidened(PType ptype, long[] widened) {
        if (widened.length > 0 && !SimdOperationsSupport.preferred().allEqual(widened, PType.I64)) {
            return Optional.empty();
        }
        long bits = widened.length > 0 ? widened[0] : 0L;
        return Optional.of(constant(ptype, bits, widened.length > 0));
    }

    // A constant array's min and max are both the one repeated value, by construction -- no
    // scan needed. Empty arrays report no stats, matching every other encoder's convention.
    private static EncodeResult constant(PType ptype, long rawBits, boolean hasStats) {
        ProtoScalarValue scalar = buildScalar(ptype, rawBits);
        ProtoScalarValue stats = hasStats ? scalar : null;
        return EncodeResult.simple(EncodingId.VORTEX_CONSTANT, EncodedBuffer.bytes(MemorySegment.ofArray(scalar.encode())),
                stats, stats);
    }

    @Override
    public CascadeStep encodeCascade(DType dtype, Object data, EncodeContext encodeCtx) {
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            if (!isConstantText(data)) {
                return CascadeStep.notApplicable();
            }
            return CascadeStep.terminal(encode(dtype, data, encodeCtx));
        }
        if (dtype instanceof DType.Bool bool) {
            if (!SimdOperationsSupport.preferred().allEqual((boolean[]) data)) {
                return CascadeStep.notApplicable();
            }
            return CascadeStep.terminal(encode(bool, data, encodeCtx));
        }
        if (constantBits(data, ((DType.Primitive) dtype).ptype()).isEmpty()) {
            return CascadeStep.notApplicable();
        }
        return CascadeStep.terminal(encode(dtype, data, encodeCtx));
    }

    /// @param data a `String[]` or the column's UTF-8 `byte[][]`
    private static EncodeResult encodeUtf8(Object data) {
        if (!isConstantText(data)) {
            throw new VortexException(EncodingId.VORTEX_CONSTANT, "not a constant array");
        }
        ProtoScalarValue scalar = ProtoScalarValue.ofStringValue(firstText(data));
        byte[] scalarBytes = scalar.encode();
        // Both extremes are the one repeated value, by construction
        return EncodeResult.simple(EncodingId.VORTEX_CONSTANT, EncodedBuffer.bytes(MemorySegment.ofArray(scalarBytes)),
                scalar, scalar);
    }

    /// A binary constant, as Rust's binary scalar: the value's bytes (#850: a zone table's one-row
    /// min of a binary column).
    private static EncodeResult encodeBinary(Object data) {
        if (!isConstantText(data)) {
            throw new VortexException(EncodingId.VORTEX_CONSTANT, "not a constant array");
        }
        ProtoScalarValue scalar = ProtoScalarValue.ofBytesValue(VarBinBytes.toRawByteArrays(data)[0]);
        return EncodeResult.simple(EncodingId.VORTEX_CONSTANT, EncodedBuffer.bytes(MemorySegment.ofArray(scalar.encode())),
                scalar, scalar);
    }

    private static String firstText(Object data) {
        if (data instanceof byte[][] utf8) {
            return new String(utf8[0], StandardCharsets.UTF_8);
        }
        return ((String[]) data)[0];
    }

    /// Whether a non-empty `String[]` or UTF-8 `byte[][]` repeats one value.
    static boolean isConstantText(Object data) {
        if (data instanceof byte[][] utf8) {
            for (int i = 1; i < utf8.length; i++) {
                if (!Arrays.equals(utf8[i], utf8[0])) {
                    return false;
                }
            }
            return utf8.length > 0;
        }
        String[] strings = (String[]) data;
        for (int i = 1; i < strings.length; i++) {
            if (!strings[i].equals(strings[0])) {
                return false;
            }
        }
        return strings.length > 0;
    }

    private static EncodeResult encodeBool(boolean[] data) {
        if (!SimdOperationsSupport.preferred().allEqual(data)) {
            throw new VortexException(EncodingId.VORTEX_CONSTANT, "not a constant array");
        }
        boolean value = data.length == 0 || data[0];
        ProtoScalarValue scalar = ProtoScalarValue.ofBoolValue(value);
        return EncodeResult.simple(EncodingId.VORTEX_CONSTANT, EncodedBuffer.bytes(MemorySegment.ofArray(scalar.encode())));
    }

    // The raw bits of the one repeated value, or empty if the array is not constant. An empty array
    // is constant (bits 0), as `expectedRatio` already treats valueCount 0. Floats compare raw bits,
    // so distinct NaN payloads or -0.0 vs 0.0 are not constant.
    private static OptionalLong constantBits(Object data, PType ptype) {
        if (Array.getLength(data) == 0) {
            return OptionalLong.of(0L);
        }
        if (!SimdOperationsSupport.preferred().allEqual(data, ptype)) {
            return OptionalLong.empty();
        }
        // No default: every PType is handled, so a new one fails to compile here instead of at write
        // time. Unsigned values widen unsigned: a sign-extended u8 230 became the u64 scalar
        // 2^64 - 26, which Rust refuses to read ("out of range for dtype u8").
        return OptionalLong.of(switch (ptype) {
            case I8 -> ((byte[]) data)[0];
            case U8 -> Byte.toUnsignedLong(((byte[]) data)[0]);
            case I16, F16 -> ((short[]) data)[0];
            case U16 -> Short.toUnsignedLong(((short[]) data)[0]);
            case I32 -> ((int[]) data)[0];
            case U32 -> Integer.toUnsignedLong(((int[]) data)[0]);
            case I64, U64 -> ((long[]) data)[0];
            case F32 -> Float.floatToRawIntBits(((float[]) data)[0]);
            case F64 -> Double.doubleToRawLongBits(((double[]) data)[0]);
        });
    }

    private static ProtoScalarValue buildScalar(PType ptype, long rawBits) {
        return switch (ptype) {
            case U8, U16, U32, U64 -> ProtoScalarValue.ofUint64Value(rawBits);
            case I8, I16, I32, I64 -> ProtoScalarValue.ofInt64Value(rawBits);
            case F16 -> ProtoScalarValue.ofF16Value(Short.toUnsignedLong((short) rawBits));
            case F32 -> ProtoScalarValue.ofF32Value(Float.intBitsToFloat((int) rawBits));
            case F64 -> ProtoScalarValue.ofF64Value(Double.longBitsToDouble(rawBits));
        };
    }
}
