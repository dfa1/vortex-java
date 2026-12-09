package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;

import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.decode.TestRegistry;
import io.github.dfa1.vortex.reader.decode.BoolEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.DecodeContext;
import io.github.dfa1.vortex.reader.decode.ConstantEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.MaskedEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.PrimitiveEncodingDecoder;
import io.github.dfa1.vortex.writer.WriteRegistry;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.reader.array.LongArray;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaskedEncodingEncoderTest {

    private static final MaskedEncodingDecoder DECODER = new MaskedEncodingDecoder();
    private static final PrimitiveEncodingEncoder PRIM_ENCODER = new PrimitiveEncodingEncoder();
    private static final BoolEncodingEncoder BOOL_ENCODER = new BoolEncodingEncoder();
    private static final MaskedEncodingEncoder SUT = new MaskedEncodingEncoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(DECODER, new PrimitiveEncodingDecoder(), new BoolEncodingDecoder());
    private static final ReadRegistry REGISTRY_WITH_CONSTANT = TestRegistry.ofDecoders(
            DECODER, new PrimitiveEncodingDecoder(), new BoolEncodingDecoder(), new ConstantEncodingDecoder());

    private static EncodeResult maskedResult(int[] values, boolean[] validity) {
        DType i32 = DTypes.I32;
        EncodeResult childResult = PRIM_ENCODER.encode(i32, values, EncodeTestHelper.testCtx());

        List<EncodedBuffer> allBuffers = new ArrayList<>(childResult.encodedBuffers());
        EncodeNode[] children;

        if (validity == null) {
            children = new EncodeNode[]{childResult.rootNode()};
        } else {
            DType boolDtype = DTypes.BOOL;
            EncodeResult validityResult = BOOL_ENCODER.encode(boolDtype, validity, EncodeTestHelper.testCtx());
            EncodeNode remapped = EncodeNode.remapBufferIndices(
                    validityResult.rootNode(), childResult.buffers().size());
            allBuffers.addAll(validityResult.encodedBuffers());
            children = new EncodeNode[]{childResult.rootNode(), remapped};
        }

        EncodeNode maskedNode = new EncodeNode(
                EncodingId.VORTEX_MASKED, null, children, new int[]{});
        return new EncodeResult(maskedNode, allBuffers, null, null);
    }

    @Test
    void oneChild_noValidity_allPositionsValid() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        EncodeResult ctx = maskedResult(new int[]{10, 20, 30}, null);

        // When
        Array result = DECODER.decode(DecodeTestHelper.toDecodeContext(ctx, 3L, i32Nullable, REGISTRY));

        // Then
        assertThat(result).isInstanceOf(MaskedArray.class);
        MaskedArray masked = (MaskedArray) result;
        assertThat(masked.length()).isEqualTo(3);
        assertThat(masked.isValid(0)).isTrue();
        assertThat(masked.isValid(1)).isTrue();
        assertThat(masked.isValid(2)).isTrue();
    }

    @Test
    void twoChildren_withValidity_masksNulls() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        EncodeResult ctx = maskedResult(new int[]{1, 2, 3, 4, 5},
                new boolean[]{true, false, true, false, true});

        // When
        Array result = DECODER.decode(DecodeTestHelper.toDecodeContext(ctx, 5L, i32Nullable, REGISTRY));

        // Then
        MaskedArray masked = (MaskedArray) result;
        assertThat(masked.length()).isEqualTo(5);
        assertThat(masked.isValid(0)).isTrue();
        assertThat(masked.isValid(1)).isFalse();
        assertThat(masked.isValid(2)).isTrue();
        assertThat(masked.isValid(3)).isFalse();
        assertThat(masked.isValid(4)).isTrue();
    }

    @Test
    void dtype_isNullable() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        EncodeResult ctx = maskedResult(new int[]{1, 2, 3}, null);

        // When
        Array result = DECODER.decode(DecodeTestHelper.toDecodeContext(ctx, 3L, i32Nullable, REGISTRY));

        // Then
        assertThat(result.dtype().nullable()).isTrue();
    }

    @Test
    void inner_containsChildValues() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        EncodeResult ctx = maskedResult(new int[]{7, 8, 9}, null);

        // When
        MaskedArray result = (MaskedArray) DECODER.decode(DecodeTestHelper.toDecodeContext(ctx, 3L, i32Nullable, REGISTRY));
        IntArray inner = (IntArray) result.inner();

        // Then
        assertThat(inner.materialize(Arena.ofAuto()).get(VortexFormat.LE_INT, 0L)).isEqualTo(7);
        assertThat(inner.materialize(Arena.ofAuto()).get(VortexFormat.LE_INT, 4L)).isEqualTo(8);
        assertThat(inner.materialize(Arena.ofAuto()).get(VortexFormat.LE_INT, 8L)).isEqualTo(9);
    }

    @Test
    void buffersPresentThrows() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);

        EncodeNode childNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 0);
        EncodeNode maskedNode = new EncodeNode(
                EncodingId.VORTEX_MASKED, null,
                new EncodeNode[]{childNode}, new int[]{1});
        MemorySegment dummyBuf = Arena.ofAuto().allocate(4);
        EncodeResult result = new EncodeResult(maskedNode, List.of(EncodedBuffer.bytes(dummyBuf), EncodedBuffer.bytes(dummyBuf)), null, null);
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(result, 1L, i32Nullable, REGISTRY);

        // When
        // Then
        assertThatThrownBy(() -> DECODER.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("expected 0 buffers");
    }

    @Test
    void zeroChildrenThrows() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);

        EncodeNode maskedNode = new EncodeNode(
                EncodingId.VORTEX_MASKED, null, new EncodeNode[]{}, new int[]{});
        EncodeResult result = new EncodeResult(maskedNode, List.of(), null, null);
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(result, 0L, i32Nullable, REGISTRY);

        // When
        // Then
        assertThatThrownBy(() -> DECODER.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("expected 1 or 2 children");
    }

    @Test
    void threeChildrenThrows() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);

        DType i32 = DTypes.I32;
        EncodeResult childResult = PRIM_ENCODER.encode(i32, new int[]{1}, EncodeTestHelper.testCtx());
        EncodeNode childNode = childResult.rootNode();
        EncodeNode maskedNode = new EncodeNode(
                EncodingId.VORTEX_MASKED, null,
                new EncodeNode[]{childNode, childNode, childNode}, new int[]{});
        List<EncodedBuffer> bufs = new ArrayList<>(childResult.encodedBuffers());
        EncodeResult result = new EncodeResult(maskedNode, bufs, null, null);
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(result, 1L, i32Nullable, REGISTRY);

        // When
        // Then
        assertThatThrownBy(() -> DECODER.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("expected 1 or 2 children");
    }

    @ParameterizedTest(name = "{0} rows -> {1}")
    @CsvSource({"3, vortex.bool", "17, vortex.constant"})
    void allValidBitmap_isAConstantOnlyFromSeventeenRows(int rows, String expected) {
        // Given — an all-valid bitmap: a constant only when smaller, from 17 rows, as Rust's
        // compress_as_constant keeps it (#856); 3 rows stay a 1-byte bitmap
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        boolean[] validity = new boolean[rows];
        Arrays.fill(validity, true);
        NullableData data = new NullableData(new int[rows], validity);

        // When
        EncodeResult result = SUT.encode(i32Nullable, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.parse(expected));

        // And it round-trips to an all-valid MaskedArray
        MaskedArray masked = (MaskedArray) DECODER.decode(
                DecodeTestHelper.toDecodeContext(result, rows, i32Nullable, REGISTRY_WITH_CONSTANT));
        assertThat(masked.isValid(rows - 1)).isTrue();
    }

    @ParameterizedTest(name = "{0} rows all {1}, constant excluded: {2} -> {3}")
    @CsvSource({
            // Rust's AllInvalid is a constant at any length; a short all-valid bitmap stays one
            "10, false, false, vortex.constant",
            "10, true, false, vortex.bool",
            "17, true, false, vortex.constant",
            // with vortex.constant excluded Rust writes the bitmap (resolve_validity_with_len)
            "10, false, true, vortex.bool",
            "100, false, true, vortex.bool",
            "100, true, true, vortex.bool"})
    void encodeValidity_appliesRustsConstantRules(int rows, boolean valid, boolean constantExcluded, String expected) {
        // Given
        boolean[] validity = new boolean[rows];
        Arrays.fill(validity, valid);
        EncodeContext ctx = EncodeTestHelper.testCtx();
        if (constantExcluded) {
            ctx = ctx.withExcluded(Set.of(EncodingId.VORTEX_CONSTANT));
        }

        // When
        EncodeResult result = MaskedEncodingEncoder.encodeValidity(validity, ctx);

        // Then
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.parse(expected));
    }

    @Test
    void allInvalidColumn_encodesValidityAsConstant() {
        // Given
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        NullableData data = new NullableData(new int[]{0, 0, 0}, new boolean[]{false, false, false});

        // When
        EncodeResult result = SUT.encode(i32Nullable, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);

        Array decoded = DECODER.decode(DecodeTestHelper.toDecodeContext(result, 3L, i32Nullable, REGISTRY_WITH_CONSTANT));
        MaskedArray masked = (MaskedArray) decoded;
        assertThat(masked.isValid(0)).isFalse();
        assertThat(masked.isValid(1)).isFalse();
        assertThat(masked.isValid(2)).isFalse();
    }

    @Test
    void mixedValidity_stillEncodesAsRawBitmap() {
        // Given — a regression guard: mixed validity must not be misdetected as constant
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        NullableData data = new NullableData(new int[]{1, 2, 3}, new boolean[]{true, false, true});

        // When
        EncodeResult result = SUT.encode(i32Nullable, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);

        Array decoded = DECODER.decode(DecodeTestHelper.toDecodeContext(result, 3L, i32Nullable, REGISTRY));
        MaskedArray masked = (MaskedArray) decoded;
        assertThat(masked.isValid(0)).isTrue();
        assertThat(masked.isValid(1)).isFalse();
        assertThat(masked.isValid(2)).isTrue();
    }

    @Test
    void mixedValidity_statsIgnoreThePlaceholderAtInvalidSlots() {
        // Given — a `long[]` cannot represent "no value", so NullableData's invalid slots carry a
        // placeholder (0 here); 0 is not even in the true value set (500..900), and the true min
        // (500) sits behind a leading invalid slot a naive scan would still see as 0. Regression
        // guard: MaskedEncodingEncoder must compute stats from (values, validity), excluding invalid
        // slots — not trust whichever inner encoder ran blindly over the placeholder-filled array.
        DType i64Nullable = new DType.Primitive(PType.I64, true);
        NullableData data = new NullableData(
                new long[]{0L, 500L, 600L, 0L, 700L, 800L, 0L, 900L},
                new boolean[]{false, true, true, false, true, true, false, true});

        // When
        EncodeResult result = SUT.encode(i64Nullable, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.hasStats()).isTrue();
        assertThat(result.statsMin().int64_value()).isEqualTo(500L);
        assertThat(result.statsMax().int64_value()).isEqualTo(900L);
    }

    @Test
    void allInvalidColumn_hasNoStats() {
        // Given — every slot invalid: no real value exists to report, so MIN/MAX must be null
        // (not the 0 placeholder), matching Rust's per-zone-nullable zone-map semantics (#378).
        DType i64Nullable = new DType.Primitive(PType.I64, true);
        NullableData data = new NullableData(new long[]{0L, 0L, 0L}, new boolean[]{false, false, false});

        // When
        EncodeResult result = SUT.encode(i64Nullable, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.hasStats()).isFalse();
    }


    @ParameterizedTest(name = "every {0}th row null, runs of {1}")
    @CsvSource({
            // 1 in 10 null: sparse prices each at 4 bytes (250 / 802) and 400 runs at 8.125
            // (250 / 3250), so Rust keeps the bitmap; Java's old actual-bytes rule took sparse
            "10, 1, vortex.bool",
            // 1 in 100 null: 250 bitmap bytes / (20 * 4 + 2) beats one, run-end does not
            "100, 1, vortex.sparse",
            // 4 runs of 500: 250 / (4 * 8.125) wins, the 1000 exceptions price sparse out
            "1, 500, vortex.runend"
    })
    void withCascade_picksTheValidityEncodingRustEstimates(int nullEvery, int runLength, String expected) {
        // Given: 2000 rows; with runs of 500, alternating valid and null runs, else every
        // `nullEvery`th row null (#828: Rust's bool schemes, by its estimates, not actual bytes)
        int n = 2_000;
        int[] values = new int[n];
        boolean[] validity = new boolean[n];
        for (int i = 0; i < n; i++) {
            values[i] = i;
            validity[i] = runLength > 1 ? (i / runLength) % 2 == 0 : i % nullEvery != 0;
        }
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        NullableData data = new NullableData(values, validity);
        EncodeContext cascadeCtx = EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.loadAll());

        // When
        EncodeResult result = SUT.encode(i32Nullable, data, cascadeCtx);

        // Then
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.parse(expected));
        Array decoded = DECODER.decode(DecodeTestHelper.toDecodeContext(result, (long) n, i32Nullable, ReadRegistry.loadAll()));
        MaskedArray masked = (MaskedArray) decoded;
        for (int i = 0; i < n; i++) {
            assertThat(masked.isValid(i)).as("row %d", i).isEqualTo(validity[i]);
        }
    }

    @Test
    void nullableBool_keepsItsValuesABitmap() {
        // Given: long runs a non-null bool column would take as run-end; Rust's bool schemes match
        // a non-null bool only, so a nullable one keeps its values a plain vortex.bool (#828)
        int n = 4_000;
        boolean[] values = new boolean[n];
        boolean[] validity = new boolean[n];
        for (int i = 0; i < n; i++) {
            values[i] = (i / 1_000) % 2 == 1;
            validity[i] = i % 97 != 0;
        }
        DType boolNullable = DTypes.BOOL.asNullable();
        EncodeContext cascadeCtx = EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.loadAll());

        // When
        EncodeResult result = SUT.encode(boolNullable, new NullableData(values, validity), cascadeCtx);

        // Then
        assertThat(result.rootNode().children()[0].encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
    }

    @Test
    void withCascade_denseRandomNulls_keepsRawBitmap() {
        // Given — ~50% nulls with no exploitable structure: sparse patch overhead (index + value
        // per minority row) can't beat a raw 1-bit/row bitmap, so the comparison must keep the
        // bitmap rather than always preferring sparse.
        int n = 2_000;
        int[] values = new int[n];
        boolean[] validity = new boolean[n];
        java.util.Random rng = new java.util.Random(7);
        for (int i = 0; i < n; i++) {
            values[i] = i;
            validity[i] = rng.nextBoolean();
        }
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        NullableData data = new NullableData(values, validity);
        EncodeContext cascadeCtx = EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.loadAll());

        // When
        EncodeResult result = SUT.encode(i32Nullable, data, cascadeCtx);

        // Then
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);

        // And it still round-trips exactly
        Array decoded = DECODER.decode(DecodeTestHelper.toDecodeContext(result, (long) n, i32Nullable, ReadRegistry.loadAll()));
        MaskedArray masked = (MaskedArray) decoded;
        for (int i = 0; i < n; i++) {
            assertThat(masked.isValid(i)).as("row %d", i).isEqualTo(validity[i]);
        }
    }

    @Test
    void withCascade_clusteredNulls_prefersRunEndOverSparseAndRawBitmap() {
        // Given — 2000 rows, one contiguous invalid stretch (rows 500-999): a handful of runs,
        // where sparse would pay a patch per invalid row but run-end pays only for the two
        // boundaries — the shape run-end targets that sparse does not.
        int n = 2_000;
        int[] values = new int[n];
        boolean[] validity = new boolean[n];
        for (int i = 0; i < n; i++) {
            values[i] = i;
            validity[i] = i < 500 || i >= 1_000;
        }
        DType i32Nullable = new DType.Primitive(PType.I32, true);
        NullableData data = new NullableData(values, validity);
        EncodeContext cascadeCtx = EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.loadAll());

        // When
        EncodeResult result = SUT.encode(i32Nullable, data, cascadeCtx);

        // Then — the validity child picked vortex.runend over sparse and a raw bitmap
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_RUNEND);

        // And every value and null position round-trips exactly
        Array decoded = DECODER.decode(DecodeTestHelper.toDecodeContext(result, (long) n, i32Nullable, ReadRegistry.loadAll()));
        MaskedArray masked = (MaskedArray) decoded;
        for (int i = 0; i < n; i++) {
            assertThat(masked.isValid(i)).as("row %d", i).isEqualTo(validity[i]);
        }
    }

    /// Rust's compressor turns an all-invalid array into one null-scalar `vortex.constant` before
    /// trying any scheme (`compressor/cascade.rs`); Java wrapped it in `vortex.masked` over a
    /// constant `0` values child, a different tree carrying nothing.
    @Nested
    class AllNull {

        private static final int ROWS = 2_000;
        private static final ReadRegistry READ = ReadRegistry.loadAll();

        @ParameterizedTest(name = "{0}")
        @MethodSource("everyCarrier")
        void isOneNullConstantThatReadsBackAllNull(DType dtype, Object values) throws IOException {
            // Given
            NullableData data = new NullableData(values, new boolean[ROWS]);

            // When
            EncodeResult result = SUT.encode(dtype, data, EncodeTestHelper.cascadingCtx());

            // Then: one leaf constant whose scalar is null, with no min/max for a zone without values
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
            assertThat(result.rootNode().children()).isEmpty();
            assertThat(result.buffers()).hasSize(1);
            assertThat(result.statsMin()).isNull();
            assertThat(result.statsMax()).isNull();
            MemorySegment scalar = result.buffers().getFirst();
            assertThat(ProtoScalarValue.decode(scalar, 0, scalar.byteSize()).null_value()).isNotNull();
            assertEveryRowNull(READ.decode(DecodeTestHelper.toDecodeContext(result, ROWS, dtype, READ)));
        }

        static Stream<Arguments> everyCarrier() {
            return Stream.of(
                    Arguments.of(DTypes.I8.asNullable(), new byte[ROWS]),
                    Arguments.of(DTypes.U8.asNullable(), new byte[ROWS]),
                    Arguments.of(DTypes.I16.asNullable(), new short[ROWS]),
                    Arguments.of(DTypes.U16.asNullable(), new short[ROWS]),
                    Arguments.of(DTypes.F16.asNullable(), new short[ROWS]),
                    Arguments.of(DTypes.I32.asNullable(), new int[ROWS]),
                    Arguments.of(DTypes.U32.asNullable(), new int[ROWS]),
                    Arguments.of(DTypes.I64.asNullable(), new long[ROWS]),
                    Arguments.of(DTypes.U64.asNullable(), new long[ROWS]),
                    Arguments.of(DTypes.F32.asNullable(), new float[ROWS]),
                    Arguments.of(DTypes.F64.asNullable(), new double[ROWS]),
                    Arguments.of(DTypes.BOOL.asNullable(), new boolean[ROWS]),
                    Arguments.of(DTypes.UTF8.asNullable(), new String[ROWS]),
                    Arguments.of(DTypes.UTF8.asNullable(), new byte[ROWS][]),
                    Arguments.of(DTypes.BINARY.asNullable(), new byte[ROWS][]),
                    Arguments.of(new DType.Decimal((byte) 10, (byte) 2, true), new BigDecimal[ROWS]),
                    Arguments.of(new DType.Decimal((byte) 38, (byte) 4, true), new BigDecimal[ROWS]));
        }

        @Test
        void anUncompressedWriteKeepsTheMask() {
            // Given: depth 0 writes without the compressor, where Rust keeps the array's own validity
            NullableData data = new NullableData(new long[ROWS], new boolean[ROWS]);

            // When
            EncodeResult result = SUT.encode(DTypes.I64.asNullable(), data, EncodeTestHelper.testCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            assertEveryRowNull(READ.decode(DecodeTestHelper.toDecodeContext(result, ROWS, DTypes.I64.asNullable(), READ)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("canonicalWithoutCompressor")
        void anUncompressedWriteMasksTheCanonicalEncoding(DType dtype, Object values, EncodingId canonical) {
            // Given: depth 0 has no compressor, only the canonical fallbacks, and bool and struct had
            // none, so a Parquet import of a nullable bool or struct column wrote no file at all
            boolean[] validity = new boolean[ROWS];
            Arrays.fill(validity, 0, ROWS / 2, true);

            // When
            EncodeResult result = SUT.encode(dtype, new NullableData(values, validity), EncodeTestHelper.testCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            assertThat(result.rootNode().children()[0].encodingId()).isEqualTo(canonical);
        }

        static Stream<Arguments> canonicalWithoutCompressor() {
            return Stream.of(
                    Arguments.of(DTypes.BOOL.asNullable(), new boolean[ROWS], EncodingId.VORTEX_BOOL),
                    Arguments.of(new DType.Struct(List.of(ColumnName.of("a")), List.of(DTypes.I64), true),
                            new StructData(List.of(new long[ROWS])), EncodingId.VORTEX_STRUCT));
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 1, ROWS / 2, ROWS - 1})
        void oneValidRowKeepsTheMask(int validRow) {
            // Given: a single valid row anywhere, first and last included, is not an all-null chunk
            long[] values = new long[ROWS];
            values[validRow] = 42;
            boolean[] validity = new boolean[ROWS];
            validity[validRow] = true;

            // When
            EncodeResult result = SUT.encode(DTypes.I64.asNullable(), new NullableData(values, validity), EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            MaskedArray masked = (MaskedArray) READ.decode(
                    DecodeTestHelper.toDecodeContext(result, ROWS, DTypes.I64.asNullable(), READ));
            for (int i = 0; i < ROWS; i++) {
                assertThat(masked.isValid(i)).as("row %d", i).isEqualTo(i == validRow);
            }
            assertThat(((LongArray) masked.inner()).getLong(validRow)).isEqualTo(42);
        }

        @Test
        void anAllValidChunkIsNotANullConstant() {
            // Given: every row valid and equal; the all-equal validity check must not read as all-null
            boolean[] validity = new boolean[ROWS];
            Arrays.fill(validity, true);

            // When
            EncodeResult result = SUT.encode(DTypes.I64.asNullable(), new NullableData(new long[ROWS], validity),
                    EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            MaskedArray masked = (MaskedArray) READ.decode(
                    DecodeTestHelper.toDecodeContext(result, ROWS, DTypes.I64.asNullable(), READ));
            assertThat(masked.isValid(0)).isTrue();
            assertThat(masked.isValid(ROWS - 1)).isTrue();
        }

        @Test
        void anEmptyChunkIsNotANullConstant() {
            // Given: zero rows have no null to speak of

            // When
            EncodeResult result = SUT.encode(DTypes.I64.asNullable(), new NullableData(new long[0], new boolean[0]),
                    EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
        }

        private static void assertEveryRowNull(Array decoded) {
            assertThat(decoded).isInstanceOf(MaskedArray.class);
            assertThat(decoded.length()).isEqualTo(ROWS);
            MaskedArray masked = (MaskedArray) decoded;
            for (int i = 0; i < ROWS; i++) {
                assertThat(masked.isValid(i)).as("row %d", i).isFalse();
            }
        }
    }
}
