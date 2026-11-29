package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoUnaryMetadata;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UnaryEncodingDecoderTest {

    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(new UnaryEncodingDecoder());

    private final UnaryEncodingDecoder sut = new UnaryEncodingDecoder();

    /// Value `v` is `v` set bits closed by one unset bit, LSB first: `{0, 3, 1}` is bits
    /// `0 1110 10`, so a run of zero length and runs straddling a byte boundary are both covered.
    @ParameterizedTest
    @EnumSource(value = PType.class, names = {"U8", "U16", "U32", "U64"})
    void decode_eachWidth_readsTheRunLengths(PType ptype) {
        // Given
        long[] values = {0, 3, 1, 0, 9, 2};

        // When
        Array result = sut.decode(ctx(new DType.Primitive(ptype, false), values, 0));

        // Then
        assertThat(result.dtype()).isEqualTo(new DType.Primitive(ptype, false));
        assertThat(longs(result, ptype)).isEqualTo(values);
    }

    /// Rust keeps a bit offset below 8 when an array is sliced: the bits start inside the first byte.
    @Test
    void decode_bitOffset_skipsTheLeadingBits() {
        // Given
        long[] values = {2, 0, 5};

        // When
        Array result = sut.decode(ctx(DTypes.U64, values, 5));

        // Then
        assertThat(longs(result, PType.U64)).isEqualTo(values);
    }

    @Test
    void decode_noValues_isEmpty() {
        // Given — no values take no bits, so an empty buffer is enough

        // When
        Array result = sut.decode(ctx(DTypes.U64, new long[0], 0));

        // Then
        assertThat(result.length()).isZero();
    }

    /// Seeded random runs, offsets and widths: corners the hand-picked cases miss, such as a run
    /// ending exactly on a 64-bit word boundary.
    @ParameterizedTest
    @MethodSource("randomRuns")
    void decode_randomRuns_roundTrip(PType ptype, long[] values, int offset) {
        // Given
        DecodeContext ctx = ctx(new DType.Primitive(ptype, false), values, offset);

        // When
        Array result = sut.decode(ctx);

        // Then
        assertThat(longs(result, ptype)).isEqualTo(values);
    }

    @ParameterizedTest
    @EnumSource(value = PType.class, names = {"I8", "I16", "I32", "I64", "F32", "F64"})
    void decode_signedOrFloatDtype_isRejected(PType ptype) {
        // Given
        DecodeContext ctx = ctx(new DType.Primitive(ptype, false), new long[]{1}, 0);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("non-nullable unsigned integer");
    }

    @Test
    void decode_nullableDtype_isRejected() {
        // Given — Unary has no validity yet
        DecodeContext ctx = ctx(new DType.Primitive(PType.U32, true), new long[]{1}, 0);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("non-nullable unsigned integer");
    }

    @Test
    void decode_offsetOfEight_isRejected() {
        // Given
        DecodeContext ctx = withMetadata(DTypes.U64, new byte[]{0b0110}, 2, new ProtoUnaryMetadata(2, 8));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("below 8");
    }

    @Test
    void decode_bufferShorterThanTheBits_isRejected() {
        // Given — 2 values summing to 20 take 22 bits, one byte holds 8
        DecodeContext ctx = withMetadata(DTypes.U64, new byte[]{0}, 2, new ProtoUnaryMetadata(20, 0));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("buffer holds 1 bytes");
    }

    @Test
    void decode_lastBitSet_isRejected() {
        // Given — 1 value, 2 set bits claimed: bits 0..2 are 1,1,1, so no unset bit closes the value
        DecodeContext ctx = withMetadata(DTypes.U64, new byte[]{0b111}, 1, new ProtoUnaryMetadata(2, 0));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("unset bit");
    }

    @Test
    void decode_moreUnsetBitsThanValues_isRejected() {
        // Given — 1 value with 2 set bits claimed (3 bits), but the bits are 0,0,0: three values
        DecodeContext ctx = withMetadata(DTypes.U64, new byte[]{0}, 1, new ProtoUnaryMetadata(2, 0));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("more unset bits");
    }

    @Test
    void decode_valuePastThePType_isRejected() {
        // Given — 300 does not fit a u8; the values sum past 255, so Rust walks them
        DecodeContext ctx = ctx(DTypes.U8, new long[]{300}, 0);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("does not fit U8");
    }

    @Test
    void decode_withAChild_isRejected() {
        // Given
        ArrayNode child = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_UNARY, MemorySegment.ofArray(new ProtoUnaryMetadata(0, 0).encode()),
                new ArrayNode[]{child}, new int[]{0});
        DecodeContext ctx = new DecodeContext(node, DTypes.U64, 1, new MemorySegment[]{MemorySegment.ofArray(new byte[1])},
                REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("no children");
    }

    static Stream<Arguments> randomRuns() {
        Random random = new Random(784);
        PType[] widths = {PType.U8, PType.U16, PType.U32, PType.U64};
        return Stream.generate(() -> {
            PType ptype = widths[random.nextInt(widths.length)];
            long[] values = new long[random.nextInt(300)];
            for (int i = 0; i < values.length; i++) {
                // mostly short runs, some past a 64-bit word
                values[i] = random.nextInt(8) == 0 ? random.nextInt(130) : random.nextInt(4);
            }
            return Arguments.of(ptype, values, random.nextInt(8));
        }).limit(30);
    }

    /// The values in unary, `offset` bits into the first byte, as Rust's `unary_encode` lays them out.
    static byte[] unaryBits(long[] values, int offset) {
        long bits = Arrays.stream(values).sum() + values.length;
        byte[] buf = new byte[(int) ((offset + bits + 7) / 8)];
        long pos = offset;
        for (long v : values) {
            for (long k = 0; k < v; k++, pos++) {
                buf[(int) (pos >>> 3)] |= (byte) (1 << (pos & 7));
            }
            pos++; // the unset closing bit
        }
        return buf;
    }

    private static DecodeContext ctx(DType dtype, long[] values, int offset) {
        return withMetadata(dtype, unaryBits(values, offset), values.length,
                new ProtoUnaryMetadata(Arrays.stream(values).sum(), offset));
    }

    private static DecodeContext withMetadata(DType dtype, byte[] bits, long rows, ProtoUnaryMetadata meta) {
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_UNARY, MemorySegment.ofArray(meta.encode()),
                new ArrayNode[0], new int[]{0});
        return new DecodeContext(node, dtype, rows, new MemorySegment[]{MemorySegment.ofArray(bits)}, REGISTRY,
                Arena.ofAuto());
    }

    private static long[] longs(Array array, PType ptype) {
        MemorySegment seg = array.materialize(Arena.ofAuto());
        return PrimitiveArrays.toLongs(seg, 0, (int) array.length(), ptype, EncodingId.VORTEX_UNARY);
    }
}
