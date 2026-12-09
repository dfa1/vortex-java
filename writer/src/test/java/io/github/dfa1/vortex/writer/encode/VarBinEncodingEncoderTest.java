package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.decode.DecodeContext;

import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.decode.TestRegistry;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.core.proto.ProtoVarBinMetadata;
import io.github.dfa1.vortex.reader.decode.PrimitiveEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.VarBinEncodingDecoder;
import io.github.dfa1.vortex.writer.WriteRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class VarBinEncodingEncoderTest {

    private static final VarBinEncodingEncoder ENCODER = new VarBinEncodingEncoder();
    private static final VarBinEncodingDecoder DECODER = new VarBinEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(DECODER, new PrimitiveEncodingDecoder());

    @Nested
    class Encode {

        @Test
        void encodingId_isVortexVarbin() {
            // Given
            // When
            EncodingId result = ENCODER.encodingId();

            // Then
            assertThat(result).isEqualTo(EncodingId.VORTEX_VARBIN);
        }

        @Test
        void accepts_utf8Dtype_returnsTrue() {
            // Given
            // When
            boolean result = ENCODER.accepts(DTypes.UTF8);

            // Then
            assertThat(result).isTrue();
        }

        @Test
        void accepts_binaryDtype_returnsTrue() {
            // Given
            // When
            boolean result = ENCODER.accepts(DTypes.BINARY);

            // Then
            assertThat(result).isTrue();
        }

        @Test
        void accepts_primitiveDtype_returnsFalse() {
            // Given
            // When
            boolean result = ENCODER.accepts(DTypes.I64);

            // Then
            assertThat(result).isFalse();
        }

        @Test
        void encode_singleString_roundTrips() {
            // Given
            String[] data = {"hello"};
            EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(1);
            assertThat(result.getBytes(0)).isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
        }

        @Test
        void encode_multipleStrings_roundTrips() {
            // Given
            String[] data = {"foo", "bar", "baz"};
            EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(3);
            for (int i = 0; i < data.length; i++) {
                assertThat(result.getBytes(i)).isEqualTo(data[i].getBytes(StandardCharsets.UTF_8));
            }
        }

        @Test
        void encode_unicodeString_roundTrips() {
            // Given
            String[] data = {"héllo", "wörld", "日本語"};
            EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(3);
            for (int i = 0; i < data.length; i++) {
                assertThat(result.getBytes(i)).isEqualTo(data[i].getBytes(StandardCharsets.UTF_8));
            }
        }

        @Test
        void encode_rawBytes_roundTripByteForByte_notThroughUtf8() {
            // Given — non-UTF8 bytes (0x80 alone is not a valid UTF-8 sequence); routing this
            // through String[].getBytes(UTF_8) would corrupt it via the UTF-8 replacement
            // character. DType.Binary carries data as byte[][], not String[].
            byte[][] data = {{(byte) 0x80, (byte) 0xFF, 0x00, 0x01}, {}, {0x41, 0x42}};
            EncodeResult encoded = ENCODER.encode(DTypes.BINARY, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.BINARY, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(3);
            assertThat(result.getBytes(0)).isEqualTo(data[0]);
            assertThat(result.getBytes(1)).isEmpty();
            assertThat(result.getBytes(2)).isEqualTo(data[2]);
        }

        @Test
        void encode_rawBytesWithNullEntry_nullBecomesZeroLengthSlot() {
            // Given — mirrors encode_emptyStringInArray_roundTrips for the byte[][] path: a null
            // entry (values child of a masked/nullable layout) contributes a zero-length slot
            byte[][] data = {{0x01}, null, {0x02}};
            EncodeResult encoded = ENCODER.encode(DTypes.BINARY, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.BINARY, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(3);
            assertThat(result.getBytes(0)).isEqualTo(new byte[]{0x01});
            assertThat(result.getBytes(1)).isEmpty();
            assertThat(result.getBytes(2)).isEqualTo(new byte[]{0x02});
        }

        @Test
        void encode_emptyStringInArray_roundTrips() {
            // Given
            String[] data = {"a", "", "b"};
            EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(3);
            assertThat(result.getBytes(0)).isEqualTo(new byte[]{'a'});
            assertThat(result.getBytes(1)).isEmpty();
            assertThat(result.getBytes(2)).isEqualTo(new byte[]{'b'});
        }

        @Test
        void encode_emptyArray_producesZeroLengthResult() {
            // Given
            String[] data = {};
            EncodeResult encoded = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());
            DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, data.length, DTypes.UTF8, REGISTRY);

            // When
            VarBinArray result = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(result.length()).isZero();
        }
    }

    @Nested
    class Metadata {

        @Test
        void encode_utf8_metadata_offsetsPtype_isI64() throws Exception {
            // Given
            String[] data = {"hello", "world"};

            // When
            EncodeResult result = ENCODER.encode(DTypes.UTF8, data, EncodeTestHelper.testCtx());

            // Then
            var metaSeg = result.rootNode().metadata();
            ProtoVarBinMetadata meta = ProtoVarBinMetadata.decode(metaSeg, 0, metaSeg.byteSize());

            assertThat(meta.offsets_ptype().value()).isEqualTo(7);
        }
    }
    @Nested
    class Stats {

        @ParameterizedTest
        @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
        void minMaxStats_overRowBytes_matchesUtf8OrderOverStrings(long seed) {
            // Given — the byte compare (#565) must pick the same min/max as Utf8Order on the strings
            String[] strings = mixedOrderStrings(seed);
            MinMax expected = VarBinEncodingEncoder.minMaxStats(strings);

            // When
            MinMax result = VarBinEncodingEncoder.minMaxStats(strings, VarBinBytes.toContiguous(strings));

            // Then
            assertThat(result).isEqualTo(expected);
        }

        @ParameterizedTest
        @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
        void minMaxStats_overPerRowBytes_matchesUtf8OrderOverStrings(long seed) {
            // Given — Zstd's per-row arrays, where a null row stays a null array
            String[] strings = mixedOrderStrings(seed);
            MinMax expected = VarBinEncodingEncoder.minMaxStats(strings);

            // When
            MinMax result = VarBinEncodingEncoder.minMaxStats(strings, VarBinBytes.toRawByteArrays(strings));

            // Then
            assertThat(result).isEqualTo(expected);
        }

        /// Mixed ASCII, U+E000.. and surrogate pairs, where UTF-16 order disagrees with UTF-8, plus
        /// shared prefixes and nulls (an empty or null row in the bytes, but not a value).
        private static String[] mixedOrderStrings(long seed) {
            Random random = new Random(seed);
            String[] alphabet = {"a", "b", "é", "\uE000", "\uFFFD", "\uD83D\uDE00", "\uD800\uDC00"};
            String[] strings = new String[50];
            for (int i = 0; i < strings.length; i++) {
                if (random.nextInt(10) == 0) {
                    continue;
                }
                StringBuilder sb = new StringBuilder("prefix");
                for (int c = random.nextInt(4); c > 0; c--) {
                    sb.append(alphabet[random.nextInt(alphabet.length)]);
                }
                strings[i] = sb.toString();
            }
            return strings;
        }

        @Test
        void minMaxStats_overRowBytes_allNull_isNull() {
            // Given — every null is an empty row in the bytes, which must not become a "" min
            String[] strings = {null, null};

            // When
            MinMax result = VarBinEncodingEncoder.minMaxStats(strings, VarBinBytes.toContiguous(strings));

            // Then
            assertThat(result).isNull();
        }
    }

    /// Rust's `VarBinScheme` (#850): the offsets, narrowed to the smallest type that holds the last
    /// one, are a child the cascade compresses, where `encode` writes them plain i64.
    @Nested
    class Cascade {

        @Test
        void offsets_areANarrowedChildSlot() {
            // Given: 3 rows of 3 bytes, offsets up to 9
            VarBinEncodingEncoder sut = new VarBinEncodingEncoder();
            byte[][] rows = {{1, 2, 3}, {4, 5, 6}, {7, 8, 9}};

            // When
            CascadeStep result = sut.encodeCascade(DTypes.BINARY, rows,
                    EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.builder().registerDefaults().build()));

            // Then
            assertThat(result.openChildren()).hasSize(1);
            ChildSlot offsets = result.openChildren().getFirst();
            assertThat(offsets.childDtype()).isEqualTo(DTypes.U8);
            assertThat((byte[]) offsets.childData()).containsExactly(0, 3, 6, 9);
        }

        /// Rust rebuilds the VarBinArray around the compressed offsets, which validates them and
        /// keeps the facts as stats: sorted, from 0 to the last offset, unsigned.
        @Test
        void offsets_carryTheStatsRustKeepsFromValidatingThem() {
            // Given
            VarBinEncodingEncoder sut = new VarBinEncodingEncoder();

            // When
            CascadeStep result = sut.encodeCascade(DTypes.BINARY, new byte[][]{{1, 2}, {3}}, ctx());

            // Then
            NodeStats stats = result.openChildren().getFirst().setStats();
            assertThat(stats.min()).isEqualTo(ProtoScalarValue.ofUint64Value(0L));
            assertThat(stats.max()).isEqualTo(ProtoScalarValue.ofUint64Value(3L));
            assertThat(stats.isSorted()).isTrue();
        }

        @Test
        void wideOffsets_narrowToTheirLastValue() {
            // Given: 300 bytes in total, past u8
            VarBinEncodingEncoder sut = new VarBinEncodingEncoder();

            // When
            CascadeStep result = sut.encodeCascade(DTypes.BINARY, new byte[][]{new byte[100], new byte[200]}, ctx());

            // Then
            assertThat(result.openChildren().getFirst().childDtype()).isEqualTo(DTypes.U16);
        }

        @Test
        void empty_isOneU8Offset() {
            // Given: Rust's narrow of a lone 0 is u8
            VarBinEncodingEncoder sut = new VarBinEncodingEncoder();

            // When
            CascadeStep result = sut.encodeCascade(DTypes.BINARY, new byte[0][], ctx());

            // Then
            ChildSlot offsets = result.openChildren().getFirst();
            assertThat(offsets.childDtype()).isEqualTo(DTypes.U8);
            assertThat((byte[]) offsets.childData()).containsExactly(0);
        }

        @Test
        void nullable_keepsItsValidityAsTheSecondChild() {
            // Given
            VarBinEncodingEncoder sut = new VarBinEncodingEncoder();
            NullableData data = new NullableData(new String[]{"a", null, "b"}, new boolean[]{true, false, true});

            // When
            CascadeStep result = sut.encodeCascade(new DType.Utf8(true), data, ctx());

            // Then
            assertThat(result.openChildren()).hasSize(2);
            ChildSlot validity = result.openChildren().get(1);
            assertThat(validity.parentChildIdx()).isEqualTo(1);
            assertThat(validity.childDtype()).isEqualTo(DTypes.BOOL);
            assertThat(result.statsMin()).isEqualTo(ProtoScalarValue.ofStringValue("a"));
            assertThat(result.statsMax()).isEqualTo(ProtoScalarValue.ofStringValue("b"));
        }

        private static EncodeContext ctx() {
            return EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.builder().registerDefaults().build());
        }

        @Test
        void atDepthZero_isTheTerminalEncoding() {
            // Given
            VarBinEncodingEncoder sut = new VarBinEncodingEncoder();

            // When
            CascadeStep result = sut.encodeCascade(DTypes.BINARY, new byte[][]{{1}},
                    EncodeContext.of(Arena.ofAuto(), WriteRegistry.builder().registerDefaults().build()));

            // Then
            assertThat(result.openChildren()).isEmpty();
        }
    }
}
