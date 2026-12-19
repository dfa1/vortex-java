package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoBitPackedMetadata;
import io.github.dfa1.vortex.core.testing.TestSegments;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZigZagEncodingDecoderTest {

    private static final ZigZagEncodingDecoder SUT = new ZigZagEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(
            SUT, new PrimitiveEncodingDecoder(), new BoolEncodingDecoder());

    // --- zigzag encode helpers (mirror of the decoder's (u >>> 1) ^ -(u & 1)) ---

    private static MemorySegment encodedBytes(byte... signed) {
        MemorySegment seg = Arena.ofAuto().allocate(signed.length);
        for (int i = 0; i < signed.length; i++) {
            seg.set(ValueLayout.JAVA_BYTE, i, (byte) ((signed[i] << 1) ^ (signed[i] >> 7)));
        }
        return seg;
    }

    private static MemorySegment encodedShorts(short... signed) {
        short[] u = new short[signed.length];
        for (int i = 0; i < signed.length; i++) {
            u[i] = (short) ((signed[i] << 1) ^ (signed[i] >> 15));
        }
        return TestSegments.leShorts(u);
    }

    private static MemorySegment encodedInts(int... signed) {
        int[] u = new int[signed.length];
        for (int i = 0; i < signed.length; i++) {
            u[i] = (signed[i] << 1) ^ (signed[i] >> 31);
        }
        return TestSegments.leInts(u);
    }

    private static MemorySegment encodedLongs(long... signed) {
        long[] u = new long[signed.length];
        for (int i = 0; i < signed.length; i++) {
            u[i] = (signed[i] << 1) ^ (signed[i] >> 63);
        }
        return TestSegments.leLongs(u);
    }

    private static Array decode(PType ptype, long n, MemorySegment encoded) {
        DType dtype = new DType.Primitive(ptype, false);
        ArrayNode child = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ZIGZAG, null, new ArrayNode[]{child}, new int[]{});
        DecodeContext ctx = new DecodeContext(node, dtype, n, new MemorySegment[]{encoded}, REGISTRY, Arena.ofAuto());
        return SUT.decode(ctx);
    }

    @Test
    void encodingId_isZigzag() {
        // Given / When / Then
        assertThat(SUT.encodingId()).isEqualTo(EncodingId.VORTEX_ZIGZAG);
    }

    @Test
    void decode_i8_roundTrip() {
        // Given
        byte[] signed = {0, -1, 1, Byte.MIN_VALUE, Byte.MAX_VALUE, -42};

        // When
        Array result = decode(PType.I8, signed.length, encodedBytes(signed));

        // Then
        assertThat(result).isInstanceOf(ByteArray.class);
        ByteArray bytes = (ByteArray) result;
        for (int i = 0; i < signed.length; i++) {
            assertThat(bytes.getByte(i)).as("index %d", i).isEqualTo(signed[i]);
        }
    }

    @Test
    void decode_i16_roundTrip() {
        // Given
        short[] signed = {0, -1, 1, Short.MIN_VALUE, Short.MAX_VALUE, -1000};

        // When
        Array result = decode(PType.I16, signed.length, encodedShorts(signed));

        // Then
        assertThat(result).isInstanceOf(ShortArray.class);
        ShortArray shorts = (ShortArray) result;
        for (int i = 0; i < signed.length; i++) {
            assertThat(shorts.getShort(i)).as("index %d", i).isEqualTo(signed[i]);
        }
    }

    @Test
    void decode_i32_roundTrip() {
        // Given
        int[] signed = {0, -1, 1, Integer.MIN_VALUE, Integer.MAX_VALUE, -123456};

        // When
        Array result = decode(PType.I32, signed.length, encodedInts(signed));

        // Then
        assertThat(result).isInstanceOf(IntArray.class);
        IntArray ints = (IntArray) result;
        for (int i = 0; i < signed.length; i++) {
            assertThat(ints.getInt(i)).as("index %d", i).isEqualTo(signed[i]);
        }
    }

    @Test
    void decode_i64_roundTrip() {
        // Given
        long[] signed = {0, -1, 1, Long.MIN_VALUE, Long.MAX_VALUE, -9_000_000_000L};

        // When
        Array result = decode(PType.I64, signed.length, encodedLongs(signed));

        // Then
        assertThat(result).isInstanceOf(LongArray.class);
        LongArray longs = (LongArray) result;
        for (int i = 0; i < signed.length; i++) {
            assertThat(longs.getLong(i)).as("index %d", i).isEqualTo(signed[i]);
        }
    }

    // --- broadcast path: child holds a single encoded value, rowCount > 1 ---

    @Test
    void decode_i8_broadcastsSingleValue() {
        // Given a one-element child segment but four logical rows
        long n = 4;

        // When
        Array result = decode(PType.I8, n, encodedBytes((byte) -42));

        // Then every row decodes to the lone value (zip-bomb-safe constant)
        ByteArray bytes = (ByteArray) result;
        for (long i = 0; i < n; i++) {
            assertThat(bytes.getByte(i)).as("index %d", i).isEqualTo((byte) -42);
        }
    }

    @Test
    void decode_i16_broadcastsSingleValue() {
        // Given
        long n = 3;

        // When
        Array result = decode(PType.I16, n, encodedShorts((short) -1000));

        // Then
        ShortArray shorts = (ShortArray) result;
        for (long i = 0; i < n; i++) {
            assertThat(shorts.getShort(i)).as("index %d", i).isEqualTo((short) -1000);
        }
    }

    @Test
    void decode_i32_broadcastsSingleValue() {
        // Given
        long n = 3;

        // When
        Array result = decode(PType.I32, n, encodedInts(-123456));

        // Then
        IntArray ints = (IntArray) result;
        for (long i = 0; i < n; i++) {
            assertThat(ints.getInt(i)).as("index %d", i).isEqualTo(-123456);
        }
    }

    @Test
    void decode_i64_broadcastsSingleValue() {
        // Given
        long n = 3;

        // When
        Array result = decode(PType.I64, n, encodedLongs(-9_000_000_000L));

        // Then
        LongArray longs = (LongArray) result;
        for (long i = 0; i < n; i++) {
            assertThat(longs.getLong(i)).as("index %d", i).isEqualTo(-9_000_000_000L);
        }
    }

    @Test
    void decode_nonPrimitiveDtype_throws() {
        // Given a non-primitive logical type on the context
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ZIGZAG, null, new ArrayNode[0], new int[]{});
        DecodeContext ctx = new DecodeContext(node, DTypes.BOOL, 1,
                new MemorySegment[0], REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> SUT.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("expected primitive dtype");
    }

    /// A bit-packed child unpacks into a buffer this decode allocated, so ZigZag decodes into it
    /// as Rust does (`try_into_buffer_mut`) and hands back a flat array over that buffer.
    @Nested
    class BitpackedChildDecodesInPlace {

        private static final ReadRegistry IN_PLACE_REGISTRY = TestRegistry.ofDecoders(
                SUT, new BitpackedEncodingDecoder());
        private static final int ROWS = 1500;

        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"I8", "I16", "I32", "I64"})
        void decodesEveryWidthIntoTheUnpackedBuffer(PType signed) {
            // Given signed values over the whole width, zigzag-encoded and bit-packed at full width
            int bits = signed.bits();
            Random random = new Random(bits);
            long[] expected = new long[ROWS];
            long[] zigzag = new long[ROWS];
            for (int i = 0; i < ROWS; i++) {
                long v = random.nextLong() << (64 - bits) >> (64 - bits);
                expected[i] = v;
                zigzag[i] = ((v << 1) ^ (v >> 63)) & (bits == 64 ? -1L : (1L << bits) - 1);
            }
            ArrayNode bitpacked = new ArrayNode(EncodingId.FASTLANES_BITPACKED,
                    MemorySegment.ofArray(new ProtoBitPackedMetadata(bits, 0, null).encode()),
                    new ArrayNode[0], new int[]{0});
            ArrayNode node = new ArrayNode(EncodingId.VORTEX_ZIGZAG, null, new ArrayNode[]{bitpacked}, new int[0]);
            DecodeContext ctx = new DecodeContext(node, new DType.Primitive(signed, false), ROWS,
                    new MemorySegment[]{FastLanesTestPacker.pack(zigzag, bits, bits)}, IN_PLACE_REGISTRY,
                    Arena.ofAuto());

            // When
            Array result = SUT.decode(ctx);

            // Then
            assertThat(result.segmentIfPresent()).isPresent();
            long[] actual = new long[ROWS];
            for (int i = 0; i < ROWS; i++) {
                actual[i] = switch (result) {
                    case ByteArray b -> b.getByte(i);
                    case ShortArray sh -> sh.getShort(i);
                    case IntArray in -> in.getInt(i);
                    case LongArray l -> l.getLong(i);
                    default -> throw new AssertionError(result);
                };
            }
            assertThat(actual).isEqualTo(expected);
        }
    }

    /// A zigzag array's validity IS its encoded child's (`ValidityChild<ZigZag>`, #210): when the
    /// encoded primitive child is nullable it arrives as a [MaskedArray], and that mask must ride
    /// through to the decoded result rather than being flattened to a raw segment.
    @Nested
    class MaskedChildPropagation {

        @Test
        void maskedEncodedChild_propagatesNullsAndDecodesValues() {
            // Given — encoded I32 child [5,-3,7] with a validity child marking row 1 null
            MemorySegment encoded = encodedInts(5, -3, 7);
            MemorySegment validity = boolBitmap(true, false, true);

            // When
            Array result = decodeMasked(PType.I32, 3, encoded, validity);

            // Then — nulls survive and valid rows decode correctly
            MaskedArray masked = (MaskedArray) result;
            assertThat(masked.isValid(0)).isTrue();
            assertThat(masked.isValid(1)).isFalse();
            assertThat(masked.isValid(2)).isTrue();
            IntArray inner = (IntArray) masked.inner();
            assertThat(inner.getInt(0)).isEqualTo(5);
            assertThat(inner.getInt(1)).isEqualTo(-3);
            assertThat(inner.getInt(2)).isEqualTo(7);
        }

        @Test
        void plainEncodedChild_returnsPlainArray() {
            // Given — a non-nullable encoded child (no validity): the no-regression path must NOT
            // wrap the result in a MaskedArray.
            Array result = decode(PType.I32, 3, encodedInts(5, -3, 7));

            // Then
            assertThat(result).isInstanceOf(IntArray.class).isNotInstanceOf(MaskedArray.class);
        }

        private Array decodeMasked(PType signed, long n, MemorySegment encoded, MemorySegment validity) {
            DType dtype = new DType.Primitive(signed, true);
            ArrayNode validityNode = new ArrayNode(EncodingId.VORTEX_BOOL, null, new ArrayNode[0], new int[]{1});
            ArrayNode child = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null,
                    new ArrayNode[]{validityNode}, new int[]{0});
            ArrayNode node = new ArrayNode(EncodingId.VORTEX_ZIGZAG, null, new ArrayNode[]{child}, new int[]{});
            DecodeContext ctx = new DecodeContext(node, dtype, n,
                    new MemorySegment[]{encoded, validity}, REGISTRY, Arena.ofAuto());
            return SUT.decode(ctx);
        }

        private MemorySegment boolBitmap(boolean... valid) {
            byte[] bytes = new byte[(valid.length + 7) / 8];
            for (int i = 0; i < valid.length; i++) {
                if (valid[i]) {
                    bytes[i >>> 3] |= (byte) (1 << (i & 7));
                }
            }
            return MemorySegment.ofArray(bytes);
        }
    }
}
