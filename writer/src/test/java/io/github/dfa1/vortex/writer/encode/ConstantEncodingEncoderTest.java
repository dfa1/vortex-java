package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.proto.ProtoListValue;
import io.github.dfa1.vortex.core.proto.ProtoNullValue;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.Float16Array;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LazyConstantBoolArray;
import io.github.dfa1.vortex.reader.array.LazyConstantFloat16Array;
import io.github.dfa1.vortex.reader.array.LazyConstantIntArray;
import io.github.dfa1.vortex.reader.array.LazyConstantLongArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.decode.DecodeContext;

import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.decode.TestRegistry;
import io.github.dfa1.vortex.reader.decode.ConstantEncodingDecoder;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Property: encode then decode is lossless for constant (all-equal) arrays.
/// Property: decode emits a metadata-only `LazyConstantXxxArray` — no buffer at any rowCount.
class ConstantEncodingEncoderTest {

    private static final ConstantEncodingEncoder ENCODER = new ConstantEncodingEncoder();
    private static final ConstantEncodingDecoder DECODER = new ConstantEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(DECODER);

    @Test
    void encode_utf8_roundTripsThroughTheDecoder() {
        // Given: the scalar is a string, as Rust writes it for a constant utf8 leaf
        String[] data = new String[1_000];
        java.util.Arrays.fill(data, "ADAUSDT");

        // When
        EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, REGISTRY);
        Array result = DECODER.decode(ctx);

