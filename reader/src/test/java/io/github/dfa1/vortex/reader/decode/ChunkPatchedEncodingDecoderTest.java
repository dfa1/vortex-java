package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoChunkPatchedMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.core.testing.TestSegments;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Rust 0.97's chunk-relative `vortex.patched.*` (`arrays/patched/vtable/plugin.rs`): positions
/// local to their 1024-row chunk, chunk starts indexing them, and every check Rust's `deserialize`
/// and `visit_positions` make on that untrusted layout.
class ChunkPatchedEncodingDecoderTest {

    private static final ChunkPatchedEncodingDecoder INTEGER = ChunkPatchedEncodingDecoder.integer();
    private static final ChunkPatchedEncodingDecoder BOOL = ChunkPatchedEncodingDecoder.bool();
    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(INTEGER, BOOL,
            new PrimitiveEncodingDecoder(), new BoolEncodingDecoder());

    @Test
    void integer_patchesRowsAcrossChunks() {
        // Given — 2050 rows, three chunks: a patch in each, the last on the final row
        int n = 2050;
        int[] base = new int[n];
        Layout layout = new Layout(0, new short[]{5, 6, 1}, new int[]{0, 1, 2}, PType.U8);

        // When
        IntArray result = (IntArray) decode(INTEGER, DTypes.I32, n, TestSegments.leInts(base), layout,
                TestSegments.leInts(-1, -2, -3), 0);

        // Then
        assertThat(result.getInt(5)).isEqualTo(-1);
        assertThat(result.getInt(1024 + 6)).isEqualTo(-2);
        assertThat(result.getInt(2049)).isEqualTo(-3);
        assertThat(result.getInt(4)).isZero();
    }

    @Test
    void integer_offsetPlacesPatchesRelativeToTheSlice() {
        // Given — a slice starting at physical row 1000: chunk 0 holds rows 1000..1023, chunk 1
        // the rest, so local 1010 is logical row 10 and chunk 1's local 6 is logical row 30
        int n = 100;
        Layout layout = new Layout(1000, new short[]{1010, 6}, new int[]{0, 1}, PType.U8);

        // When
        IntArray result = (IntArray) decode(INTEGER, DTypes.I32, n, TestSegments.leInts(new int[n]), layout,
                TestSegments.leInts(7, 8), 0);

        // Then
        assertThat(result.getInt(10)).isEqualTo(7);
        assertThat(result.getInt(30)).isEqualTo(8);
    }

