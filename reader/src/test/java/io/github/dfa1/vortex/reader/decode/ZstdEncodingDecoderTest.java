package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoZstdFrameMetadata;
import io.github.dfa1.vortex.core.proto.ProtoZstdMetadata;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinViewArray;
import io.github.dfa1.zstd.Zstd;
import io.github.dfa1.zstd.ZstdCompressContext;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `vortex.zstd` strings decode to views over the decompressed `[len][bytes]` records (#924). The
/// interop tests cover real files; these pin the inline masking at every length a view holds
/// inline, the long views, null rows, and every malformed record shape.
class ZstdEncodingDecoderTest {

    private static final ZstdEncodingDecoder SUT = new ZstdEncodingDecoder();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(SUT, new BoolEncodingDecoder());
    private static final DType UTF8 = new DType.Utf8(false);
    private static final DType NULLABLE_UTF8 = new DType.Utf8(true);

    @Test
    void everyInlineLengthAndLongValues_decodeToTheirBytes() {
        // Given: lengths 0..12 stay inline in the view, 13 and more reference the frames; a
        // value whose record is followed by more records shows the masking past `len`
        List<String> values = new ArrayList<>();
        for (int len = 0; len <= 20; len++) {
            values.add("abcdefghijklmnopqrstu".substring(0, len));
        }
        values.add("https://example.com/a/long/path");
        values.add("x");

        // When
        Array result = SUT.decode(ctx(UTF8, values.size(), records(values), null));

        // Then
        assertThat(result).isInstanceOf(VarBinViewArray.class);
        VarBinArray strings = (VarBinArray) result;
        for (int i = 0; i < values.size(); i++) {
            assertThat(strings.getString(i)).as("row %d", i).isEqualTo(values.get(i));
            assertThat(strings.getByteLength(i)).as("row %d", i).isEqualTo(values.get(i).length());
        }
    }

    @Test
    void inlineView_isZeroPastTheValue() {
        // Given: a 3-byte value followed by another record, whose bytes a wide load would pick up
        byte[] frames = records(List.of("abc", "zzzzzzzzzzzzzzzz"));

        // When
        VarBinViewArray result = (VarBinViewArray) SUT.decode(ctx(UTF8, 2, frames, null));

        // Then: Rust compares inline views by all 16 bytes, so the tail must be zero
        MemorySegment view = result.views().asSlice(0, 16);
        assertThat(view.toArray(ValueLayout.JAVA_BYTE))
                .isEqualTo(new byte[]{3, 0, 0, 0, 'a', 'b', 'c', 0, 0, 0, 0, 0, 0, 0, 0, 0});
    }

    @Test
    void nullRows_haveNoRecordAndReadEmpty() {
        // Given: rows 0 and 2 valid, row 1 null; the frames hold the two valid rows only
        byte[] frames = records(List.of("first value here", "ok"));

        // When
        Array result = SUT.decode(ctx(NULLABLE_UTF8, 3, frames, new byte[]{0b101}));

        // Then
        MaskedArray masked = (MaskedArray) result;
        VarBinArray strings = (VarBinArray) masked.inner();
        assertThat(masked.validity().getBoolean(1)).isFalse();
        assertThat(strings.getString(0)).isEqualTo("first value here");
        assertThat(strings.getByteLength(1)).isZero();
        assertThat(strings.getString(2)).isEqualTo("ok");
    }

    @Test
    void recordPastTheBufferLimit_startsTheNextBuffer() {
        // Given: 20-byte values with a 50-byte buffer limit, so each buffer holds two records
        // (24 bytes each with its length) and every second value starts a new one
        List<String> values = List.of("aaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbb", "cccccccccccccccccccc",
                "dddddddddddddddddddd", "eeeeeeeeeeeeeeeeeeee");
        MemorySegment data = MemorySegment.ofArray(records(values));

        // When
        VarBinViewArray result = ZstdEncodingDecoder.buildVarBinViews(UTF8, values.size(), data, null,
                Arena.ofAuto(), 50);

        // Then: rows on both sides of each cut read back, and the cuts made three buffers
        assertThat(result.dataBufs()).hasSize(3);
        for (int i = 0; i < values.size(); i++) {
            assertThat(result.getString(i)).as("row %d", i).isEqualTo(values.get(i));
        }
    }

    @Nested
    class Malformed {

        @Test
        void framesEndInsideALength_throws() {
            // Given: one record, two rows
            byte[] frames = records(List.of("abc"));

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx(UTF8, 2, frames, null)))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("cannot hold 2 valid rows");
        }

        @Test
        void rowCountTheFramesCannotHold_throwsBeforeAllocating() {
            // Given: a row count whose views alone would take 32 GiB, over a 7-byte record
            byte[] frames = records(List.of("abc"));

            // When / Then: rejected from the frames' size, not by the allocation failing
            assertThatThrownBy(() -> SUT.decode(ctx(UTF8, Integer.MAX_VALUE, frames, null)))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("cannot hold " + Integer.MAX_VALUE + " valid rows");
        }

        @Test
        void framesEndInsideALengthAfterARecord_throws() {
            // Given: a whole record, then 2 bytes of the next row's length
            byte[] whole = records(List.of("abcdefgh"));
            byte[] frames = Arrays.copyOf(whole, whole.length + 2);

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx(UTF8, 2, frames, null)))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("inside the length of row 1");
        }

        @Test
        void lengthPastTheFrames_throws() {
            // Given: a record declaring 100 bytes over 3
            byte[] frames = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN).putInt(100).put("abc".getBytes(StandardCharsets.UTF_8)).array();

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx(UTF8, 1, frames, null)))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("overruns");
        }

        @Test
        void negativeLength_throws() {
            // Given
            byte[] frames = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(-1).array();

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx(UTF8, 1, frames, null)))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("overruns");
        }

        @Test
        void recordsPastTheLastRow_throw() {
            // Given: two records, one row; Rust rejects a value count that differs from the rows
            byte[] frames = records(List.of("abc", "def"));

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx(UTF8, 1, frames, null)))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("past the last valid row");
        }
    }

    private static byte[] records(List<String> values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.length).array());
            out.writeBytes(bytes);
        }
        return out.toByteArray();
    }

    // One frame of `raw`, plus a bool validity child over `validityBits` when given.
    private static DecodeContext ctx(DType dtype, long rows, byte[] raw, byte[] validityBits) {
        byte[] frame;
        try (ZstdCompressContext cctx = Zstd.newCompressContext()) {
            frame = cctx.compress(raw);
        }
        MemorySegment meta = MemorySegment.ofArray(new ProtoZstdMetadata(0,
                List.of(new ProtoZstdFrameMetadata(raw.length, rows))).encode());
        if (validityBits == null) {
            ArrayNode node = new ArrayNode(EncodingId.VORTEX_ZSTD, meta, new ArrayNode[0], new int[]{0});
            return new DecodeContext(node, dtype, rows, new MemorySegment[]{MemorySegment.ofArray(frame)},
                    REGISTRY, Arena.ofAuto());
        }
        ArrayNode validity = new ArrayNode(EncodingId.VORTEX_BOOL, null, new ArrayNode[0], new int[]{1});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_ZSTD, meta, new ArrayNode[]{validity}, new int[]{0});
        return new DecodeContext(node, dtype, rows,
                new MemorySegment[]{MemorySegment.ofArray(frame), MemorySegment.ofArray(validityBits)},
                REGISTRY, Arena.ofAuto());
    }
}
