package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoOnPairMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.testing.TestSegments;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OnPairEncodingDecoderTest {

    private static final OnPairEncodingDecoder SUT = new OnPairEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(SUT, new PrimitiveEncodingDecoder());

    // Tokens "ab", "c", "de": multi-byte tokens make a wrong offset or length visible in the output.
    private static final String DICT = "abcde";
    private static final int[] DICT_OFFSETS = {0, 2, 3, 5};

    @Test
    void decode_concatenatesTokensPerRow_includingEmptyRow() {
        // Given — "abc" = [ab, c], "" = no codes, "deab" = [de, ab]

        // When
        Array result = decode(DICT_OFFSETS, new short[]{0, 1, 2, 0}, new int[]{0, 2, 2, 4}, new int[]{3, 0, 4});

        // Then
        assertThat(strings((VarBinArray) result)).containsExactly("abc", "", "deab");
    }

    @Test
    void decode_slicedCodesWindow_skipsCodesBeforeFirstBoundary() {
        // Given — Rust's slice keeps the whole codes child and only narrows codes_offsets, so the
        // first boundary is non-zero; decoding from code 0 would emit "abc" instead of "deab".

        // When
        Array result = decode(DICT_OFFSETS, new short[]{0, 1, 2, 0}, new int[]{2, 4}, new int[]{4});

        // Then
        assertThat(strings((VarBinArray) result)).containsExactly("deab");
    }

    @Test
    void decode_codeOutOfDictionaryRange_throws() {
        // Given — code 3 with only 3 tokens (0..2)

        // When / Then
        assertThatThrownBy(() -> decode(DICT_OFFSETS, new short[]{3}, new int[]{0, 1}, new int[]{1}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("out of range");
    }

    @Test
    void decode_signedCodes_decodeAsTheirValues() {
        // Given — i16 codes, as Rust accepts any integer codes type

        // When
        Array result = decode(DICT_OFFSETS, TestSegments.leShorts((short) 0, (short) 1, (short) 2, (short) 0),
                ProtoPType.I16, 4, new int[]{0, 2, 2, 4}, new int[]{3, 0, 4});

        // Then
        assertThat(strings((VarBinArray) result)).containsExactly("abc", "", "deab");
    }

    @Test
    void decode_negativeSignedCode_throwsVortexException() {
        // Given — an i16 code of -1, which reads as 65535 unsigned

        // When / Then
        assertThatThrownBy(() -> decode(DICT_OFFSETS, TestSegments.leShorts((short) -1), ProtoPType.I16, 1,
                new int[]{0, 1}, new int[]{1}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("out of range");
    }

    @ParameterizedTest(name = "window of {0} code(s)")
    @ValueSource(ints = {0, 1})
    void decode_floatCodes_throwVortexException(int windowCodes) {
        // Given — f32 codes, which Rust refuses as not an integer type, even over an empty window

        // When / Then
        assertThatThrownBy(() -> decode(DICT_OFFSETS, TestSegments.leFloats(0f), ProtoPType.F32, 1,
                new int[]{0, windowCodes}, new int[]{windowCodes == 0 ? 0 : 2}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("integer");
    }

    @Test
    void decode_codePastU16_decodesAsRustDoes() {
        // Given — 65,537 one-byte tokens, the last a 'q' that code 65,536 names: vortex-jni decodes it
        // (OnPairInteropIntegrationTest), so a dictionary past 2^16 tokens is read, not refused
        byte[] dict = new byte[65_537];
        dict[65_536] = 'q';
        int[] offsets = IntStream.rangeClosed(0, 65_537).toArray();

        // When
        Array result = decode(dict, offsets, TestSegments.leInts(65_536), ProtoPType.U32, 1,
                new int[]{0, 1}, new int[]{1});

        // Then
        assertThat(strings((VarBinArray) result)).containsExactly("q");
    }

    @Test
    void decode_lastU16Code_stillDecodes() {
        // Given — the same dictionary, its last token a 'z' that code 65,535 names
        byte[] dict = new byte[65_537];
        dict[65_535] = 'z';
        int[] offsets = IntStream.rangeClosed(0, 65_537).toArray();

        // When
        Array result = decode(dict, offsets, TestSegments.leInts(65_535), ProtoPType.U32, 1,
                new int[]{0, 1}, new int[]{1});

        // Then
        assertThat(strings((VarBinArray) result)).containsExactly("z");
    }

    @ParameterizedTest(name = "{0} tokens")
    @ValueSource(ints = {65_536, 65_537})
    void decode_everyCodeOfALargeDictionary_tableOrDirectPathAgree(int tokens) {
        // Given — one row of the codes 0..tokens-1 over one-byte tokens: 65,536 tokens (the largest
        // table) take the unpacked table, 65,537 copy straight from the dictionary
        byte[] dict = new byte[tokens];
        for (int t = 0; t < dict.length; t++) {
            dict[t] = (byte) (t * 31 + 7);
        }
        int[] offsets = IntStream.rangeClosed(0, tokens).toArray();
        int[] codes = IntStream.range(0, tokens).toArray();

        // When
        Array result = decode(dict, offsets, TestSegments.leInts(codes), ProtoPType.U32, codes.length,
                new int[]{0, codes.length}, new int[]{codes.length});

        // Then
        assertThat(((VarBinArray) result).getBytes(0)).isEqualTo(dict);
    }

    @Test
    void decode_fewerCodesThanTokens_copiesStraightFromTheDictionaryAndAgrees() {
        // Given — 3 tokens: a 2-code window takes the direct path, the same rows twice over (4 codes)
        // the unpacked-table path
        short[] codes = {0, 1, 0, 1};

        // When
        Array few = decode(DICT_OFFSETS, codes, new int[]{0, 2}, new int[]{3});
        Array many = decode(DICT_OFFSETS, codes, new int[]{0, 2, 4}, new int[]{3, 3});

        // Then
        assertThat(strings((VarBinArray) few)).containsExactly("abc");
        assertThat(strings((VarBinArray) many)).containsExactly("abc", "abc");
    }

    @Test
    void decode_fewerCodesThanTokens_tokenPastTheLengths_throws() {
        // Given — one code of a 2-byte token where the row claims 1 byte, on the direct path

        // When / Then
        assertThatThrownBy(() -> decode(DICT_OFFSETS, new short[]{0}, new int[]{0, 1}, new int[]{1}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("uncompressed_lengths");
    }

    @Test
    void decode_lengthsDisagreeWithCodes_throws() {
        // Given — codes decode to 2 bytes but the row claims 5

        // When / Then
        assertThatThrownBy(() -> decode(DICT_OFFSETS, new short[]{0}, new int[]{0, 1}, new int[]{5}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("uncompressed_lengths");
    }

    @Test
    void decode_outputLongerThanMaxToken_overCopyBatchAndExactTailAgree() {
        // Given one 20-byte row ("abde" x 5): the first tokens take the 16-byte over-copy batch and
        // the rest the exact tail; an over-copy that advanced by 16 instead of the token length, or
        // a tail that over-stored, would garble the result
        short[] codes = {0, 2, 0, 2, 0, 2, 0, 2, 0, 2};

        // When
        Array result = decode(DICT_OFFSETS, codes, new int[]{0, 10}, new int[]{20});

        // Then
        assertThat(strings((VarBinArray) result)).containsExactly("abde".repeat(5));
    }

    @Test
    void decode_lastTokenWithoutReadPadding_throws() {
        // Given the last token starts at 10, so a 16-byte read from it needs 26 bytes; the padded
        // buffer holds 21. Rust rejects this (CompactDictionary::validate_safety), and the
        // over-copy would read past the buffer
        int[] offsets = {0, 2, 10, 12};

        // When / Then
        assertThatThrownBy(() -> decode(offsets, new short[]{0}, new int[]{0, 1}, new int[]{2}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("read padding");
    }

    @Test
    void decode_tokenLongerThanMaxTokenSize_throws() {
        // Given token 2 spans 3..20, 17 bytes: the 16-byte over-copy would silently truncate it
        int[] offsets = {0, 2, 3, 20};

        // When / Then
        assertThatThrownBy(() -> decode(offsets, new short[]{0}, new int[]{0, 1}, new int[]{2}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("must be 1 to 16");
    }

    @Test
    void decode_emptyToken_throws() {
        // Given token 1 spans 2..2: Rust rejects empty tokens (each code emits 1 to 16 bytes)
        int[] offsets = {0, 2, 2, 5};

        // When / Then
        assertThatThrownBy(() -> decode(offsets, new short[]{0}, new int[]{0, 1}, new int[]{2}))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("must be 1 to 16");
    }

    private static Array decode(int[] dictOffsets, short[] codes, int[] codesOffsets, int[] lengths) {
        return decode(dictOffsets, TestSegments.leShorts(codes), ProtoPType.U16, codes.length, codesOffsets, lengths);
    }

    private static Array decode(int[] dictOffsets, MemorySegment codes, ProtoPType codesPtype, int codesLen,
            int[] codesOffsets, int[] lengths) {
        return decode(DICT.getBytes(StandardCharsets.UTF_8), dictOffsets, codes, codesPtype, codesLen, codesOffsets,
                lengths);
    }

    private static Array decode(byte[] dictBytes, int[] dictOffsets, MemorySegment codes, ProtoPType codesPtype,
            int codesLen, int[] codesOffsets, int[] lengths) {
        var meta = new ProtoOnPairMetadata(ProtoPType.U32, dictOffsets.length - 1, codesLen,
                ProtoPType.U32, codesPtype, ProtoPType.U32);
        MemorySegment[] segments = {
            // Read-padded past the last token start, as Rust and our writer lay the dictionary out
            MemorySegment.ofArray(Arrays.copyOf(dictBytes, dictBytes.length + 16)),
            TestSegments.leInts(dictOffsets), codes,
            TestSegments.leInts(codesOffsets), TestSegments.leInts(lengths)};
        ArrayNode[] children = new ArrayNode[4];
        for (int i = 0; i < 4; i++) {
            children[i] = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{i + 1});
        }
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ONPAIR, MemorySegment.ofArray(meta.encode()),
                children, new int[]{0});
        return SUT.decode(new DecodeContext(node, DTypes.UTF8, lengths.length, segments, REGISTRY, Arena.ofAuto()));
    }

    private static String[] strings(VarBinArray arr) {
        String[] out = new String[(int) arr.length()];
        for (int i = 0; i < out.length; i++) {
            out[i] = arr.getString(i);
        }
        return out;
    }
}