    @Test
    void integer_oneElementPositions_readAsABroadcast() {
        // Given — one patch at the start of each of three chunks, every local position 0, stored as
        // a single element: decodeChildSegment admits a one-element child as a broadcast, so the
        // positions must be read through it rather than indexed past its end
        int n = 3000;
        MemorySegment zero = TestSegments.leShorts((short) 0);
        MemorySegment starts = MemorySegment.ofArray(new byte[]{0, 1, 2});
        ProtoPatchesMetadata patches = new ProtoPatchesMetadata(3, 0, ProtoPType.fromValue(PType.U16.ordinal()),
                3L, ProtoPType.fromValue(PType.U8.ordinal()), null);
        MemorySegment meta = MemorySegment.ofArray(new ProtoChunkPatchedMetadata(patches, 0).encode());
        MemorySegment[] segments = {TestSegments.leInts(new int[n]), zero, TestSegments.leInts(1, 2, 3), starts};
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_PATCHED_INTEGER, meta, new ArrayNode[]{
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{2}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{3})}, new int[0]);

        // When
        IntArray result = (IntArray) INTEGER.decode(
                new DecodeContext(node, DTypes.I32, n, segments, REGISTRY, Arena.ofAuto()));

        // Then
        assertThat(result.getInt(0)).isEqualTo(1);
        assertThat(result.getInt(1024)).isEqualTo(2);
        assertThat(result.getInt(2048)).isEqualTo(3);
    }

    @Test
    void bool_replacesBits() {
        // Given — an all-false base with rows 1 and 3 patched to true
        MemorySegment base = MemorySegment.ofArray(new byte[]{0});
        MemorySegment patches = MemorySegment.ofArray(new byte[]{0b11});

        // When
        BoolArray result = (BoolArray) decode(BOOL, DTypes.BOOL, 8, base,
                new Layout(0, new short[]{1, 3}, new int[]{0}, PType.U8), patches, 0);

        // Then
        assertThat(result.getBoolean(1)).isTrue();
        assertThat(result.getBoolean(3)).isTrue();
        assertThat(result.getBoolean(2)).isFalse();
    }

    static Stream<Arguments> malformed() {
        Layout ok = new Layout(0, new short[]{1, 2}, new int[]{0}, PType.U8);
        return Stream.of(
                Arguments.of("unknown operation", INTEGER, DTypes.I32, ok, 1, "unsupported patch operation"),
                Arguments.of("dtype of another id", INTEGER, DTypes.F64, ok, 0, "does not support"),
                Arguments.of("unsorted positions", INTEGER, DTypes.I32,
                        new Layout(0, new short[]{2, 1}, new int[]{0}, PType.U8), 0, "out of order"),
                Arguments.of("position past the array", INTEGER, DTypes.I32,
                        new Layout(0, new short[]{1, 9}, new int[]{0}, PType.U8), 0, "out of order or range"),
                Arguments.of("first chunk start not 0", INTEGER, DTypes.I32,
                        new Layout(0, new short[]{1, 2}, new int[]{1}, PType.U8), 0, "first chunk offset"),
                Arguments.of("signed chunk starts", INTEGER, DTypes.I32,
                        new Layout(0, new short[]{1, 2}, new int[]{0}, PType.I8), 0, "unsigned"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformed")
    void malformedLayout_throwsVortexException(String name, ChunkPatchedEncodingDecoder sut, DType dtype,
                                               Layout layout, int operation, String message) {
        // Given
        MemorySegment base = TestSegments.leInts(new int[8]);

        // When / Then
        assertThatThrownBy(() -> decode(sut, dtype, 8, base, layout, TestSegments.leInts(1, 2), operation))
                .isInstanceOf(VortexException.class).hasMessageContaining(message);
    }

    @Test
    void patchCountPastAnInt_throwsVortexException() {
        // Given — 3e9 rows claiming as many patches: no child bounds them (a one-element child
        // passes as a broadcast), so without a cap the row array overflowed to a negative size
        long n = 3_000_000_000L;
        ProtoPatchesMetadata patches = new ProtoPatchesMetadata(n, 0, ProtoPType.fromValue(PType.U16.ordinal()),
                Math.ceilDiv(n, 1024), ProtoPType.fromValue(PType.U32.ordinal()), null);
        MemorySegment meta = MemorySegment.ofArray(new ProtoChunkPatchedMetadata(patches, 0).encode());
        ArrayNode leaf = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_PATCHED_INTEGER, meta,
                new ArrayNode[]{leaf, leaf, leaf, leaf}, new int[0]);
        DecodeContext ctx = new DecodeContext(node, DTypes.I32, n, new MemorySegment[]{TestSegments.leInts(0)},
                REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> INTEGER.decode(ctx))
                .isInstanceOf(VortexException.class).hasMessageContaining("out of range");
    }

    @Test
    void missingOperation_throwsVortexException() {
        // Given — zero is a valid operation, so Rust requires the field present
        Layout layout = new Layout(0, new short[]{1}, new int[]{0}, PType.U8);

        // When / Then
        assertThatThrownBy(() -> decode(INTEGER, DTypes.I32, 8, TestSegments.leInts(new int[8]), layout,
                TestSegments.leInts(1), null))
                .isInstanceOf(VortexException.class).hasMessageContaining("missing patch operation");
    }

    /// The chunk-relative positions, chunk starts and their type, and the slice offset.
    private record Layout(long offset, short[] local, int[] starts, PType startsPtype) {
    }

    /// Decodes a node over `layout`; a `null` operation leaves the field out.
    private static Array decode(ChunkPatchedEncodingDecoder sut, DType dtype, int n, MemorySegment base,
                                Layout layout, MemorySegment values, Integer operation) {
        ProtoPatchesMetadata patches = new ProtoPatchesMetadata(layout.local().length, layout.offset(),
                ProtoPType.fromValue(PType.U16.ordinal()), (long) layout.starts().length,
                ProtoPType.fromValue(layout.startsPtype().ordinal()), null);
        MemorySegment meta = MemorySegment.ofArray(new ProtoChunkPatchedMetadata(patches, operation).encode());
        byte[] starts = new byte[layout.starts().length];
        for (int i = 0; i < starts.length; i++) {
            starts[i] = (byte) layout.starts()[i];
        }
        MemorySegment[] segments = {base, TestSegments.leShorts(layout.local()), values, MemorySegment.ofArray(starts)};
        EncodingId leaf = dtype instanceof DType.Bool ? EncodingId.VORTEX_BOOL : EncodingId.VORTEX_PRIMITIVE;
        ArrayNode node = new ArrayNode(sut.encodingId(), meta, new ArrayNode[]{
                new ArrayNode(leaf, null, new ArrayNode[0], new int[]{0}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{1}),
                new ArrayNode(leaf, null, new ArrayNode[0], new int[]{2}),
                new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{3})}, new int[0]);
        return sut.decode(new DecodeContext(node, dtype, n, segments, REGISTRY, Arena.ofAuto()));
    }
}
