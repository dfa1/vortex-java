package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoEliasFanoMetadata;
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

class EliasFanoEncodingDecoderTest {

    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(
            new EliasFanoEncodingDecoder(), new UnaryEncodingDecoder(), new PrimitiveEncodingDecoder());

    private final EliasFanoEncodingDecoder sut = new EliasFanoEncodingDecoder();

    /// Sorted values with duplicates, a gap that leaves empty buckets, and the maximum last.
    @ParameterizedTest
    @EnumSource(value = PType.class, names = {"U8", "U16", "U32", "U64"})
    void decode_eachWidth_rebuildsTheSortedValues(PType ptype) {
        // Given
        long[] values = {0, 0, 3, 7, 7, 8, 40, 41, 100, 127};
        Split split = Split.of(values);

        // When
        Array result = sut.decode(ctx(new DType.Primitive(ptype, false), split, false));

        // Then
        assertThat(result.dtype()).isEqualTo(new DType.Primitive(ptype, false));
        assertThat(longs(result, ptype)).isEqualTo(values);
    }

    /// Rust's `EliasFanoScheme` writes the bucket counts as `vortex.unary`: both decoders together.
    @Test
    void decode_unaryUpperChild_rebuildsTheSortedValues() {
        // Given
        long[] values = {5, 9, 9, 200, 1_000, 1_001, 65_535};
        Split split = Split.of(values);

        // When
        Array result = sut.decode(ctx(DTypes.U32, split, true));

        // Then
        assertThat(longs(result, PType.U32)).isEqualTo(values);
    }

    /// The top bit set: an unsigned u64 past `Long.MAX_VALUE` must come back bit for bit.
    @Test
    void decode_u64PastLongMax_rebuildsTheBits() {
        // Given
        long[] values = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -2L, -1L};
        // with lower_bits 62 the two high bits make 4 buckets
        Split split = Split.withLowerBits(values, 62);

        // When
        Array result = sut.decode(ctx(DTypes.U64, split, false));

