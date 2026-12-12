package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.decode.DecodeContext;

import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.decode.TestRegistry;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoALPRDMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.reader.decode.AlpRdEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.BitpackedEncodingDecoder;
import io.github.dfa1.vortex.reader.decode.PrimitiveEncodingDecoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class AlpRdEncodingEncoderTest {

    @Test
    void dirtyNullsNeitherTrainTheDictionaryNorBecomeExceptions() {
        // Given — Rust 0.97's test_alprd_scheme_ignores_dirty_nulls: every 10th row is null and
        // holds bits whose left parts match no valid value's; 0.96 trained on them and patched
        // them, 0.97 samples valid rows only and splits a null into zero parts
        double[] values = new double[4096];
        boolean[] validity = new boolean[4096];
        for (int row = 0; row < values.length; row++) {
            validity[row] = row % 10 != 0;
            if (validity[row]) {
                values[row] = 1.0 + (row % 64) * 1e-6;
            } else {
                long prefix = row % 16;
                values[row] = Double.longBitsToDouble((0x2000 + prefix * 0x0333) << 48 | 0x1234_5678_9abcL);
            }
        }

        // When
        EncodeResult result = new AlpRdEncodingEncoder().encode(DTypes.F64.asNullable(),
                new NullableData(values, validity), EncodeTestHelper.testCtx());

        // Then — left and right parts only, no left-part patches
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_ALPRD);
        assertThat(result.rootNode().children()).hasSize(2);
    }

    @Test
    void encode_f64_roundTrip() {
        // Given
        double[] values = {0.1, 0.2, 0.3, 0.4, 0.5};
        var encoder = new AlpRdEncodingEncoder();
        var decoder = new AlpRdEncodingDecoder();
        ReadRegistry registry = TestRegistry.ofDecoders(decoder, new BitpackedEncodingDecoder(), new PrimitiveEncodingDecoder());

        // When
        EncodeResult encoded = encoder.encode(DTypes.F64, values, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, values.length, DTypes.F64, registry);
        var result = decoder.decode(ctx);

        // Then
        for (int i = 0; i < values.length; i++) {
            assertThat(((io.github.dfa1.vortex.reader.array.DoubleArray) result).getDouble(i))
                    .as("index %d", i).isCloseTo(values[i], within(1e-9));
        }
    }

    @Test
    void encode_f32_roundTrip() {
        // Given — exercises the F32 path (encodeF32 + Dictionary32 selection),
        // distinct from the F64 path which uses Dictionary64
        float[] values = {0.1f, 0.2f, 0.3f, 0.4f, 0.5f};
        var encoder = new AlpRdEncodingEncoder();
        var decoder = new AlpRdEncodingDecoder();
        ReadRegistry registry = TestRegistry.ofDecoders(decoder, new BitpackedEncodingDecoder(), new PrimitiveEncodingDecoder());

        // When
        EncodeResult encoded = encoder.encode(DTypes.F32, values, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, values.length, DTypes.F32, registry);
        var result = decoder.decode(ctx);

        // Then
        for (int i = 0; i < values.length; i++) {
            assertThat(((io.github.dfa1.vortex.reader.array.FloatArray) result).getFloat(i))
                    .as("index %d", i).isCloseTo(values[i], within(1e-6f));
        }
    }

    @Test
    void encode_f64_metadata_rightBitWidth_isNonZero() throws Exception {
        // Given — ALPRD splits F64 into left+right parts; right_bit_width>0 means real encoding happened
        // if tag drifts, right_bit_width reads as 0 (proto3 default) and right parts are all zero
        double[] values = {0.1, 0.2, 0.3, 0.4, 0.5};
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());
        var metaSeg = result.rootNode().metadata();
        ProtoALPRDMetadata meta = ProtoALPRDMetadata.decode(metaSeg, 0, metaSeg.byteSize());

        // Then
        assertThat(meta.right_bit_width()).isGreaterThan(0);
    }

    @Test
    void encode_f64_packsBothPartsAtTheDictionaryWidths() throws IOException {
        // Given — quarters, whose right parts are all zero: a histogram would pack them in 0 bits,
        // but Rust packs them at the right bit width, and the left codes at the width of the
        // largest code, never narrower, so the cascade measures ALP-RD as Rust does
        double[] values = new double[2048];
        for (int i = 0; i < values.length; i++) {
            values[i] = (i % 5) * 0.25;
        }
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());

        // Then
        var metaSeg = result.rootNode().metadata();
        ProtoALPRDMetadata meta = ProtoALPRDMetadata.decode(metaSeg, 0, metaSeg.byteSize());
        int leftWidth = Math.max(1, Integer.SIZE - Integer.numberOfLeadingZeros(meta.dict_len() - 1));
        assertThat(result.buffers().get(0).byteSize()).isEqualTo(2048L * leftWidth / 8);
        assertThat(result.buffers().get(1).byteSize()).isEqualTo(2048L * meta.right_bit_width() / 8);
    }

    @Test
    void encode_f64_tiedPrefixesGetDeterministicDictionaryCodes() throws IOException {
        // Given: the `alp` crate's own tie test (rd_encoder_uses_deterministic_codes_for_tied_prefixes).
        // Several left parts occur equally often, so which eight make the dictionary, and in what
        // order, used to depend on HashMap iteration order; Rust ranks ties by ascending pattern
        double[] values = new double[1000];
        for (int i = 0; i < values.length; i++) {
            long rowId = 1_000 + i;
            values[i] = ((rowId * 53) % 36_000) / 100.0 - 180.0;
        }
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());
        var metaSeg = result.rootNode().metadata();
        ProtoALPRDMetadata meta = ProtoALPRDMetadata.decode(metaSeg, 0, metaSeg.byteSize());

        // Then
        assertThat(meta.right_bit_width()).isEqualTo(53);
        assertThat(meta.dict()).containsExactly(514, 1538, 515, 1539, 513, 1537, 512, 1536);
    }

    @Test
    void encode_f64_tiedPrefixesRankUnsignedSoNegativesComeAfterPositives() throws IOException {
        // Given: +-1, 2, 4, 8, each 100 times, so eight left parts tie on count. Negative doubles
        // have the sign bit set, so their 16-bit pattern is >= 0x8000: a signed comparison would
        // rank them first, while Rust (and the wire format) order ties by the unsigned pattern
        double[] values = new double[800];
        for (int i = 0; i < values.length; i++) {
            double magnitude = 1 << (i % 4);
            values[i] = (i / 4) % 2 == 0 ? magnitude : -magnitude;
        }
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());
        var metaSeg = result.rootNode().metadata();
        ProtoALPRDMetadata meta = ProtoALPRDMetadata.decode(metaSeg, 0, metaSeg.byteSize());

        // Then
        assertThat(meta.right_bit_width()).isEqualTo(48);
        assertThat(meta.dict()).containsExactly(0x3FF0, 0x4000, 0x4010, 0x4020, 0xBFF0, 0xC000, 0xC010, 0xC020);
    }

    @Test
    void encode_f32_tiedPrefixesRankUnsignedSoNegativesComeAfterPositives() throws IOException {
        // Given: the F32 twin of the F64 case above; same reason, same eight tied patterns shape
        float[] values = new float[800];
        for (int i = 0; i < values.length; i++) {
            float magnitude = 1 << (i % 4);
            values[i] = (i / 4) % 2 == 0 ? magnitude : -magnitude;
        }
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F32, values, EncodeTestHelper.testCtx());
        var metaSeg = result.rootNode().metadata();
        ProtoALPRDMetadata meta = ProtoALPRDMetadata.decode(metaSeg, 0, metaSeg.byteSize());

        // Then
        assertThat(meta.right_bit_width()).isEqualTo(16);
        assertThat(meta.dict()).containsExactly(0x3F80, 0x4000, 0x4080, 0x4100, 0xBF80, 0xC000, 0xC080, 0xC100);
    }

    @Test
    void encode_f64_trainsTheDictionaryOnRunsSpreadOverTheArray() {
        // Given: 131072 values whose exponent changes every 64 rows, with 1.0 at every 256th row.
        // A sample taken every 256th row sees only 1.0, builds a one-entry dictionary, and sends
        // every other value to the exceptions (the klines quote_volume column paid 70-120 KB a
        // chunk for it); Rust trains on 64 evenly spread runs of 64 values and sees all eight
        Random random = new Random(7);
        double[] values = new double[131_072];
        for (int i = 0; i < values.length; i++) {
            values[i] = i % 256 == 0 ? 1.0 : Math.scalb(1.0 + random.nextDouble(), (i / 64) % 8);
        }
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());

        // Then: left and right parts only, no exception patches
        assertThat(result.rootNode().children()).hasSize(2);
    }

    @Test
    void encode_f64_patchesAreNarrowedPrimitivesAndConstantWhenEqual() throws IOException {
        // Given: eight common exponents fill the dictionary; three outliers share one exponent
        // that is not in it, so their left parts are equal exceptions. Rust's compress_patches keeps
        // the indices as a plain primitive of the smallest unsigned type (u16 here: positions below
        // 65536) and turns equal values into a constant array, with no bit-packing. Rust 0.95
        // (#11644) adds the chunk offsets: 2000 rows are two 1024-row chunks
        Random random = new Random(11);
        double[] values = new double[2_000];
        for (int i = 0; i < values.length; i++) {
            values[i] = Math.scalb(1.0 + random.nextDouble(), i % 8);
        }
        values[100] = Math.scalb(1.5, 20);
        values[900] = Math.scalb(1.25, 20);
        values[1_700] = Math.scalb(1.75, 20);
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());
        var metaSeg = result.rootNode().metadata();
        ProtoALPRDMetadata meta = ProtoALPRDMetadata.decode(metaSeg, 0, metaSeg.byteSize());

        // Then
        EncodeNode[] children = result.rootNode().children();
        assertThat(children).hasSize(5);
        assertThat(children[2].encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
        assertThat(children[3].encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        assertThat(children[4].encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
        assertThat(meta.patches().len()).isEqualTo(3);
        assertThat(meta.patches().indices_ptype()).isEqualTo(ProtoPType.fromValue(PType.U16.ordinal()));
        assertThat(meta.patches().chunk_offsets_len()).isEqualTo(2L);
        assertThat(meta.patches().chunk_offsets_ptype()).isEqualTo(ProtoPType.fromValue(PType.U8.ordinal()));
    }

    @Test
    void encode_f64_patchValuesStayPrimitiveWhenTheyDiffer() {
        // Given: as above, but the outliers have two different exponents, so the exceptions differ
        Random random = new Random(11);
        double[] values = new double[2_000];
        for (int i = 0; i < values.length; i++) {
            values[i] = Math.scalb(1.0 + random.nextDouble(), i % 8);
        }
        values[100] = Math.scalb(1.5, 20);
        values[900] = Math.scalb(1.25, 30);
        var sut = new AlpRdEncodingEncoder();

        // When
        EncodeResult result = sut.encode(DTypes.F64, values, EncodeTestHelper.testCtx());

        // Then
        EncodeNode[] children = result.rootNode().children();
        assertThat(children).hasSize(5);
        assertThat(children[3].encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
    }

    // Property test: ALPRD is a lossless raw-bit split (dictionary left parts + bit-packed right parts,
    // exceptions stored verbatim), so the round-trip must be *bit-exact* for arbitrary finite values —
    // including -0.0 and exception-heavy random data where most left parts miss the 8-entry dictionary.
    // Sizes past 512 (the sampling window) and past one bit-pack chunk exercise the exception + multi-
    // chunk paths the 5-element happy-path tests never reach.
    @ParameterizedTest(name = "f64/{0}")
    @MethodSource("sizes")
    void encodeDecode_randomF64_isBitExact(int n) {
        // Given
        double[] values = randomDoubles(n, new Random(0xA1B2C3D4L + n));
        var decoder = new AlpRdEncodingDecoder();
        ReadRegistry registry = TestRegistry.ofDecoders(decoder, new BitpackedEncodingDecoder(), new PrimitiveEncodingDecoder());

        // When
        EncodeResult encoded = new AlpRdEncodingEncoder().encode(DTypes.F64, values, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, n, DTypes.F64, registry);
        DoubleArray result = (DoubleArray) decoder.decode(ctx);

        // Then
        assertThat(result.length()).isEqualTo(n);
        for (int i = 0; i < n; i++) {
            assertThat(Double.doubleToRawLongBits(result.getDouble(i)))
                    .as("idx %d", i).isEqualTo(Double.doubleToRawLongBits(values[i]));
        }
    }

    @ParameterizedTest(name = "f32/{0}")
    @MethodSource("sizes")
    void encodeDecode_randomF32_isBitExact(int n) {
        // Given
        float[] values = randomFloats(n, new Random(0xE5F60718L + n));
        var decoder = new AlpRdEncodingDecoder();
        ReadRegistry registry = TestRegistry.ofDecoders(decoder, new BitpackedEncodingDecoder(), new PrimitiveEncodingDecoder());

        // When
        EncodeResult encoded = new AlpRdEncodingEncoder().encode(DTypes.F32, values, EncodeTestHelper.testCtx());
        DecodeContext ctx = DecodeTestHelper.toDecodeContext(encoded, n, DTypes.F32, registry);
        FloatArray result = (FloatArray) decoder.decode(ctx);

        // Then
        assertThat(result.length()).isEqualTo(n);
        for (int i = 0; i < n; i++) {
            assertThat(Float.floatToRawIntBits(result.getFloat(i)))
                    .as("idx %d", i).isEqualTo(Float.floatToRawIntBits(values[i]));
        }
    }

    @Test
    void encode_f64_reportsMinMaxStats() {
        // Given — #382: buildEncodeResult hardcoded (null, null), silently defeating zone-map
        // pruning on every column ALP-RD encoded, regardless of the input data.
        double[] values = {0.5, -3.25, 10.0, 2.0, -1.0};

        // When
        EncodeResult result = new AlpRdEncodingEncoder().encode(DTypes.F64, values, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin().f64_value()).isEqualTo(-3.25);
        assertThat(result.statsMax().f64_value()).isEqualTo(10.0);
    }

    @Test
    void encode_f32_reportsMinMaxStats() {
        // Given — see #382 above; F32 has its own code path (encodeF32/Dictionary32)
        float[] values = {0.5f, -3.25f, 10.0f, 2.0f, -1.0f};

        // When
        EncodeResult result = new AlpRdEncodingEncoder().encode(DTypes.F32, values, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin().f32_value()).isEqualTo(-3.25f);
        assertThat(result.statsMax().f32_value()).isEqualTo(10.0f);
    }

    @Test
    void encode_f64_empty_statsAreNull() {
        // Given
        double[] values = {};

        // When
        EncodeResult result = new AlpRdEncodingEncoder().encode(DTypes.F64, values, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin()).isNull();
        assertThat(result.statsMax()).isNull();
    }

    @Test
    void encode_f32_empty_statsAreNull() {
        // Given
        float[] values = {};

        // When
        EncodeResult result = new AlpRdEncodingEncoder().encode(DTypes.F32, values, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.statsMin()).isNull();
        assertThat(result.statsMax()).isNull();
    }

    @Test
    void accepts_floatPtypesOnly() {
        // Given / When / Then — only F32/F64 are encodable; integers and non-primitives are rejected
        var encoder = new AlpRdEncodingEncoder();
        assertThat(encoder.accepts(DTypes.F32)).isTrue();
        assertThat(encoder.accepts(DTypes.F64)).isTrue();
        assertThat(encoder.accepts(DTypes.I64)).isFalse();
        assertThat(encoder.accepts(DTypes.UTF8)).isFalse();
    }

    private static Stream<Arguments> sizes() {
        // 0 → empty path; 1/5 → sub-sample; 1024/1025/3000 → past the 512 sample window + multi-chunk.
        return Stream.of(0, 1, 5, 1024, 1025, 3000).map(Arguments::of);
    }

    private static double[] randomDoubles(int n, Random rng) {
        double[] a = new double[n];
        for (int i = 0; i < n; i++) {
            double d;
            do {
                d = Double.longBitsToDouble(rng.nextLong());
            } while (!Double.isFinite(d));
            a[i] = d;
        }
        return a;
    }

    private static float[] randomFloats(int n, Random rng) {
        float[] a = new float[n];
        for (int i = 0; i < n; i++) {
            float f;
            do {
                f = Float.intBitsToFloat(rng.nextInt());
            } while (!Float.isFinite(f));
            a[i] = f;
        }
        return a;
    }
}
