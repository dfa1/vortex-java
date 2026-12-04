package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.reader.ReadRegistry;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.core.model.EncodingId;

import io.github.dfa1.vortex.core.proto.ProtoPcoChunkInfo;
import io.github.dfa1.vortex.core.proto.ProtoPcoMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPcoPageInfo;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PcoEncodingDecoderTest {

    private static final PcoEncodingDecoder SUT = new PcoEncodingDecoder();

    private static MemorySegment validMetaBuffer() {
        ProtoPcoMetadata meta = new ProtoPcoMetadata(new byte[]{PcoEncodingDecoder.PCO_FORMAT_MAJOR, PcoEncodingDecoder.PCO_FORMAT_MINOR}, java.util.List.of());
        return MemorySegment.ofArray(meta.encode());
    }

    private static DecodeContext ctxWith(MemorySegment meta, DType dtype, long rowCount, MemorySegment[] buffers) {
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_PCO, meta, new ArrayNode[0],
                bufferIndices(buffers.length));
        return new DecodeContext(node, dtype, rowCount, buffers, ReadRegistry.empty(), Arena.ofAuto());
    }

    private static DecodeContext ctxWithValidity(MemorySegment meta, DType dtype, long rowCount,
            MemorySegment validityBuf, MemorySegment[] pcoBuffers) {
        MemorySegment[] allBuffers = new MemorySegment[1 + pcoBuffers.length];
        allBuffers[0] = validityBuf;
        System.arraycopy(pcoBuffers, 0, allBuffers, 1, pcoBuffers.length);

        ArrayNode validityNode = new ArrayNode(EncodingId.VORTEX_BOOL, null, new ArrayNode[0],
                new int[]{0});

        int[] pcoBufferIndices = new int[pcoBuffers.length];
        for (int i = 0; i < pcoBuffers.length; i++) {
            pcoBufferIndices[i] = i + 1;
        }
        ArrayNode pcoNode = new ArrayNode(EncodingId.VORTEX_PCO, meta, new ArrayNode[]{validityNode},
                pcoBufferIndices);

        ReadRegistry registry = TestRegistry.ofDecoders(new BoolEncodingDecoder());
        return new DecodeContext(pcoNode, dtype, rowCount, allBuffers, registry, Arena.ofAuto());
    }

    private static int[] bufferIndices(int n) {
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) {
            idx[i] = i;
        }
        return idx;
    }

    private static MemorySegment segmentOf(byte... bytes) {
        MemorySegment seg = Arena.ofAuto().allocate(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            seg.set(ValueLayout.JAVA_BYTE, i, bytes[i]);
        }
        return seg;
    }

    private static MemorySegment metaWithOneChunk(int nValues) {
        ProtoPcoMetadata meta = new ProtoPcoMetadata(
                new byte[]{PcoEncodingDecoder.PCO_FORMAT_MAJOR, PcoEncodingDecoder.PCO_FORMAT_MINOR},
                java.util.List.of(new ProtoPcoChunkInfo(java.util.List.of(new ProtoPcoPageInfo(nValues)))));
        return MemorySegment.ofArray(meta.encode());
    }

    private static MemorySegment chunkMetaConsecutive(int order) {
        return segmentOf((byte) 0x10, (byte) order, (byte) 0x00, (byte) 0x00);
    }

    private static MemorySegment pageWithMoments(long... moments) {
        byte[] buf = new byte[moments.length * Long.BYTES];
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (long m : moments) {
            bb.putLong(m);
        }
        return segmentOf(buf);
    }

    private static MemorySegment chunkMetaConv1(int quantization, long biasLatent,
            int order, long[] weightLatents) {
        java.util.BitSet bits = new java.util.BitSet();
        int pos = 0;
        pos += 4;
        bits.set(pos);
        bits.set(pos + 1);
        pos += 4;
        for (int i = 0; i < 5; i++) {
            if (((quantization >> i) & 1) != 0) {
                bits.set(pos);
            }
            pos++;
        }
        for (int i = 0; i < 64; i++) {
            if (((biasLatent >> i) & 1L) != 0L) {
                bits.set(pos);
            }
            pos++;
        }
        for (int i = 0; i < 5; i++) {
            if ((((order - 1) >> i) & 1) != 0) {
                bits.set(pos);
            }
            pos++;
        }
        for (long wl : weightLatents) {
            for (int i = 0; i < 32; i++) {
                if (((wl >> i) & 1L) != 0L) {
                    bits.set(pos);
                }
                pos++;
            }
        }
        pos += 4;
        pos += 15;
        int byteLen = (pos + 7) / 8;
        byte[] buf = new byte[byteLen];
        for (int i = 0; i < pos; i++) {
            if (bits.get(i)) {
                buf[i / 8] |= (byte) (1 << (i % 8));
            }
        }
        return segmentOf(buf);
    }

    /// Packs `values[i]` into `widths[i]` bits, LSB-first per field then concatenated — the
    /// same layout [LeBitReader#readBits(int)] consumes.
    private static byte[] packBitsLsbFirst(int[] widths, long[] values) {
        java.util.BitSet bits = new java.util.BitSet();
        int pos = 0;
        for (int f = 0; f < widths.length; f++) {
            for (int i = 0; i < widths[f]; i++) {
                if (((values[f] >>> i) & 1L) != 0L) {
                    bits.set(pos);
                }
                pos++;
            }
        }
        byte[] buf = new byte[Math.max((pos + 7) / 8, 1)];
        for (int i = 0; i < pos; i++) {
            if (bits.get(i)) {
                buf[i / 8] |= (byte) (1 << (i % 8));
            }
        }
        return buf;
    }

    private static MemorySegment chunkMetaLookback() {
        return segmentOf((byte) 0x20, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00);
    }

    private static MemorySegment lookbackPage(long initialState) {
        byte[] buf = new byte[Long.BYTES];
        java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(initialState);
        return segmentOf(buf);
    }

    @Nested
    class EncodingIdNested {
        @Test
        void encodingId_isVortexPco() {
            assertThat(SUT.encodingId()).isEqualTo(EncodingId.VORTEX_PCO);
        }
    }

    @Nested
    class Decode {

        @Test
        void decode_absentMetadata_throwsHeaderTooShort() {
            // Given — absent metadata reads as empty (Rust 0.96 omits empty metadata), so the
            // all-default proto has an empty pco header, which pco rejects
            DecodeContext ctx = ctxWith(null, DTypes.I64, 0, new MemorySegment[0]);

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("pco header too short");
        }

        @Test
        void decode_invalidHeaderVersion_throwsUnsupported() {
            ProtoPcoMetadata meta = new ProtoPcoMetadata(new byte[]{0x03, 0x00}, java.util.List.of());
            DecodeContext ctx = ctxWith(MemorySegment.ofArray(meta.encode()),
                    DTypes.I64, 0, new MemorySegment[0]);
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("unsupported pco format version 03.00");
        }

        @Test
        void decode_nonPrimitiveDtype_throws() {
            DecodeContext ctx = ctxWith(validMetaBuffer(), DTypes.UTF8, 0, new MemorySegment[0]);
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("Primitive dtype");
        }

        @Test
        void decode_unsupportedPtype_throws() {
            // pco has no 8-bit number type (it did not have an F16 one here until #515)
            DecodeContext ctx = ctxWith(validMetaBuffer(), DTypes.I8, 0,
                    new MemorySegment[0]);
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("unsupported ptype");
        }

        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"I16", "U16", "F16", "I32", "U32", "F32", "I64", "U64", "F64"})
        void decode_zeroChunks_returnsEmptyArray(PType ptype) {
            DecodeContext ctx = ctxWith(validMetaBuffer(), new DType.Primitive(ptype, false), 0, new MemorySegment[0]);
            var result = SUT.decode(ctx);
            assertThat(result.length()).isZero();
        }

        @Test
        void decode_consecutiveDelta_order1_singleValue_decodes() {
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{chunkMetaConsecutive(1), pageWithMoments(42L)});
            var result = SUT.decode(ctx);
            assertThat(result.length()).isEqualTo(1);
            assertThat(((LongArray) result).getLong(0)).isEqualTo(42L);
        }

        @Test
        void decode_consecutiveDelta_order2_twoValues_decodes() {
            DecodeContext ctx = ctxWith(metaWithOneChunk(2), DTypes.U64, 2,
                    new MemorySegment[]{chunkMetaConsecutive(2), pageWithMoments(10L, 7L)});
            var result = SUT.decode(ctx);
            assertThat(result.length()).isEqualTo(2);
            assertThat(((LongArray) result).getLong(0)).isEqualTo(10L);
            assertThat(((LongArray) result).getLong(1)).isEqualTo(17L);
        }

        @Test
        void decode_multiPage_singleChunk_decodes() {
            ProtoPcoMetadata meta = new ProtoPcoMetadata(
                    new byte[]{PcoEncodingDecoder.PCO_FORMAT_MAJOR, PcoEncodingDecoder.PCO_FORMAT_MINOR},
                    java.util.List.of(new ProtoPcoChunkInfo(java.util.List.of(new ProtoPcoPageInfo(1), new ProtoPcoPageInfo(1)))));
            DecodeContext ctx = ctxWith(MemorySegment.ofArray(meta.encode()), DTypes.U64, 2,
                    new MemorySegment[]{chunkMetaConsecutive(1), pageWithMoments(10L), pageWithMoments(20L)});
            var result = SUT.decode(ctx);
            assertThat(result.length()).isEqualTo(2);
            assertThat(((LongArray) result).getLong(0)).isEqualTo(10L);
            assertThat(((LongArray) result).getLong(1)).isEqualTo(20L);
        }

        @Test
        void decode_multiChunk_decodes() {
            // Buffer layout: all chunk metas first, then all pages (matches Rust vortex PcoArray).
            ProtoPcoMetadata meta = new ProtoPcoMetadata(
                    new byte[]{PcoEncodingDecoder.PCO_FORMAT_MAJOR, PcoEncodingDecoder.PCO_FORMAT_MINOR},
                    java.util.List.of(
                            new ProtoPcoChunkInfo(java.util.List.of(new ProtoPcoPageInfo(1))),
                            new ProtoPcoChunkInfo(java.util.List.of(new ProtoPcoPageInfo(1)))));
            DecodeContext ctx = ctxWith(MemorySegment.ofArray(meta.encode()), DTypes.U64, 2,
                    new MemorySegment[]{chunkMetaConsecutive(1), chunkMetaConsecutive(1),
                            pageWithMoments(100L), pageWithMoments(200L)});
            var result = SUT.decode(ctx);
            assertThat(result.length()).isEqualTo(2);
            assertThat(((LongArray) result).getLong(0)).isEqualTo(100L);
            assertThat(((LongArray) result).getLong(1)).isEqualTo(200L);
        }
    }

    /// IntMult mode (`mode=1`): each value is `mult * base + adj`, stored as two ANS streams.
    /// The fixtures are real chunk-meta and page bytes from the Pco encoder (byte-identical to
    /// Rust's) for 24 values `1000 * (i * 7 % 13)`, so `base=1000` and every adjustment is zero.
    /// Hand-building the ANS tables and bit streams would test the builder, not the decoder;
    /// without these, a wrong multiply, mask or stream offset in `decodeIntMultPage` is only
    /// caught by the integration tests.
    @Nested
    class DecodeIntMult {

        @Test
        void decode_intMult_i32_recombinesMultiplierAndAdjustment() {
            // Given
            DecodeContext ctx = ctxWith(metaWithOneChunk(24), DTypes.I32, 24, new MemorySegment[]{
                    hex("813e0000001000d8240601202000802800000000"), hex("708192a3b4c5061728394a5b")});

            // When
            Array result = SUT.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(24);
            for (int i = 0; i < 24; i++) {
                assertThat(((IntArray) result).getInt(i)).as("row %d", i).isEqualTo(1000 * (i * 7 % 13));
            }
        }

        @Test
        void decode_intMult_i64_recombinesMultiplierAndAdjustment() {
            // Given
            DecodeContext ctx = ctxWith(metaWithOneChunk(24), DTypes.I64, 24, new MemorySegment[]{
                    hex("813e000000000000001000b89f1a2fdd24060120400000650000000000000000"),
                    hex("708192a3b4c5061728394a5b")});

            // When
            Array result = SUT.decode(ctx);

            // Then
            assertThat(result.length()).isEqualTo(24);
            for (int i = 0; i < 24; i++) {
                assertThat(((LongArray) result).getLong(i)).as("row %d", i).isEqualTo(1000L * (i * 7 % 13));
            }
        }
    }

    private static MemorySegment hex(String hex) {
        return segmentOf(java.util.HexFormat.of().parseHex(hex));
    }

    @Nested
    class DecodeNullable {

        @Test
        void decode_nullable_someNulls_scattersCorrectly() {
            ProtoPcoMetadata meta = new ProtoPcoMetadata(
                    new byte[]{PcoEncodingDecoder.PCO_FORMAT_MAJOR, PcoEncodingDecoder.PCO_FORMAT_MINOR},
                    java.util.List.of(new ProtoPcoChunkInfo(java.util.List.of(new ProtoPcoPageInfo(1), new ProtoPcoPageInfo(1)))));
            MemorySegment validityBuf = segmentOf((byte) 0x05);
            DecodeContext ctx = ctxWithValidity(
                    MemorySegment.ofArray(meta.encode()), new DType.Primitive(PType.U64, true), 3, validityBuf,
                    new MemorySegment[]{chunkMetaConsecutive(1), pageWithMoments(100L), pageWithMoments(200L)});
            var result = SUT.decode(ctx);

            assertThat(result).isInstanceOf(MaskedArray.class);
            MaskedArray masked = (MaskedArray) result;
            assertThat(masked.isValid(0)).isTrue();
            assertThat(masked.isValid(1)).isFalse();
            assertThat(masked.isValid(2)).isTrue();
            assertThat(((LongArray) masked.inner()).getLong(0)).isEqualTo(100L);
            assertThat(((LongArray) masked.inner()).getLong(2)).isEqualTo(200L);
        }

        @Test
        void decode_nullable_allNull_returnsAllZeroed() {
            MemorySegment validityBuf = segmentOf((byte) 0x00);
            DecodeContext ctx = ctxWithValidity(validMetaBuffer(), new DType.Primitive(PType.U64, true), 2,
                    validityBuf, new MemorySegment[0]);
            var result = SUT.decode(ctx);

            assertThat(result).isInstanceOf(MaskedArray.class);
            MaskedArray masked = (MaskedArray) result;
            assertThat(masked.isValid(0)).isFalse();
            assertThat(masked.isValid(1)).isFalse();
            assertThat(((LongArray) masked.inner()).getLong(0)).isZero();
            assertThat(((LongArray) masked.inner()).getLong(1)).isZero();
        }

        @Test
        void decode_nullable_allValid_returnsMaskedWithAllValues() {
            MemorySegment validityBuf = segmentOf((byte) 0x03);
            DecodeContext ctx = ctxWithValidity(metaWithOneChunk(2), new DType.Primitive(PType.U64, true), 2,
                    validityBuf, new MemorySegment[]{chunkMetaConsecutive(2), pageWithMoments(10L, 10L)});
            var result = SUT.decode(ctx);

            assertThat(result).isInstanceOf(MaskedArray.class);
            MaskedArray masked = (MaskedArray) result;
            assertThat(masked.isValid(0)).isTrue();
            assertThat(masked.isValid(1)).isTrue();
            assertThat(((LongArray) masked.inner()).getLong(0)).isEqualTo(10L);
            assertThat(((LongArray) masked.inner()).getLong(1)).isEqualTo(20L);
        }
    }

    @Nested
    class DecodeConv1 {

        @Test
        void decode_conv1_order1_zeroPrediction_statePassedThrough() {
            long biasLatent = Long.MIN_VALUE;
            long weightLatent = 0x80000000L;
            MemorySegment chunkMeta = chunkMetaConv1(0, biasLatent, 1, new long[]{weightLatent});
            MemorySegment page = segmentOf((byte) 0x05, (byte) 0x00, (byte) 0x00, (byte) 0x80);
            DecodeContext ctx = ctxWith(metaWithOneChunk(2), DTypes.I32, 2,
                    new MemorySegment[]{chunkMeta, page});
            var result = SUT.decode(ctx);

            assertThat(result.length()).isEqualTo(2);
            assertThat(((io.github.dfa1.vortex.reader.array.IntArray) result).getInt(0)).isEqualTo(5);
            assertThat(((io.github.dfa1.vortex.reader.array.IntArray) result).getInt(1)).isZero();
        }
    }

    @Nested
    class DecodeLookback {

        @Test
        void decode_lookback_corruptIndexZero_throwsVortexException() {
            DecodeContext ctx = ctxWith(metaWithOneChunk(2), DTypes.U64, 2,
                    new MemorySegment[]{chunkMetaLookback(), lookbackPage(0L)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("corrupt lookback index 0");
        }

        @Test
        void decode_lookback_stateNExceedsPageN_throwsVortexException() {
            MemorySegment chunkMeta = segmentOf(
                    (byte) 0x20, (byte) 0x20, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00);
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{chunkMeta, segmentOf((byte) 0x00)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("stateN");
        }

        @Test
        void decode_lookback_singleInitialValue_returnsIt() {
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{chunkMetaLookback(), lookbackPage(42L)});
            var result = SUT.decode(ctx);
            assertThat(result.length()).isEqualTo(1);
            assertThat(((LongArray) result).getLong(0)).isEqualTo(42L);
        }
    }

    @Nested
    class DecodeLookbackDecodeN {
        @Test
        void lookback_decodeNExceedsMax_throwsVortexException() {
            int pageN = (1 << 23) + 2;
            DecodeContext ctx = ctxWith(metaWithOneChunk(pageN), DTypes.U64, pageN,
                    new MemorySegment[]{chunkMetaLookback(), segmentOf(new byte[8])});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("decodeN");
        }
    }

    @Nested
    class DecodeLookbackStateNWindow {
        @Test
        void lookback_stateNExceedsWindowN_throwsVortexException() {
            MemorySegment chunkMeta = segmentOf(
                    (byte) 0x20, (byte) 0x40, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00);
            MemorySegment page = segmentOf(new byte[32]);
            DecodeContext ctx = ctxWith(metaWithOneChunk(4), DTypes.U64, 4,
                    new MemorySegment[]{chunkMeta, page});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("stateN");
        }
    }

    @Nested
    class DecodeLookbackWindowNLog {
        @Test
        void lookback_windowNLogExceedsMax_throwsVortexException() {
            MemorySegment chunkMeta = segmentOf(
                    (byte) 0x20, (byte) 0x18, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00);
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{chunkMeta, segmentOf((byte) 0x00)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("windowNLog");
        }
    }

    @Nested
    class DecodeDict {
        @Test
        void dict_nUniqueExceedsMax_throwsVortexException() {
            MemorySegment chunkMeta = segmentOf((byte) 0x14, (byte) 0x00, (byte) 0x10, (byte) 0x00, (byte) 0x00);
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{chunkMeta, segmentOf((byte) 0x00)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("nUnique");
        }
    }

    @Nested
    class Adversarial {

        static Stream<byte[]> chunkMetaBytesProvider() {
            Random rng = new Random(0xDEADBEEFL);
            return Stream.generate(() -> {
                byte[] b = new byte[1 + rng.nextInt(64)];
                rng.nextBytes(b);
                return b;
            }).limit(50);
        }

        static Stream<byte[]> pageBytesProvider() {
            Random rng = new Random(0xCAFEBABEL);
            return Stream.generate(() -> {
                byte[] b = new byte[4 + rng.nextInt(125)];
                rng.nextBytes(b);
                return b;
            }).limit(50);
        }

        @ParameterizedTest
        @MethodSource("chunkMetaBytesProvider")
        void randomChunkMetaBytes_neverThrowsJvmException(byte[] chunkMetaBytes) {
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{segmentOf(chunkMetaBytes), segmentOf((byte) 0x00)});
            // VortexException is acceptable; NPE/AIOOBE/etc. are not
            assertThatCode(() -> {
                try {
                    SUT.decode(ctx);
                } catch (VortexException _) { // acceptable; only non-Vortex failures should escape
                }
            }).doesNotThrowAnyException();
        }

        @ParameterizedTest
        @MethodSource("pageBytesProvider")
        void randomPageBytes_classicMode_neverThrowsJvmException(byte[] pageBytes) {
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{segmentOf((byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00),
                            segmentOf(pageBytes)});
            // VortexException is acceptable; NPE/AIOOBE/etc. are not
            assertThatCode(() -> {
                try {
                    SUT.decode(ctx);
                } catch (VortexException _) { // acceptable; only non-Vortex failures should escape
                }
            }).doesNotThrowAnyException();
        }

        @ParameterizedTest
        @ValueSource(ints = {5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15})
        void invalidModeNibble_throwsVortexException(int modeNibble) {
            byte modeByte = (byte) (modeNibble & 0x0F);
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{segmentOf(modeByte, (byte) 0x00, (byte) 0x00, (byte) 0x00),
                            segmentOf((byte) 0x00)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("pco mode " + modeNibble);
        }

        @ParameterizedTest
        @ValueSource(ints = {4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15})
        void invalidDeltaVariant_throwsVortexException(int deltaVariant) {
            byte modeDeltaByte = (byte) ((deltaVariant & 0x0F) << 4);
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{segmentOf(modeDeltaByte, (byte) 0x00, (byte) 0x00, (byte) 0x00),
                            segmentOf((byte) 0x00)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("delta variant " + deltaVariant);
        }

        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"I64", "U64", "F64"})
        void conv1Delta_with64BitDtype_throwsVortexException(PType ptype) {
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), new DType.Primitive(ptype, false), 1,
                    new MemorySegment[]{
                            segmentOf((byte) 0x30, (byte) 0x00, (byte) 0x00, (byte) 0x00,
                                    (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00,
                                    (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00,
                                    (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00),
                            segmentOf((byte) 0x00)});
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("Conv1");
        }

        /// Rust's pco allows Conv1 under any mode, but the Conv1 decode path runs Classic only: a
        /// FloatMult chunk would come back as its multipliers, silently wrong, so it is refused.
        /// `fieldBits` is the mode's own field between the mode and delta nibbles: IntMult and
        /// FloatMult carry a 32-bit base, FloatQuant an 8-bit k, Dict a 25-bit count padded to a byte.
        @ParameterizedTest(name = "mode {0}")
        @CsvSource({"1, 32, I32", "2, 32, F32", "3, 8, F32", "4, 28, I32"})
        void conv1Delta_withNonClassicMode_throwsVortexException(int mode, int fieldBits, PType ptype) {
            // Given — mode, its field (zero), delta variant Conv1 (3), then zeros for the rest
            byte[] head = packBitsLsbFirst(new int[]{4, fieldBits, 4}, new long[]{mode, 0L, 3L});
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), new DType.Primitive(ptype, false), 1,
                    new MemorySegment[]{segmentOf(java.util.Arrays.copyOf(head, head.length + 32)),
                            segmentOf((byte) 0x00)});

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("Conv1 delta with non-Classic mode " + mode);
        }

        @Test
        void binOffsetBitsExceeds64_throwsVortexException() {
            // Given — mode=Classic(0), delta=NoOp(0), ansSizeLog=0, nBins=1, one bin whose
            // offsetBits (100) exceeds the 64-bit latent it would be read into.
            byte[] chunkMeta = packBitsLsbFirst(
                    new int[]{4, 4, 4, 15, 64, 7},
                    new long[]{0, 0, 0, 1, 0, 100});
            DecodeContext ctx = ctxWith(metaWithOneChunk(1), DTypes.U64, 1,
                    new MemorySegment[]{segmentOf(chunkMeta), segmentOf((byte) 0x00)});

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("offsetBits");
        }

        @Test
        void pageValuesTotalMismatchesRowCount_throwsVortexException() {
            // Given — one page declares 5 values but the context row count is 3
            DecodeContext ctx = ctxWith(metaWithOneChunk(5), DTypes.U64, 3,
                    new MemorySegment[]{segmentOf((byte) 0x00), segmentOf((byte) 0x00)});

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("total page values");
        }

        @Test
        void negativePageNValues_throwsVortexException() {
            // Given — a page whose n_values decodes to -1 (a valid varint32 on the wire)
            DecodeContext ctx = ctxWith(metaWithOneChunk(-1), DTypes.U64, 0,
                    new MemorySegment[]{segmentOf((byte) 0x00), segmentOf((byte) 0x00)});

            // When / Then
            assertThatThrownBy(() -> SUT.decode(ctx))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("negative");
        }
    }
}
