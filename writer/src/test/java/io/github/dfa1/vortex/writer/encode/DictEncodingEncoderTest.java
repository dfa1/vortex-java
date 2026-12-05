package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoDictMetadata;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.decode.DecodeContext;
import io.github.dfa1.vortex.reader.decode.DictEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.PrimitiveEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.TestRegistry;
import io.github.dfa1.vortex.reader.decode.VarBinEncodingDecoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class DictEncodingEncoderTest {

    private static final DictEncodingEncoder ENCODER = new DictEncodingEncoder();
    private static final DictEncodingDecoder DECODER = new DictEncodingDecoder();
    private static final ReadRegistry PRIM_REG = TestRegistry.ofDecoders(DECODER, new PrimitiveEncodingDecoder());
    private static final ReadRegistry UTF8_REG = TestRegistry.ofDecoders(DECODER, new PrimitiveEncodingDecoder(), new VarBinEncodingDecoder());

    static Stream<int[]> i32Arrays() {
        return Stream.of(
            new int[]{0},
            new int[]{1, 2, 3},
            new int[]{0, 1, 2, 0, 1, 2, 0, 1, 2},
            new int[]{42, 42, 42, 42, 42},
            new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE, 0, Integer.MIN_VALUE, Integer.MAX_VALUE}
        );
    }

    static Stream<long[]> i64Arrays() {
        return Stream.of(
            new long[]{0L},
            new long[]{Long.MIN_VALUE, Long.MAX_VALUE, 0L, Long.MIN_VALUE},
            new long[]{1L, 2L, 1L, 2L, 1L, 2L, 1L, 2L}
        );
    }

    static Stream<Arguments> repetitiveI32Arrays() {
        return Stream.of(
            Arguments.of("binary-100", repeat(new int[]{0, 1}, 50)),
            Arguments.of("single-value-50", repeat(new int[]{42}, 50)),
            Arguments.of("three-values-60", repeat(new int[]{10, 20, 30}, 20))
        );
    }

    static Stream<Arguments> utf8Arrays() {
        return Stream.of(
            Arguments.of("single", new String[]{"hello"}),
            Arguments.of("all-unique", new String[]{"a", "b", "c"}),
            Arguments.of("repeated", new String[]{"AAPL", "GOOG", "AAPL", "MSFT", "GOOG", "AAPL"}),
            Arguments.of("unicode", new String[]{"café", "naïve", "café", "résumé", "naïve"}),
            Arguments.of("empty-string", new String[]{"", "x", "", "y", ""})
        );
    }

    private static int[] repeat(int[] pattern, int times) {
        int[] result = new int[pattern.length * times];
        for (int i = 0; i < times; i++) {
            System.arraycopy(pattern, 0, result, i * pattern.length, pattern.length);
        }
        return result;
    }

    @SuppressWarnings("SameParameterValue")
    private static String[] repeat(String[] pattern, int times) {
        String[] result = new String[pattern.length * times];
        for (int i = 0; i < times; i++) {
            System.arraycopy(pattern, 0, result, i * pattern.length, pattern.length);
        }
        return result;
    }

    @ParameterizedTest
    @MethodSource("i32Arrays")
    void encodeDecode_i32_isLossless(int[] data) {
        // Given
        EncodeResult encoded = ENCODER.encode(DTypes.I32, data, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.I32, PRIM_REG);

        // When
        Array result = DECODER.decode(ctx);

        // Then
        assertThat(result.length()).isEqualTo(data.length);
        for (int i = 0; i < data.length; i++) {
            assertThat(result.materialize(Arena.ofAuto()).get(VortexFormat.LE_INT, (long) i * 4)).as("index %d", i).isEqualTo(data[i]);
        }
    }

    @ParameterizedTest
    @MethodSource("i64Arrays")
    void encodeDecode_i64_isLossless(long[] data) {
        // Given
        EncodeResult encoded = ENCODER.encode(DTypes.I64, data, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.I64, PRIM_REG);

        // When
        Array result = DECODER.decode(ctx);

        // Then
        assertThat(result.length()).isEqualTo(data.length);
        for (int i = 0; i < data.length; i++) {
            assertThat(result.materialize(Arena.ofAuto()).get(VortexFormat.LE_LONG, (long) i * 8)).as("index %d", i).isEqualTo(data[i]);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("repetitiveI32Arrays")
    void encodedSize_lowCardinality_compressesWellVsRaw(String name, int[] data) {
        // Given
        // When
        EncodeResult result = ENCODER.encode(DTypes.I32, data, EncodeTestHelper.testCtx());

        // Then
        long encodedBytes = result.buffers().stream().mapToLong(MemorySegment::byteSize).sum();
        long rawBytes = (long) data.length * 4;
        assertThat(encodedBytes).isLessThan(rawBytes);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("utf8Arrays")
    void encodeDecode_utf8_isLossless(String name, String[] data) {
        // Given
        EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, UTF8_REG);

        // When
        Array result = DECODER.decode(ctx);

        // Then
        assertThat(result).isInstanceOf(VarBinArray.class);
        VarBinArray arr = (VarBinArray) result;
        assertThat(arr.length()).isEqualTo(data.length);
        for (int i = 0; i < data.length; i++) {
            String actual = arr.getString(i);
            assertThat(actual).as("index %d", i).isEqualTo(data[i]);
        }
    }

    @Test
    void encodedSize_lowCardinalityUtf8_compressesWellVsRaw() {
        // Given
        String[] symbols = {"AAPL", "GOOG", "MSFT"};
        String[] data = repeat(symbols, 1000);

        // When
        EncodeResult result = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());

        // Then
        long encodedBytes = result.buffers().stream().mapToLong(MemorySegment::byteSize).sum();
        long rawBytes = 3000L * 5;
        assertThat(encodedBytes).isLessThan(rawBytes);
    }

    @Test
    void encode_utf8_metadata_valuesLen_matchesUniqueCount() throws Exception {
        // Given
        String[] data = {"apple", "banana", "apple", "banana", "apple"};

        // When
        EncodeResult result = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
        var metaSeg = result.rootNode().metadata();
        ProtoDictMetadata meta = ProtoDictMetadata.decode(metaSeg, 0, metaSeg.byteSize());

        // Then
        assertThat(meta.values_len()).isEqualTo(2);
    }

    @Test
    void encodeCascade_utf8_exposesCodesAndValuesAsOpenChildren() {
        // Given — a low-cardinality Utf8 column.
        String[] data = repeat(new String[]{"apple", "banana", "cherry"}, 100);

        // When
        CascadeStep result = ENCODER.encodeCascade(DTypes.UTF8, data, EncodeTestHelper.testCtx());

        // Then — both children are left open for the cascade: codes (index 0) so they bitpack
        // (#303), and the distinct-values pool (index 1) so FSST/VarBin compete on it (#299).
        assertThat(result.isTerminal()).isFalse();
        assertThat(result.openChildren()).extracting(ChildSlot::parentChildIdx).containsExactly(0, 1);
        // Codes child: one primitive code per row.
        ChildSlot codes = result.openChildren().get(0);
        assertThat(codes.childDtype()).isInstanceOf(DType.Primitive.class);
        // Values child: the distinct pool as Utf8.
        ChildSlot values = result.openChildren().get(1);
        assertThat(values.childDtype()).isEqualTo(DTypes.UTF8);
        assertThat((String[]) values.childData()).containsExactly("apple", "banana", "cherry");
    }

    @Test
    void encodeCascade_utf8_statsUseUtf8ByteOrder() {
        // Given — U+FF61 (UTF-8 EF BD A1) and U+1F600 (F0 9F 98 80, a surrogate pair in UTF-16):
        // UTF-16 order puts the emoji first, UTF-8 order (Rust's, and every other string bound's)
        // puts it last. Dict used String::compareTo, so its bounds disagreed with VarBin's.
        String[] data = repeat(new String[]{"😀", "｡"}, 100);

        // When
        CascadeStep result = ENCODER.encodeCascade(DTypes.UTF8, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin().string_value()).isEqualTo("｡");
        assertThat(result.statsMax().string_value()).isEqualTo("😀");
    }

    @Test
    void encode_primitive_statsCarryMinAndMaxOfLogicalValues() {
        // Given — low-cardinality so dict encoding is a plausible pick; unordered so a broken
        // scan (e.g. reading dict-code range instead of logical values) would surface a wrong
        // min/max. Regression for #379: the primitive branch previously hardcoded null stats,
        // silently disabling zone-map pruning for any numeric column that dict-encoded.
        int[] data = {30, 10, 30, 20, 10};

        // When
        EncodeResult result = ENCODER.encode(DTypes.I32, data, EncodeTestHelper.testCtx());

        // Then — min/max reflect the logical column values (10..30), not the dict codes (0..2)
        assertThat(result.hasStats()).isTrue();
        assertThat(result.statsMin().int64_value()).isEqualTo(10L);
        assertThat(result.statsMax().int64_value()).isEqualTo(30L);
    }

    @Test
    void encodeCascade_primitive_statsCarryMinAndMaxOfLogicalValues() {
        // Given — same #379 regression as encode_primitive_statsCarryMinAndMaxOfLogicalValues, but
        // for the cascade entry point (CascadingCompressor), the one the "better compression"
        // option actually drives.
        long[] data = {30L, 10L, 30L, 20L, 10L};

        // When
        CascadeStep result = ENCODER.encodeCascade(DTypes.I64, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin().int64_value()).isEqualTo(10L);
        assertThat(result.statsMax().int64_value()).isEqualTo(30L);
    }

    @Test
    void encode_primitive_unsignedU32_statsUseUnsignedField() {
        // Given
        int[] data = {300, 100, 200};

        // When
        EncodeResult result = ENCODER.encode(new DType.Primitive(PType.U32, false), data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin().uint64_value()).isEqualTo(100L);
        assertThat(result.statsMax().uint64_value()).isEqualTo(300L);
    }

    @Test
    void encodeCascade_primitive_codesAndValuesSlots_carryDifferentPolicies() {
        // Given — cardinality 3 over 6 rows, so the dict gate admits the column
        int[] data = {10, 20, 30, 10, 20, 30};

        // When
        CascadeStep result = ENCODER.encodeCascade(DTypes.I32, data, EncodeTestHelper.testCtx());

        // Then — both children are open, as in Rust (`compress_child` for the values and the codes),
        // so a float pool goes through ALP instead of being written raw. The codes bar a dictionary
        // of codes and a sequence over them (codes are dictionary positions, so an arithmetic
        // description adds a level without compressing anything — issue #410), and FoR, zigzag
        // and delta anywhere below them (Rust's pull rules, #809); the values bar a second integer
        // dictionary, Rust's self-exclusion of `IntDictScheme`, and run-end and RLE, since
        // distinct values have no runs (#809)
        assertThat(result.ownedBytes()).isZero();
        assertThat(result.openChildren()).hasSize(2);
        assertThat(result.openChildren().get(0).excluded()).containsExactlyInAnyOrder(EncodingId.VORTEX_DICT,
                EncodingId.VORTEX_SEQUENCE, EncodingId.FASTLANES_FOR, EncodingId.VORTEX_ZIGZAG,
                EncodingId.FASTLANES_DELTA);
        assertThat(result.openChildren().get(1).excluded()).containsExactlyInAnyOrder(
                EncodingId.parse("vortex.int.dict"), EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE);
        assertThat((int[]) result.openChildren().get(1).childData()).containsExactly(10, 20, 30);
    }

    /// Rust 0.96's `FloatDictScheme` bars `IntDictScheme` on its values as well as its codes: the
    /// values reach integers through ALP already deduplicated, so a second dictionary there would
    /// let Java pick a tree Rust cannot.
    @Test
    void encodeCascade_float_valuesBarIntegerDictionaryToo() {
        // Given
        double[] data = {1.5, 2.5, 1.5, 2.5, 1.5, 2.5};

        // When
        CascadeStep result = ENCODER.encodeCascade(DTypes.F64, data, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.openChildren().get(1).excluded())
            .containsExactlyInAnyOrder(EncodingId.parse("vortex.float.dict"), EncodingId.parse("vortex.int.dict"),
                    EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE);
    }

    @Test
    void encodeCascade_utf8_codesAndValuesSlots_carryDifferentPolicies() {
        // Given — 2 distinct strings over 6 rows
        String[] data = {"a", "b", "a", "b", "a", "b"};

        // When
        CascadeStep result = ENCODER.encodeCascade(DTypes.UTF8, data, EncodeTestHelper.testCtx());

        // Then — the codes bar what every dictionary's codes bar, while the values pool bars a
        // second string dict plus run-end and RLE: the per-slot exclusion exists precisely because
        // two children of one encoding differ
        assertThat(result.openChildren().get(0).excluded()).containsExactlyInAnyOrder(EncodingId.VORTEX_DICT,
                EncodingId.VORTEX_SEQUENCE, EncodingId.FASTLANES_FOR, EncodingId.VORTEX_ZIGZAG,
                EncodingId.FASTLANES_DELTA);
        assertThat(result.openChildren().get(1).excluded()).containsExactlyInAnyOrder(
                EncodingId.parse("vortex.string.dict"), EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE);
    }

    /// Rust bars a scheme anywhere in its own chain, not every dictionary: below a string
    /// dictionary's values an FSST pool may still dictionary-encode its integer lengths, as Rust
    /// 0.96's probe does on `NullableTextInteropIntegrationTest`'s "unique, 85% null".
    @Test
    void dictExcluded_stringDictionaryBarsOnlyStringValues() {
        // Given
        java.util.Set<EncodingId> belowStringDict = java.util.Set.of(EncodingId.parse("vortex.string.dict"));

        // When
        boolean result = DictEncodingEncoder.dictExcluded(DTypes.UTF8, belowStringDict);

        // Then
        assertThat(result).isTrue();
        assertThat(DictEncodingEncoder.dictExcluded(DTypes.U8, belowStringDict)).isFalse();
        assertThat(DictEncodingEncoder.dictExcluded(DTypes.U8, java.util.Set.of(EncodingId.VORTEX_DICT))).isTrue();
    }

    /// Rust 0.95's `DecimalDictScheme` estimates with the integer dict cost model at the stored
    /// width, skipping more than half the valid values distinct.
    @org.junit.jupiter.api.Nested
    class Decimal {

        private static final DType.Decimal P10 = DType.Decimal.of(10, 2, false);

        @Test
        void ratio_halfOrFewerDistinct_isTheIntegerCostModelAtTheStoredWidth() {
            // Given — 8 rows over 2 values in runs of 2: 4 runs
            java.math.BigDecimal[] data = decimals(1, 1, 2, 2, 1, 1, 2, 2);

            // When
            Estimate result = DictEncodingEncoder.decimalRatio(P10, data);

            // Then — p10 is stored as i64
            assertThat(result).isEqualTo(Estimate.ratio(DictEncodingEncoder.integerDictRatio(64, 8, 2, 2)));
        }

        @Test
        void ratio_moreThanHalfDistinct_skips() {
            // When
            Estimate result = DictEncodingEncoder.decimalRatio(P10, decimals(1, 2, 3, 3));

            // Then
            assertThat(result).isEqualTo(Estimate.SKIP);
        }

        @Test
        void ratio_countsOnlyValidValues() {
            // Given — 2 valid rows of one value; the 2 nulls hold distinct placeholders
            NullableData data = new NullableData(decimals(5, 6, 5, 7), new boolean[]{true, false, true, false});

            // When
            Estimate result = DictEncodingEncoder.decimalRatio(P10, data);

            // Then
            assertThat(result).isEqualTo(Estimate.ratio(DictEncodingEncoder.integerDictRatio(64, 2, 1, 2)));
        }

        @Test
        void encodeCascade_valuesByFrequencyWithNullableCodes() {
            // Given — rows 3, null, 7, 7, null: Rust 0.96 counts the valid values only, so 7
            // (twice) takes code 0, and the codes, not the values, carry the nulls
            NullableData data = new NullableData(decimals(3, 0, 7, 7, 0),
                    new boolean[]{true, false, true, true, false});

            // When
            CascadeStep result = new DictEncodingEncoder().encodeCascade(DType.Decimal.of(10, 2, true), data,
                    EncodeTestHelper.cascadingCtx());

            // Then — a null row's code is 0, as zero is not in the dictionary
            ChildSlot codes = result.openChildren().get(0);
            assertThat(codes.childDtype()).isEqualTo(new DType.Primitive(PType.U8, true));
            NullableData codeRows = (NullableData) codes.childData();
            assertThat((byte[]) codeRows.values()).containsExactly(1, 0, 0, 0, 0);
            assertThat(codeRows.validity()).containsExactly(true, false, true, true, false);
            ChildSlot values = result.openChildren().get(1);
            java.math.BigDecimal[] entries = (java.math.BigDecimal[]) values.childData();
            assertThat(entries).hasSize(2);
            assertThat(entries[0]).isEqualByComparingTo("0.07");
            assertThat(entries[1]).isEqualByComparingTo("0.03");
            assertThat(values.excluded()).containsExactlyInAnyOrder(EncodingId.parse("vortex.decimal.dict"),
                    EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE);
        }

        @Test
        void encodeCascade_aTieGoesToTheSmallerValue() {
            // Given — 9 and 5 once each
            java.math.BigDecimal[] data = decimals(9, 5);

            // When
            CascadeStep result = new DictEncodingEncoder().encodeCascade(DType.Decimal.of(10, 2, false), data,
                    EncodeTestHelper.cascadingCtx());

            // Then
            java.math.BigDecimal[] entries = (java.math.BigDecimal[]) result.openChildren().get(1).childData();
            assertThat(entries[0]).isEqualByComparingTo("0.05");
            assertThat(entries[1]).isEqualByComparingTo("0.09");
        }

        private static java.math.BigDecimal[] decimals(long... unscaled) {
            java.math.BigDecimal[] out = new java.math.BigDecimal[unscaled.length];
            for (int i = 0; i < unscaled.length; i++) {
                out[i] = java.math.BigDecimal.valueOf(unscaled[i], 2);
            }
            return out;
        }
    }
}
