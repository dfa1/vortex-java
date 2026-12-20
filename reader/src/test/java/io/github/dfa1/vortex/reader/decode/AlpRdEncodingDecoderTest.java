package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoALPRDMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.stream.Stream;

import io.github.dfa1.vortex.core.error.VortexException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class AlpRdEncodingDecoderTest {

    private static final AlpRdEncodingDecoder SUT = new AlpRdEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(
            SUT, new PrimitiveEncodingDecoder(), new BoolEncodingDecoder());

    // ALP-RD reconstruction is `longBitsToDouble((dict[left] << rightBitWidth) | right)`.
    // With rightBitWidth=48, the dict codes are the top 16 bits of an f64 bit pattern:
    // 1.0 = 0x3FF0_0000_0000_0000 -> 0x3FF0; 2.0 = 0x4000_0000_0000_0000 -> 0x4000.
    private static final int RIGHT_BIT_WIDTH = 48;
    private static final int DICT_ONE = 0x3FF0;
    private static final int DICT_TWO = 0x4000;

    @Test
    void decode_nullLeftParts_yieldsNullRows() {
        // Given — left codes [0,1,0] with row 1 null via the left_parts validity bitmap;
        // the decoder must carry that mask onto the reconstructed doubles (#234).
        DecodeContext ctx = maskedContext(new short[]{0, 1, 0}, new long[]{0, 0, 0},
                boolBitmap(true, false, true));

        // When
        Array result = SUT.decode(ctx);

        // Then — the null row survives and valid rows decode to their dictionary doubles
        MaskedArray masked = (MaskedArray) result;
        assertThat(masked.isValid(0)).isTrue();
        assertThat(masked.isValid(1)).isFalse();
        assertThat(masked.isValid(2)).isTrue();
        DoubleArray inner = (DoubleArray) masked.inner();
        assertThat(inner.getDouble(0)).isCloseTo(1.0, within(1e-12));
        assertThat(inner.getDouble(2)).isCloseTo(1.0, within(1e-12));
    }

    @Test
    void decode_unsupportedLeftPartsPtype_throws() {
        // Given — metadata carrying left_parts_ptype=U8; the decoder must reject it loudly
        // rather than silently mis-stride over a 1-byte buffer with a 2-byte stride (#249).
        byte[] meta = new ProtoALPRDMetadata(RIGHT_BIT_WIDTH, 2,
                List.of(DICT_ONE, DICT_TWO), ProtoPType.U8, null).encode();
        ArrayNode leftNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode rightNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ALPRD, MemorySegment.ofArray(meta),
                new ArrayNode[]{leftNode, rightNode}, new int[0]);
        MemorySegment[] segs = {leShorts(new short[]{0}), leLongs(new long[]{0})};
        DecodeContext ctx = new DecodeContext(node, DTypes.F64, 1, segs, REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> SUT.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("left_parts_ptype");
    }

    @Test
    void decode_allValidLeftParts_yieldsPlainArray() {
        // Given — a non-nullable left_parts child (no validity): no-regression path must NOT mask
        DecodeContext ctx = plainContext(new short[]{0, 1, 0}, new long[]{0, 0, 0});

        // When
        Array result = SUT.decode(ctx);

        // Then — a bare DoubleArray, and every row decodes through the dictionary
        assertThat(result).isInstanceOf(DoubleArray.class).isNotInstanceOf(MaskedArray.class);
        DoubleArray inner = (DoubleArray) result;
        assertThat(inner.getDouble(0)).isCloseTo(1.0, within(1e-12));
        assertThat(inner.getDouble(1)).isCloseTo(2.0, within(1e-12));
        assertThat(inner.getDouble(2)).isCloseTo(1.0, within(1e-12));
    }

    /// Metadata is untrusted: each case is one of Rust 0.97's `ALPRD` deserialize/validate checks.
    /// `dict_len` past the stored entries escaped as an `IndexOutOfBoundsException` (a Jazzer
    /// finding); the others decoded to garbage or failed later.
    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidMetadata")
    void decode_invalidMetadata_throws(String name, int rightBitWidth, int dictLen, List<Integer> dict,
            String message) {
        // Given
        byte[] meta = new ProtoALPRDMetadata(rightBitWidth, dictLen, dict, ProtoPType.U16, null).encode();
        DecodeContext ctx = context(MemorySegment.ofArray(meta), new short[]{0}, null);

        // When / Then
        assertThatThrownBy(() -> SUT.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining(message);
    }

    static Stream<Arguments> invalidMetadata() {
        return Stream.of(
                Arguments.of("dict_len past the stored entries", RIGHT_BIT_WIDTH, 3, List.of(DICT_ONE, DICT_TWO),
                        "dictionary length 3 exceeds the 2 stored entries"),
                Arguments.of("more than MAX_DICT_SIZE entries", RIGHT_BIT_WIDTH, 9, List.of(0, 1, 2, 3, 4, 5, 6, 7, 8),
                        "more than MAX_DICT_SIZE (8)"),
                Arguments.of("right_bit_width at the float width", 64, 2, List.of(DICT_ONE, DICT_TWO),
                        "right_bit_width 64 must be below the 64-bit float width"),
                Arguments.of("left part wider than 16 bits", 40, 2, List.of(DICT_ONE, DICT_TWO),
                        "leaves more than 16 bits"),
                Arguments.of("entry wider than the left part", 50, 2, List.of(DICT_ONE, DICT_TWO),
                        "entry 16384 does not fit in the 14-bit left part"));
    }

    /// A patch count past the rows: with one-element (broadcast) patch children nothing else bounds
    /// it, and a u64 count of 2^31 or more sized the left-values table negative
    /// (`NegativeArraySizeException`). Rust's Patches::new refuses more patches than rows.
    @ParameterizedTest
    @ValueSource(longs = {2L, 3_000_000_000L})
    void decode_morePatchesThanRows_throws(long numPatches) {
        // Given — one row, patch indices and values one element each
        ProtoPatchesMetadata patches = new ProtoPatchesMetadata(numPatches, 0L, ProtoPType.U16, null, null, null);
        byte[] meta = new ProtoALPRDMetadata(RIGHT_BIT_WIDTH, 2, List.of(DICT_ONE, DICT_TWO), ProtoPType.U16,
                patches).encode();
        ArrayNode[] children = {
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0})};
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ALPRD, MemorySegment.ofArray(meta), children, new int[0]);
        MemorySegment[] segs = {leShorts((short) 0), leLongs(0L)};
        DecodeContext ctx = new DecodeContext(node, DTypes.F64, 1, segs, REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> SUT.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("patches for 1 rows");
    }

    @Test
    void decode_validCodeOutsideDictionary_throws() {
        // Given — row 1's code 2 indexes past the 2-entry dictionary (a Jazzer finding: it escaped
        // as ArrayIndexOutOfBoundsException on the row's read)
        DecodeContext ctx = context(metaSegment(), new short[]{0, 2, 1}, null);

        // When / Then
        assertThatThrownBy(() -> SUT.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("code 2 out of range for a values pool of 2 element(s)");
    }

    @Test
    void decode_nullRowCodeOutsideDictionary_decodes() {
        // Given — the out-of-range code sits in a null row, which Rust zeroes rather than checks
        DecodeContext ctx = context(metaSegment(), new short[]{1, 7, 0}, boolBitmap(true, false, true));

        // When
        MaskedArray result = (MaskedArray) SUT.decode(ctx);

        // Then — every row reads, including the null one, and the valid rows keep their values
        DoubleArray inner = (DoubleArray) result.inner();
        assertThat(result.isValid(1)).isFalse();
        assertThat(new double[]{inner.getDouble(0), inner.getDouble(1), inner.getDouble(2)})
                .containsExactly(2.0, 1.0, 1.0);
    }

    private static DecodeContext context(MemorySegment meta, short[] leftCodes, MemorySegment validity) {
        // buffers: 0 = left u16 codes, 1 = right u64 payloads (all zero), 2 = validity bitmap
        ArrayNode[] leftChildren = validity == null ? new ArrayNode[0]
                : new ArrayNode[]{new ArrayNode(EncodingId.VORTEX_BOOL, null, new ArrayNode[0], new int[]{2})};
        ArrayNode leftNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, leftChildren, new int[]{0});
        ArrayNode rightNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ALPRD, meta, new ArrayNode[]{leftNode, rightNode},
                new int[0]);
        MemorySegment rights = leLongs(new long[leftCodes.length]);
        MemorySegment[] segs = validity == null ? new MemorySegment[]{leShorts(leftCodes), rights}
                : new MemorySegment[]{leShorts(leftCodes), rights, validity};
        return new DecodeContext(node, DTypes.F64, leftCodes.length, segs, REGISTRY, Arena.ofAuto());
    }

    private static DecodeContext maskedContext(short[] leftCodes, long[] rightBits, MemorySegment validity) {
        // buffers: 0 = left u16 codes, 1 = right u64 payloads, 2 = validity bitmap
        ArrayNode validityNode = new ArrayNode(EncodingId.VORTEX_BOOL, null, new ArrayNode[0], new int[]{2});
        ArrayNode leftNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null,
                new ArrayNode[]{validityNode}, new int[]{0});
        ArrayNode rightNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ALPRD, metaSegment(),
                new ArrayNode[]{leftNode, rightNode}, new int[0]);
        MemorySegment[] segs = {leShorts(leftCodes), leLongs(rightBits), validity};
        return new DecodeContext(node, DTypes.F64, leftCodes.length, segs, REGISTRY, Arena.ofAuto());
    }

    private static DecodeContext plainContext(short[] leftCodes, long[] rightBits) {
        // buffers: 0 = left u16 codes, 1 = right u64 payloads (no validity child)
        ArrayNode leftNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode rightNode = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ALPRD, metaSegment(),
                new ArrayNode[]{leftNode, rightNode}, new int[0]);
        MemorySegment[] segs = {leShorts(leftCodes), leLongs(rightBits)};
        return new DecodeContext(node, DTypes.F64, leftCodes.length, segs, REGISTRY, Arena.ofAuto());
    }

    private static MemorySegment metaSegment() {
        byte[] meta = new ProtoALPRDMetadata(RIGHT_BIT_WIDTH, 2,
                List.of(DICT_ONE, DICT_TWO), ProtoPType.U16, null).encode();
        return MemorySegment.ofArray(meta);
    }

    private static MemorySegment leShorts(short... vs) {
        byte[] b = new byte[vs.length * 2];
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        for (short v : vs) {
            bb.putShort(v);
        }
        return MemorySegment.ofArray(b);
    }

    private static MemorySegment leLongs(long... vs) {
        byte[] b = new byte[vs.length * 8];
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        for (long v : vs) {
            bb.putLong(v);
        }
        return MemorySegment.ofArray(b);
    }

    private static MemorySegment boolBitmap(boolean... valid) {
        byte[] bytes = new byte[(valid.length + 7) / 8];
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                bytes[i >>> 3] |= (byte) (1 << (i & 7));
            }
        }
        return MemorySegment.ofArray(bytes);
    }
}
