package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.decode.ArrayNode;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.decode.DecodeContext;

import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.decode.TestRegistry;
import io.github.dfa1.vortex.reader.decode.VarBinViewEncodingDecoder;
import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class VarBinViewEncodingEncoderTest {

    private static final VarBinViewEncodingEncoder ENCODER = new VarBinViewEncodingEncoder();
    private static final VarBinViewEncodingDecoder DECODER = new VarBinViewEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(DECODER);

    @Nested
    class Encode {

        @Test
        void accepts_utf8_true() {
            // Given
            // When
            boolean result = ENCODER.accepts(DTypes.UTF8);

            // Then
            assertThat(result).isTrue();
        }

        @Test
        void accepts_binary_true() {
            // Given
            // When
            boolean result = ENCODER.accepts(DTypes.BINARY);

            // Then
            assertThat(result).isTrue();
        }

        @Test
        void encode_noRows_hasAnEmptyViewsBuffer() {
            // Given
            VarBinViewEncodingEncoder sut = new VarBinViewEncodingEncoder();

            // When
            EncodeResult result = sut.encode(DTypes.UTF8, new String[0], EncodeTestHelper.testCtx());

            // Then — Rust checks the views buffer against the row count, so an empty array has none
            assertThat(result.encodedBuffers()).hasSize(1);
            assertThat(result.encodedBuffers().getFirst().data().byteSize()).isZero();
        }

        @Test
        void accepts_primitive_false() {
            // Given
            // When
            boolean result = ENCODER.accepts(DTypes.I32);

            // Then
            assertThat(result).isFalse();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("io.github.dfa1.vortex.writer.encode.VarBinViewEncodingEncoderTest$Decode#stringArrays")
        void encode_thenDecode_roundtripsAllStrings(String name, String[] values) {
            // Given
            Arena arena = Arena.ofAuto();

            // When
            EncodeResult result = ENCODER.encode(DTypes.UTF8, values, EncodeTestHelper.testCtx());
            MemorySegment[] bufs = result.buffers().toArray(MemorySegment[]::new);
            ArrayNode node = new ArrayNode(
                    EncodingId.VORTEX_VARBINVIEW, null, new ArrayNode[0],
                    result.rootNode().bufferIndices());
            DecodeContext ctx = new DecodeContext(node, DTypes.UTF8, values.length, bufs, REGISTRY, arena);
            var decoded = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(decoded.length()).isEqualTo(values.length);
            for (int i = 0; i < values.length; i++) {
                assertThat(decoded.getString(i)).as("index %d", i).isEqualTo(values[i]);
            }
        }

        @Test
        void encode_binaryRawBytes_roundTripsByteForByte_notThroughUtf8() {
            // Given — non-UTF8 bytes (0x80 alone is not a valid UTF-8 sequence); routing this
            // through String[].getBytes(UTF_8) would corrupt it via the UTF-8 replacement
            // character. DType.Binary carries data as byte[][], not String[] (#352). One row
            // stays under the 12-byte inline threshold, one exceeds it (out-of-line data buffer),
            // and one is a null entry (values child of a masked/nullable layout).
            byte[][] data = {
                    {(byte) 0x80, (byte) 0xFF, 0x00, 0x01},
                    "this exceeds the twelve byte inline threshold".getBytes(StandardCharsets.UTF_8),
                    null
            };
            Arena arena = Arena.ofAuto();

            // When
            EncodeResult result = ENCODER.encode(DTypes.BINARY, data, EncodeTestHelper.testCtx());
            MemorySegment[] bufs = result.buffers().toArray(MemorySegment[]::new);
            ArrayNode node = new ArrayNode(
                    EncodingId.VORTEX_VARBINVIEW, null, new ArrayNode[0],
                    result.rootNode().bufferIndices());
            DecodeContext ctx = new DecodeContext(node, DTypes.BINARY, data.length, bufs, REGISTRY, arena);
            var decoded = (VarBinArray) DECODER.decode(ctx);

            // Then
            assertThat(decoded.length()).isEqualTo(data.length);
            assertThat(decoded.getBytes(0)).isEqualTo(data[0]);
            assertThat(decoded.getBytes(1)).isEqualTo(data[1]);
            assertThat(decoded.getBytes(2)).isEmpty();
        }
    }

    @Nested
    class Decode {

        static Stream<Arguments> stringArrays() {
            return Stream.of(
                    Arguments.of("empty-array", new String[0]),
                    Arguments.of("single-empty-string", new String[]{""}),
                    Arguments.of("short-strings", new String[]{"hi", "ok", "no"}),
                    Arguments.of("exactly-12-bytes", new String[]{"123456789012"}),
                    Arguments.of("just-over-12-bytes", new String[]{"1234567890123"}),
                    Arguments.of("long-strings", new String[]{"the quick brown fox jumps over the lazy dog"}),
                    Arguments.of("mixed-lengths", new String[]{"a", "hello", "this is a longer string than twelve"}),
                    Arguments.of("repeated-short", repeat("ab", 50)),
                    Arguments.of("repeated-long", repeat("this exceeds twelve bytes easily", 10)),
                    Arguments.of("all-empty", new String[]{"", "", "", ""}),
                    Arguments.of("unicode", new String[]{"héllo", "wörld", "こんにちは"})
            );
        }

        private static String[] repeat(String s, int n) {
            String[] arr = new String[n];
            java.util.Arrays.fill(arr, s);
            return arr;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("stringArrays")
        void decode_roundtrip_returnsAllStrings(String name, String[] values) {
            // Given
            Arena arena = Arena.ofAuto();
            long n = values.length;

            byte[][] bytesArr = new byte[values.length][];
            int dataBufLen = 0;
            for (int i = 0; i < values.length; i++) {
                bytesArr[i] = values[i].getBytes(StandardCharsets.UTF_8);
                if (bytesArr[i].length > 12) {
                    dataBufLen += bytesArr[i].length;
                }
            }

            MemorySegment dataBuf = arena.allocate(dataBufLen > 0 ? dataBufLen : 1);
            MemorySegment views = arena.allocate(n > 0 ? n * 16 : 1);

            int dataOffset = 0;
            for (int i = 0; i < values.length; i++) {
                byte[] b = bytesArr[i];
                long viewOff = (long) i * 16;
                views.set(VortexFormat.LE_INT, viewOff, b.length);
                if (b.length <= 12) {
                    MemorySegment.copy(MemorySegment.ofArray(b), 0, views, viewOff + 4, b.length);
                } else {
                    views.set(VortexFormat.LE_INT, viewOff + 8, 0);
                    views.set(VortexFormat.LE_INT, viewOff + 12, dataOffset);
                    MemorySegment.copy(MemorySegment.ofArray(b), 0, dataBuf, dataOffset, b.length);
                    dataOffset += b.length;
                }
            }

            int[] bufIndices;
            MemorySegment[] segBufs;
            if (dataBufLen > 0) {
                bufIndices = new int[]{0, 1};
                segBufs = new MemorySegment[]{dataBuf, views};
            } else {
                bufIndices = new int[]{0};
                segBufs = new MemorySegment[]{views};
            }

            ArrayNode node = new ArrayNode(EncodingId.VORTEX_VARBINVIEW, null,
                    new ArrayNode[0], bufIndices);

            DecodeContext ctx = new DecodeContext(node, DTypes.UTF8, n, segBufs, REGISTRY, arena);

            // When
            var result = DECODER.decode(ctx);

            // Then
            assertThat(result).isInstanceOf(VarBinArray.class);
            assertThat(result.length()).isEqualTo(n);
            VarBinArray varBinArray = (VarBinArray) result;
            for (int i = 0; i < values.length; i++) {
                String decoded = varBinArray.getString(i);
                assertThat(decoded).as("index %d", i).isEqualTo(values[i]);
            }
        }
    }

    /// Out-of-line rows fill data buffers up to a cap (`Integer.MAX_VALUE` by default, Rust's
    /// `MAX_BUFFER_LEN`), so a chunk past 2 GiB still addresses every row (#633). A 26-byte cap
    /// reaches the split here.
    @Nested
    class DataBufferCap {

        private final VarBinViewEncodingEncoder sut = new VarBinViewEncodingEncoder(26);

        @Test
        void rowsPastTheCap_openANewBufferAndRoundTrip() {
            // Given — 13-byte rows (out of line), an inlined row between them: a + b fill the first
            // buffer exactly, c starts the second at offset 0
            String a = "aaaaaaaaaaaaa";
            String b = "bbbbbbbbbbbbb";
            String c = "ccccccccccccc";
            String[] values = {a, "short", b, c};

            // When
            EncodeResult result = sut.encode(DTypes.UTF8, values, EncodeTestHelper.testCtx());

            // Then — two data buffers then the views, and every row decodes
            List<MemorySegment> buffers = result.buffers();
            assertThat(buffers).hasSize(3);
            assertThat(buffers.get(0).byteSize()).isEqualTo(26);
            assertThat(buffers.get(1).byteSize()).isEqualTo(13);
            MemorySegment views = buffers.get(2);
            assertThat(views.get(VortexFormat.LE_INT, 3 * 16L + 8)).as("c's buffer index").isEqualTo(1);
            assertThat(views.get(VortexFormat.LE_INT, 3 * 16L + 12)).as("c's offset").isZero();
            assertThat(decode(result, values.length)).isEqualTo(Arrays.asList(values));
        }

        @Test
        void rowLargerThanTheCap_takesABufferOfItsOwn() {
            // Given
            String big = "x".repeat(40);
            String[] values = {"aaaaaaaaaaaaa", big};

            // When
            EncodeResult result = sut.encode(DTypes.UTF8, values, EncodeTestHelper.testCtx());

            // Then
            assertThat(result.buffers()).hasSize(3);
            assertThat(result.buffers().get(1).byteSize()).isEqualTo(40);
            assertThat(decode(result, values.length)).isEqualTo(Arrays.asList(values));
        }

        @Test
        void allInlinedOrEmpty_writesNoDataBuffer() {
            // Given
            String[] inlined = {"a", "bc", ""};

            // When
            EncodeResult inlinedResult = sut.encode(DTypes.UTF8, inlined, EncodeTestHelper.testCtx());
            EncodeResult emptyResult = sut.encode(DTypes.UTF8, new String[0], EncodeTestHelper.testCtx());

            // Then — only the views buffer
            assertThat(inlinedResult.buffers()).hasSize(1);
            assertThat(decode(inlinedResult, inlined.length)).isEqualTo(Arrays.asList(inlined));
            assertThat(emptyResult.buffers()).hasSize(1);
        }

        private static List<String> decode(EncodeResult result, int n) {
            MemorySegment[] bufs = result.buffers().toArray(MemorySegment[]::new);
            ArrayNode node = new ArrayNode(EncodingId.VORTEX_VARBINVIEW, null, new ArrayNode[0],
                    result.rootNode().bufferIndices());
            DecodeContext ctx = new DecodeContext(node, DTypes.UTF8, n, bufs, REGISTRY, Arena.ofAuto());
            VarBinArray decoded = (VarBinArray) DECODER.decode(ctx);
            List<String> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add(decoded.getString(i));
            }
            return out;
        }
    }
}