        // Then: one 9-byte buffer (tag, length, 7 characters), whatever the row count
        assertThat(encoded.encodedBuffers()).singleElement().extracting(b -> b.data().byteSize()).isEqualTo(9L);
        assertThat(result.length()).isEqualTo(1_000L);
    }

    @Test
    void encode_utf8_rejectsStringsThatDiffer() {
        // Given
        String[] data = {"a", "b"};

        EncodeContext ctx = EncodeTestHelper.testCtx();

        // When / Then
        assertThatThrownBy(() -> ENCODER.encode(DTypes.UTF8, data, ctx))
                .isInstanceOf(VortexException.class);
    }

    @Nested
    class Decode {

        @Test
        void decode_largeRowCount_emitsMetadataOnlyArray() {
            // Given — 10M rows would allocate 80 MB if the decoder materializes every element;
            // the correct impl emits a metadata-only LazyConstantLongArray with no buffer at all.
            long rowCount = 10_000_000L;

            // When
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I64, new long[]{42L}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.I64, REGISTRY);
            Array result = DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result)
                    .as("constant encoding must produce a metadata-only LazyConstantLongArray")
                    .isInstanceOf(LazyConstantLongArray.class);
            assertThat(((LazyConstantLongArray) result).value()).isEqualTo(42L);
        }
    }

    @Nested
    class Encode {

        static Stream<Arguments> i32ConstantArrays() {
            return Stream.of(
                    Arguments.of((Object) new int[]{0}),
                    Arguments.of((Object) new int[]{42, 42, 42}),
                    Arguments.of((Object) new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE}),
                    Arguments.of((Object) new int[]{Integer.MAX_VALUE, Integer.MAX_VALUE}),
                    Arguments.of((Object) new int[]{-1, -1, -1, -1, -1})
            );
        }

        static Stream<Arguments> i64ConstantArrays() {
            return Stream.of(
                    Arguments.of((Object) new long[]{0L}),
                    Arguments.of((Object) new long[]{100L, 100L, 100L}),
                    Arguments.of((Object) new long[]{Long.MIN_VALUE, Long.MIN_VALUE}),
                    Arguments.of((Object) new long[]{Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE})
            );
        }

        @ParameterizedTest
        @MethodSource("i32ConstantArrays")
        void encodeDecode_i32_isLossless(int[] data) {
            // Given / When
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I32, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, data.length, DTypes.I32, REGISTRY);
            Array result = DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(data.length);
            assertThat(result).isInstanceOf(LazyConstantIntArray.class);
            assertThat(((LazyConstantIntArray) result).value()).isEqualTo(data[0]);
        }

        @ParameterizedTest
        @MethodSource("i64ConstantArrays")
        void encodeDecode_i64_isLossless(long[] data) {
            // Given / When
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I64, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, data.length, DTypes.I64, REGISTRY);
            Array result = DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(data.length);
            assertThat(result).isInstanceOf(LazyConstantLongArray.class);
            assertThat(((LazyConstantLongArray) result).value()).isEqualTo(data[0]);
        }

        @ParameterizedTest
        @ValueSource(shorts = {0x3E00, (short) 0x8000, 0x7C01, 0x0001, (short) 0xFFFF})
        void encodeDecode_f16_keepsTheRawBits(short bits) {
            // Given — 1.5, -0.0, a NaN payload, the smallest subnormal and the top NaN: every one
            // must come back bit for bit, so the value is compared as raw bits, not as a number
            short[] data = {bits, bits, bits};

            // When
            EncodeResult resultEncoded = ENCODER.encode(DTypes.F16, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, data.length, DTypes.F16, REGISTRY);
            Array result = DECODER.decode(ctx);

            // Then
            assertThat(result).isInstanceOf(LazyConstantFloat16Array.class);
            assertThat(((LazyConstantFloat16Array) result).bits()).isEqualTo(bits);
            // Float.compare, not isEqualTo(float): the NaN cases are never == themselves
            assertThat(Float.compare(((Float16Array) result).getFloat(2), Float.float16ToFloat(bits))).isZero();
        }

        @Test
        void encode_f16_writesRustsF16ScalarField() throws java.io.IOException {
            // Given — Rust reads an F16 constant from the f16_value field (the half bits as a u64)
            short[] data = {Float.floatToFloat16(1.5f), Float.floatToFloat16(1.5f)};

            // When
            EncodeResult result = ENCODER.encode(DTypes.F16, data, EncodeTestHelper.testCtx());

            // Then
            MemorySegment seg = result.encodedBuffers().getFirst().data();
            ProtoScalarValue scalar = ProtoScalarValue.decode(seg, 0, seg.byteSize());
            assertThat(scalar.f16_value()).isEqualTo(0x3E00L);
        }

        @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
        @org.junit.jupiter.params.provider.MethodSource("io.github.dfa1.vortex.writer.encode.ConstantEncodingEncoderTest#highUnsignedConstants")
        void encode_unsignedAboveSignedRange_writesZeroExtendedScalar(PType ptype, Object data, long expected)
                throws java.io.IOException {
            // Given — a constant past the signed range of its width: it was sign-extended, so a u8 230
            // became the u64 scalar 2^64 - 26, which vortex-jni refuses ("out of range for dtype u8";
            // found by the differential fuzz target)

            // When
            EncodeResult result = ENCODER.encode(new DType.Primitive(ptype, false), data, EncodeTestHelper.testCtx());

            // Then
            MemorySegment seg = result.encodedBuffers().getFirst().data();
            ProtoScalarValue scalar = ProtoScalarValue.decode(seg, 0, seg.byteSize());
            assertThat(scalar.uint64_value()).isEqualTo(expected);
        }

        @Test
        void decode_f16_acceptsTheLegacyUint64Scalar() {
            // Given — older Rust writers stored an f16 as uint64_value (its bits)
            EncodeResult encoded = ENCODER.encode(DTypes.F16, new short[]{0}, EncodeTestHelper.testCtx());
            byte[] legacy = ProtoScalarValue.ofUint64Value(0x3E00L).encode();
            EncodeResult swapped = EncodeResult.simple(EncodingId.VORTEX_CONSTANT,
                    EncodedBuffer.bytes(MemorySegment.ofArray(legacy)), null, null);

            // When
            Array result = DECODER.decode(DecodeTestHelper.toDecodeContext(swapped, 4, DTypes.F16, REGISTRY));

            // Then
            assertThat(((Float16Array) result).getFloat(3)).isEqualTo(1.5f);
            assertThat(encoded).isNotNull();
        }

        @Test
        void encodeCascade_f16WithNegativeZeroAndZero_notApplicable() {
            // Given — +0.0 and -0.0 compare equal as numbers but not as bits; a constant would
            // make every row the first one's sign
            short[] data = {0, (short) 0x8000};

            // When
            CascadeStep step = ENCODER.encodeCascade(DTypes.F16, data, EncodeTestHelper.testCtx());

            // Then
            assertThat(step.applicable()).isFalse();
        }
    }

    /// ConstantEncoding stores 1 element in the buffer but reports length=N.
    /// Primitive Array accessors must broadcast that single element across every
    /// logical index, not OOB.
    @Nested
    class Broadcast {

        @ParameterizedTest
        @ValueSource(longs = {1, 2, 10, 1_000, 131_072, 1_000_000L})
        void i64_getLong_returnsConstantAtEveryIndex(long rowCount) {
            // Given
            long constant = 0xDEADBEEFCAFEBABEL;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I64, new long[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.I64, REGISTRY);

            // When
            LongArray result = (LongArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result.getLong(0)).isEqualTo(constant);
            assertThat(result.getLong(rowCount - 1)).isEqualTo(constant);
            if (rowCount >= 3) {
                assertThat(result.getLong(rowCount / 2)).isEqualTo(constant);
            }
        }

        @Test
        void i64_fold_broadcastsAcrossAllRows() {
            // Given
            long rowCount = 1_000_000L;
            long constant = 7L;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I64, new long[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.I64, REGISTRY);

            // When
            LongArray result = (LongArray) DECODER.decode(ctx);
            long sum = result.fold(0L, Long::sum);

            // Then
            assertThat(sum).isEqualTo(rowCount * constant);
        }

        @Test
        void i32_getInt_broadcastsAcrossEveryIndex() {
            // Given
            long rowCount = 10_000L;
            int constant = -123_456;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I32, new int[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.I32, REGISTRY);

            // When
            IntArray result = (IntArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result.getInt(0)).isEqualTo(constant);
            assertThat(result.getInt(rowCount - 1)).isEqualTo(constant);
            assertThat(result.fold(0, Integer::sum)).isEqualTo((int) (rowCount * constant));
        }

        @Test
        void f64_getDouble_broadcastsAcrossEveryIndex() {
            // Given
            long rowCount = 10_000L;
            double constant = 3.141592653589793;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.F64, new double[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.F64, REGISTRY);

            // When
            DoubleArray result = (DoubleArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result.getDouble(0)).isEqualTo(constant);
            assertThat(result.getDouble(rowCount - 1)).isEqualTo(constant);
            assertThat(result.fold(0.0, Double::sum))
                    .isCloseTo(rowCount * constant, org.assertj.core.data.Offset.offset(1e-6));
        }

        @Test
        void f32_getFloat_broadcastsAcrossEveryIndex() {
            // Given
            long rowCount = 10_000L;
            float constant = 2.71828f;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.F32, new float[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.F32, REGISTRY);

            // When
            FloatArray result = (FloatArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result.getFloat(0)).isEqualTo(constant);
            assertThat(result.getFloat(rowCount - 1)).isEqualTo(constant);
        }

        @Test
        void i16_getShort_broadcastsAcrossEveryIndex() {
            // Given
            long rowCount = 10_000L;
            short constant = (short) -12345;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I16, new short[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.I16, REGISTRY);

            // When
            ShortArray result = (ShortArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result.getShort(0)).isEqualTo(constant);
            assertThat(result.getShort(rowCount - 1)).isEqualTo(constant);
        }

        @Test
        void i8_getByte_broadcastsAcrossEveryIndex() {
            // Given
            long rowCount = 10_000L;
            byte constant = (byte) -42;
            EncodeResult resultEncoded = ENCODER.encode(DTypes.I8, new byte[]{constant}, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, rowCount, DTypes.I8, REGISTRY);

            // When
            ByteArray result = (ByteArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(result.getByte(0)).isEqualTo(constant);
            assertThat(result.getByte(rowCount - 1)).isEqualTo(constant);
        }
    }

    @Nested
    class Bool {

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void encodeDecode_isLossless(boolean value) {
            // Given / When
            boolean[] data = {value, value, value};
            EncodeResult resultEncoded = ENCODER.encode(DTypes.BOOL, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(resultEncoded, data.length, DTypes.BOOL, REGISTRY);
            Array result = DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(data.length);
            assertThat(result).isInstanceOf(LazyConstantBoolArray.class);
            assertThat(((LazyConstantBoolArray) result).value()).isEqualTo(value);
        }

        @Test
        void encode_mixedValues_throws() {
            // Given
            boolean[] data = {true, false};
            EncodeContext ctx = EncodeTestHelper.testCtx();

            // When
            // Then
            assertThatThrownBy(() -> ENCODER.encode(DTypes.BOOL, data, ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("not a constant array");
        }

        @Test
        void encodeCascade_mixedValues_notApplicable() {
            // Given — the cascade contract needs a non-applicable step, not an exception, so a
            // sample-selected winner that isn't constant on the full data can be excluded and retried
            boolean[] data = {true, false};

            // When
            CascadeStep step = ENCODER.encodeCascade(DTypes.BOOL, data, EncodeTestHelper.testCtx());

            // Then
            assertThat(step.applicable()).isFalse();
        }
    }

    /// #384: encode() built its EncodeResult via EncodeResult.simple(...), which defaults stats to
    /// null regardless of the constant value — even though min == max == that value by construction.
    @Nested
    class Stats {

        @Test
        void encode_i64_reportsValueAsMinAndMax() {
            // Given
            long constant = -12345L;

            // When
            EncodeResult result = ENCODER.encode(DTypes.I64, new long[]{constant, constant}, EncodeTestHelper.testCtx());

            // Then
            assertThat(result.statsMin().int64_value()).isEqualTo(constant);
            assertThat(result.statsMax().int64_value()).isEqualTo(constant);
        }

        @Test
        void encode_f64_reportsValueAsMinAndMax() {
            // Given
            double constant = 3.5;

            // When
            EncodeResult result = ENCODER.encode(DTypes.F64, new double[]{constant, constant, constant}, EncodeTestHelper.testCtx());

            // Then
            assertThat(result.statsMin().f64_value()).isEqualTo(constant);
            assertThat(result.statsMax().f64_value()).isEqualTo(constant);
        }

        @Test
        void encode_f16_reportsValueAsF16MinAndMax() {
            // Given — Rust types an F16 column's min/max as F16 scalars; an f32 one is rejected on read
            short[] data = {Float.floatToFloat16(2.5f), Float.floatToFloat16(2.5f)};

            // When
            EncodeResult result = ENCODER.encode(DTypes.F16, data, EncodeTestHelper.testCtx());

            // Then
            assertThat(result.statsMin().f16_value()).isEqualTo(0x4100L);
            assertThat(result.statsMax().f16_value()).isEqualTo(0x4100L);
        }

        @Test
        void encode_empty_statsAreNull() {
            // Given
            long[] data = {};

            // When
            EncodeResult result = ENCODER.encode(DTypes.I64, data, EncodeTestHelper.testCtx());

            // Then
            assertThat(result.statsMin()).isNull();
            assertThat(result.statsMax()).isNull();
        }
    }

    /// Rust can write a constant array whose scalar is null (proto null_value tag).
    /// The decoder must return every row null — not 0 / false (#246).
    @Nested
    class NullScalar {

        static Stream<DType> nullableDtypes() {
            return Stream.of(DTypes.I64.asNullable(), DTypes.I32.asNullable(), DTypes.F64.asNullable(),
                    DTypes.BOOL.asNullable());
        }

        @ParameterizedTest
        @MethodSource("nullableDtypes")
        void decode_nullScalar_returnsEveryRowInvalid(DType dtype) {
            // Given — scalar proto with only null_value tag set (Rust-written null constant)
            ProtoScalarValue nullScalar = ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE);
            EncodeResult encoded = EncodeResult.simple(
                    EncodingId.VORTEX_CONSTANT, EncodedBuffer.bytes(MemorySegment.ofArray(nullScalar.encode())));
            long rowCount = 1_000L;

            // When
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, rowCount, dtype, REGISTRY);
            Array result = DECODER.decode(ctx);

            // Then — every row null, not LazyConstant*(value=0) or LazyConstantBool(false); masked
            // like any nullable chunk, as Rust canonicalizes a null constant
            assertThat(result).isInstanceOf(MaskedArray.class);
            assertThat(result.length()).isEqualTo(rowCount);
            assertThat(((MaskedArray) result).isValid(0)).isFalse();
            assertThat(((MaskedArray) result).isValid(rowCount - 1)).isFalse();
        }
    }

    /// The single-scan helpers patch encodings use for their values child.
    @Nested
    class IfConstant {

        @Test
        void encodeIfConstant_differingValues_isEmpty() {
            // When
            var result = ConstantEncodingEncoder.encodeIfConstant(PType.I32, new int[]{7, 7, 8});

            // Then
            assertThat(result).isEmpty();
        }

        /// Floats compare raw bits, as Rust's `is_constant` does: -0.0 is not 0.0.
        @Test
        void encodeIfConstant_signedZeros_isEmpty() {
            // When
            var result = ConstantEncodingEncoder.encodeIfConstant(PType.F64, new double[]{0.0, -0.0});

            // Then
            assertThat(result).isEmpty();
        }

        @Test
        void encodeIfConstant_equalValues_isTheConstant() throws java.io.IOException {
            // When
            var result = ConstantEncodingEncoder.encodeIfConstant(PType.F32, new float[]{1.5f, 1.5f});

            // Then
            assertThat(result).isPresent();
            assertThat(scalarOf(result.get()).f32_value()).isEqualTo(1.5f);
        }

        @Test
        void encodeIfConstantWidened_differingValues_isEmpty() {
            // When
            var result = ConstantEncodingEncoder.encodeIfConstantWidened(PType.U16, new long[]{1, 2});

            // Then
            assertThat(result).isEmpty();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("io.github.dfa1.vortex.writer.encode.ConstantEncodingEncoderTest#widenedConstants")
        void encodeIfConstantWidened_equalValues_keepTheirSign(PType ptype, long widened,
                                                              ProtoScalarValue expected) throws java.io.IOException {
            // When
            var result = ConstantEncodingEncoder.encodeIfConstantWidened(ptype, new long[]{widened, widened});

            // Then
            assertThat(result).isPresent();
            assertThat(scalarOf(result.get())).isEqualTo(expected);
        }

        private static ProtoScalarValue scalarOf(EncodeResult result) throws java.io.IOException {
            MemorySegment seg = result.encodedBuffers().getFirst().data();
            return ProtoScalarValue.decode(seg, 0, seg.byteSize());
        }
    }

    /// Values as `PrimitiveArrays.toLongs` widens them: unsigned zero-extended, signed sign-extended.
    static Stream<Arguments> widenedConstants() {
        return Stream.of(
                Arguments.of(PType.U8, 230L, ProtoScalarValue.ofUint64Value(230L)),
                Arguments.of(PType.I8, -26L, ProtoScalarValue.ofInt64Value(-26L)),
                Arguments.of(PType.U32, 0xFFFF_FFF0L, ProtoScalarValue.ofUint64Value(0xFFFF_FFF0L)),
                Arguments.of(PType.U64, -1L, ProtoScalarValue.ofUint64Value(-1L)));
    }

    static Stream<Arguments> highUnsignedConstants() {
        return Stream.of(
                Arguments.of(PType.U8, new byte[]{(byte) 230, (byte) 230}, 230L),
                Arguments.of(PType.U16, new short[]{(short) 0xFFF0, (short) 0xFFF0}, 0xFFF0L),
                Arguments.of(PType.U32, new int[]{0xFFFF_FFF0, 0xFFFF_FFF0}, 0xFFFF_FFF0L));
    }

    /// #852: a null column is one null constant, as Rust's ConstantStrategy writes it; an empty
    /// batch has no value yet.
    @Nested
    class NullRun {

        @ParameterizedTest(name = "{0} rows")
        @ValueSource(ints = {0, 1, 3_000})
        void aNullColumn_isANullScalarOnceItHasRows(int rows) {
            // Given
            long[] data = new long[rows];

            // When
            var result = ConstantEncodingEncoder.runScalar(new DType.Null(true), data);

            // Then
            if (rows == 0) {
                assertThat(result).isEmpty();
            } else {
                assertThat(result).contains(ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE));
            }
        }
    }

    /// A constant fixed-size list (#862) is Rust's list scalar, one element scalar per slot; a
    /// list that differs in any slot, floats by raw bits, is no constant.
    @Nested
    class FixedSizeListRun {

        private static final DType.FixedSizeList U8X2 = new DType.FixedSizeList(DTypes.U8, 2, false);

        @Test
        void equalLists_areAListScalarOfTheirElements() {
            // Given
            FixedSizeListData data = new FixedSizeListData(new byte[]{(byte) 230, 7, (byte) 230, 7, (byte) 230, 7}, 3);

            // When
            var result = ConstantEncodingEncoder.runScalar(U8X2, data);

            // Then
            assertThat(result).contains(ProtoScalarValue.ofListValue(new ProtoListValue(List.of(
                    ProtoScalarValue.ofUint64Value(230L), ProtoScalarValue.ofUint64Value(7L)))));
        }

        @Test
        void listsDifferingInOneSlot_areNoConstant() {
            // Given
            FixedSizeListData data = new FixedSizeListData(new byte[]{1, 7, 1, 8}, 2);

            // When
            var result = ConstantEncodingEncoder.runScalar(U8X2, data);

            // Then
            assertThat(result).isEmpty();
        }

        @Test
        void floatsCompareByRawBits() {
            // Given: 0.0 and -0.0 are equal as doubles, not as bits
            DType.FixedSizeList f64x1 = new DType.FixedSizeList(DTypes.F64, 1, false);
            FixedSizeListData data = new FixedSizeListData(new double[]{0.0, -0.0}, 2);

            // When
            var result = ConstantEncodingEncoder.runScalar(f64x1, data);

            // Then
            assertThat(result).isEmpty();
        }

        /// Every element carrier the switch reads, each slot widened as a flat constant is.
        @ParameterizedTest(name = "{0}")
        @MethodSource("elementCarriers")
        void eachPrimitiveCarrier_buildsItsElementScalars(PType ptype, Object twoLists, List<ProtoScalarValue> expected) {
            // Given
            DType.FixedSizeList dtype = new DType.FixedSizeList(new DType.Primitive(ptype, false), 2, false);

            // When
            var result = ConstantEncodingEncoder.runScalar(dtype, new FixedSizeListData(twoLists, 2));

            // Then
            assertThat(result).contains(ProtoScalarValue.ofListValue(new ProtoListValue(expected)));
        }

        static Stream<Arguments> elementCarriers() {
            return Stream.of(
                    Arguments.of(PType.I8, new byte[]{-1, 2, -1, 2},
                            List.of(ProtoScalarValue.ofInt64Value(-1L), ProtoScalarValue.ofInt64Value(2L))),
                    Arguments.of(PType.U16, new short[]{(short) 0xFFF0, 1, (short) 0xFFF0, 1},
                            List.of(ProtoScalarValue.ofUint64Value(0xFFF0L), ProtoScalarValue.ofUint64Value(1L))),
                    Arguments.of(PType.I32, new int[]{-5, 6, -5, 6},
                            List.of(ProtoScalarValue.ofInt64Value(-5L), ProtoScalarValue.ofInt64Value(6L))),
                    Arguments.of(PType.U32, new int[]{0xFFFF_FFF0, 1, 0xFFFF_FFF0, 1},
                            List.of(ProtoScalarValue.ofUint64Value(0xFFFF_FFF0L), ProtoScalarValue.ofUint64Value(1L))),
                    Arguments.of(PType.I64, new long[]{-7L, 8L, -7L, 8L},
                            List.of(ProtoScalarValue.ofInt64Value(-7L), ProtoScalarValue.ofInt64Value(8L))),
                    Arguments.of(PType.F32, new float[]{1.5f, -0.0f, 1.5f, -0.0f},
                            List.of(ProtoScalarValue.ofF32Value(1.5f), ProtoScalarValue.ofF32Value(-0.0f))),
                    Arguments.of(PType.F64, new double[]{2.5, 3.0, 2.5, 3.0},
                            List.of(ProtoScalarValue.ofF64Value(2.5), ProtoScalarValue.ofF64Value(3.0))));
        }

        @Test
        void sizeZeroLists_areAnEmptyListScalar() {
            // Given: Rust's check_fixed_size_list_constant takes lists of size 0 as all equal
            DType.FixedSizeList empty = new DType.FixedSizeList(DTypes.U8, 0, false);

            // When
            var result = ConstantEncodingEncoder.runScalar(empty, new FixedSizeListData(new byte[0], 3));

            // Then
            assertThat(result).contains(ProtoScalarValue.ofListValue(new ProtoListValue(List.of())));
        }

        /// Elements not exactly `outerLen * fixedSize` long once crashed the writer with a raw
        /// index exception; they are no constant, and the normal pipeline handles them.
        @ParameterizedTest(name = "{0} elements")
        @ValueSource(ints = {1, 5, 6})
        void elementsOfTheWrongLength_areNoConstant(int length) {
            // Given: two lists of size 2 need 4 elements
            byte[] elements = new byte[length];

            // When
            var result = ConstantEncodingEncoder.runScalar(U8X2, new FixedSizeListData(elements, 2));

            // Then
            assertThat(result).isEmpty();
        }

        @Test
        void nullableListsAllValid_areTheListScalar() {
            // Given
            DType.FixedSizeList nullable = new DType.FixedSizeList(DTypes.U8, 2, true);
            NullableData data = new NullableData(new FixedSizeListData(new byte[]{1, 2, 1, 2}, 2), new boolean[]{true, true});

            // When
            var result = ConstantEncodingEncoder.runScalar(nullable, data);

            // Then
            assertThat(result).contains(ProtoScalarValue.ofListValue(new ProtoListValue(List.of(
                    ProtoScalarValue.ofUint64Value(1L), ProtoScalarValue.ofUint64Value(2L)))));
        }

        @Test
        void nullableListsAllNull_areANullScalar() {
            // Given
            DType.FixedSizeList nullable = new DType.FixedSizeList(DTypes.UTF8, 2, true);
            NullableData data = new NullableData(new FixedSizeListData(new String[4], 2), new boolean[]{false, false});

            // When
            var result = ConstantEncodingEncoder.runScalar(nullable, data);

            // Then
            assertThat(result).contains(ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE));
        }

        @Test
        void nullableListsPartlyNull_areNoConstant() {
            // Given: Rust's constant check refuses a fixed-size list with nulls
            DType.FixedSizeList nullable = new DType.FixedSizeList(DTypes.U8, 2, true);
            NullableData data = new NullableData(new FixedSizeListData(new byte[]{1, 2, 1, 2}, 2), new boolean[]{true, false});

            // When
            var result = ConstantEncodingEncoder.runScalar(nullable, data);

            // Then
            assertThat(result).isEmpty();
        }

        @Test
        void allNullListsOfVariants_areNoConstant() {
            // Given: Rust's supports_constant_detection excludes variant elements
            DType.FixedSizeList variants = new DType.FixedSizeList(new DType.Variant(true), 1, true);
            NullableData data = new NullableData(new FixedSizeListData(new Object[2], 2), new boolean[]{false, false});

            // When
            var result = ConstantEncodingEncoder.runScalar(variants, data);

            // Then
            assertThat(result).isEmpty();
        }
    }

    /// A binary column of one value is a constant, as Rust's constant check takes any text (#850:
    /// a zone table's one-row min of a binary column), its scalar the value's bytes.
    @Test
    void binaryOfOneValue_isABytesConstant() {
        // Given
        ConstantEncodingEncoder sut = new ConstantEncodingEncoder();
        byte[][] data = {{1, 2, 0}, {1, 2, 0}};

        // When
        EncodeResult result = sut.encode(DTypes.BINARY, data, null);

        // Then
        assertThat(sut.accepts(DTypes.BINARY)).isTrue();
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        assertThat(result.statsMin()).isEqualTo(ProtoScalarValue.ofBytesValue(new byte[]{1, 2, 0}));
    }

    @Test
    void binaryOfSeveralValues_isRefused() {
        // Given
        ConstantEncodingEncoder sut = new ConstantEncodingEncoder();
        byte[][] data = {{1}, {2}};

        // When / Then
        assertThatThrownBy(() -> sut.encode(DTypes.BINARY, data, null))
                .isInstanceOf(VortexException.class);
    }
}