        // Then
        assertThat(longs(result, PType.U64)).isEqualTo(values);
    }

    @ParameterizedTest
    @MethodSource("randomSorted")
    void decode_randomSortedValues_roundTrip(PType ptype, long[] values) {
        // Given
        DecodeContext ctx = ctx(new DType.Primitive(ptype, false), Split.of(values), true);

        // When
        Array result = sut.decode(ctx);

        // Then
        assertThat(longs(result, ptype)).isEqualTo(values);
    }

    @Test
    void decode_signedDtype_isRejected() {
        // Given
        DecodeContext ctx = ctx(DTypes.I32, Split.of(new long[]{1, 2}), false);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("non-nullable unsigned integer");
    }

    @Test
    void decode_lowerBitsAtTheBitWidth_isRejected() {
        // Given — a u8 array cannot keep all 8 bits low
        DecodeContext ctx = ctx(DTypes.U8, new Split(8, new long[]{1}, new long[]{3}), false);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("lower_bits must be below the bit width of U8");
    }

    @Test
    void decode_moreBucketsThanTheHighBitsAllow_isRejected() {
        // Given — u8 with 6 low bits leaves 2 high bits: at most 4 buckets, 5 claimed
        DecodeContext ctx = ctx(DTypes.U8, new Split(6, new long[]{1, 0, 0, 0, 0}, new long[]{3}), false);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("at most 2^2 buckets");
    }

    @Test
    void decode_countsSummingPastTheRows_isRejected() {
        // Given — 2 rows, counts claim 3
        DecodeContext ctx = ctx(DTypes.U32, new Split(0, new long[]{2, 1}, new long[]{0, 0}), false);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("sum past");
    }

    @Test
    void decode_countsSummingShortOfTheRows_isRejected() {
        // Given — 3 rows, counts claim 2
        DecodeContext ctx = ctx(DTypes.U32, new Split(0, new long[]{1, 1}, new long[]{0, 0, 0}), false);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("sum to 2");
    }

    @Test
    void decode_lowPartPastLowerBits_isRejected() {
        // Given — lower_bits 2, but a low part of 4 needs 3 bits
        DecodeContext ctx = ctx(DTypes.U32, new Split(2, new long[]{2}, new long[]{1, 4}), false);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("low bits must fit");
    }

    @Test
    void decode_oneChild_isRejected() {
        // Given
        ArrayNode upper = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ELIAS_FANO,
                MemorySegment.ofArray(new ProtoEliasFanoMetadata(0, 1).encode()), new ArrayNode[]{upper}, new int[0]);
        DecodeContext ctx = new DecodeContext(node, DTypes.U64, 1, new MemorySegment[]{u64s(new long[]{1})},
                REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("two children");
    }

    static Stream<Arguments> randomSorted() {
        Random random = new Random(1784);
        PType[] widths = {PType.U8, PType.U16, PType.U32, PType.U64};
        return Stream.generate(() -> {
            PType ptype = widths[random.nextInt(widths.length)];
            long max = ptype == PType.U64 ? Long.MAX_VALUE : (1L << (ptype.byteSize() * 8)) - 1;
            long[] values = new long[1 + random.nextInt(400)];
            for (int i = 0; i < values.length; i++) {
                values[i] = Math.floorMod(random.nextLong(), max);
            }
            Arrays.sort(values);
            return Arguments.of(ptype, values);
        }).limit(30);
    }

    /// An Elias-Fano split: `lowerBits`, the count per bucket, and each value's low part.
    record Split(int lowerBits, long[] counts, long[] lows) {

        /// Rust's `elias_fano_encode`: `lower_bits = floor(log2(max / len))`, 0 when that is 0.
        static Split of(long[] sorted) {
            long max = sorted.length == 0 ? 0 : sorted[sorted.length - 1];
            long quotient = Long.divideUnsigned(max, Math.max(sorted.length, 1));
            int lowerBits = quotient == 0 ? 0 : 63 - Long.numberOfLeadingZeros(quotient);
            return withLowerBits(sorted, lowerBits);
        }

        static Split withLowerBits(long[] sorted, int lowerBits) {
            long max = sorted.length == 0 ? 0 : sorted[sorted.length - 1];
            long[] counts = new long[(int) (max >>> lowerBits) + 1];
            long[] lows = new long[sorted.length];
            long mask = lowerBits == 0 ? 0 : -1L >>> (64 - lowerBits);
            for (int i = 0; i < sorted.length; i++) {
                counts[(int) (sorted[i] >>> lowerBits)]++;
                lows[i] = sorted[i] & mask;
            }
            return new Split(lowerBits, counts, lows);
        }
    }

    /// An Elias-Fano node over a primitive (or, with `unaryUpper`, a `vortex.unary`) count child and
    /// a primitive low child at the array's dtype.
    private static DecodeContext ctx(DType.Primitive dtype, Split split, boolean unaryUpper) {
        ArrayNode upper;
        MemorySegment upperBuffer;
        if (unaryUpper) {
            upper = new ArrayNode(EncodingId.VORTEX_UNARY,
                    MemorySegment.ofArray(new ProtoUnaryMetadata(Arrays.stream(split.counts()).sum(), 0).encode()),
                    new ArrayNode[0], new int[]{0});
            upperBuffer = MemorySegment.ofArray(UnaryEncodingDecoderTest.unaryBits(split.counts(), 0));
        } else {
            upper = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
            upperBuffer = u64s(split.counts());
        }
        ArrayNode lower = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ELIAS_FANO,
                MemorySegment.ofArray(new ProtoEliasFanoMetadata(split.lowerBits(), split.counts().length).encode()),
                new ArrayNode[]{upper, lower}, new int[0]);
        MemorySegment lowerBuffer = PrimitiveArrays.fromLongs(split.lows(), dtype.ptype(), Arena.ofAuto());
        return new DecodeContext(node, dtype, split.lows().length, new MemorySegment[]{upperBuffer, lowerBuffer},
                REGISTRY, Arena.ofAuto());
    }

    private static MemorySegment u64s(long[] values) {
        return PrimitiveArrays.fromLongs(values, PType.U64, Arena.ofAuto());
    }

    private static long[] longs(Array array, PType ptype) {
        MemorySegment seg = array.materialize(Arena.ofAuto());
        return PrimitiveArrays.toLongs(seg, 0, (int) array.length(), ptype, EncodingId.VORTEX_ELIAS_FANO);
    }
}
