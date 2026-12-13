package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimestampDtype;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.decode.DecodeContext;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoListViewMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.reader.ReadRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.dfa1.vortex.writer.WriteRegistry;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class CascadingCompressorTest {

    private static final List<EncodingEncoder> ALL_CODECS = List.of(
            new AlpEncodingEncoder(), new FrameOfReferenceEncodingEncoder(), new DictEncodingEncoder(),
            new BitpackedEncodingEncoder(), new PrimitiveEncodingEncoder());

    /// The codecs plus `vortex.sparse` and the list encoder, for Rust's fixed-size-list sparse scheme.
    private static final List<EncodingEncoder> WITH_SPARSE = List.of(
            new AlpEncodingEncoder(), new FrameOfReferenceEncodingEncoder(), new DictEncodingEncoder(),
            new BitpackedEncodingEncoder(), new PrimitiveEncodingEncoder(), new SparseEncodingEncoder(),
            new FixedSizeListEncodingEncoder());

    private static WriteRegistry toRegistry(List<EncodingEncoder> codecs) {
        WriteRegistry.Builder b = WriteRegistry.builder();
        for (EncodingEncoder enc : codecs) {
            b.register(enc);
        }
        return b.build();
    }

    private static EncodeContext ctx(int depth) {
        return EncodeContext.ofDepth(depth, Arena.ofAuto(), toRegistry(ALL_CODECS));
    }

    /// Rust 0.95's `amortize_fixed_nbytes`: a sample pays its fixed bytes at its share of the
    /// array's rows, rounded up; a sample that is the whole array pays them in full, and the
    /// fixed bytes never exceed the total.
    @ParameterizedTest(name = "total {0}, fixed {1}, {2} of {3} rows -> {4}")
    @CsvSource({
            "1000, 400, 1024, 5000, 682",
            "1000, 400, 1, 3, 734",
            "1000, 400, 5000, 5000, 1000",
            "100, 400, 1024, 5000, 21",
            "1000, 0, 1024, 5000, 1000"})
    void amortized_chargesTheSampleItsShareOfTheFixedBytes(long total, long fixed, int sampleLen, int fullLen,
                                                            long expected) {
        // When
        long result = CascadingCompressor.amortized(total, fixed, sampleLen, fullLen);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    /// Rust 0.97's `uses_whole_input` (vortex-data/vortex#12962): an input of at most 1024 rows is
    /// its own sample, so the trials run in normal mode and a scheme's children can sample on their
    /// own (OnPair's codes); only a real subsample is compressed in sample mode.
    @ParameterizedTest(name = "{0} rows: sample mode {1}")
    @CsvSource({"512, false", "1024, false", "4096, true"})
    void trialsRunInSampleModeOnlyOnASubsample(int rows, boolean expected) {
        // Given — a recording scheme that always measures on the sample, over distinct values so no
        // constant check pre-empts the selection
        java.util.List<Boolean> sampleModes = new java.util.ArrayList<>();
        EncodingEncoder recording = new EncodingEncoder() {
            @Override
            public EncodingId encodingId() {
                return EncodingId.VORTEX_ZIGZAG;
            }

            @Override
            public boolean accepts(DType dtype) {
                return dtype.equals(DTypes.I32);
            }

            @Override
            public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
                sampleModes.add(ctx.sample());
                return new PrimitiveEncodingEncoder().encode(dtype, data, ctx);
            }
        };
        int[] values = new int[rows];
        for (int i = 0; i < rows; i++) {
            values[i] = i * 7919;
        }
        CascadingCompressor sut = new CascadingCompressor(java.util.List.of(recording));

        // When
        sut.encode(DTypes.I32, values, ctx(3));

        // Then — the first call is the trial
        assertThat(sampleModes).isNotEmpty();
        assertThat(sampleModes.getFirst()).isEqualTo(expected);
    }

    @Nested
    class Compress {

        @Test
        void depth0_picksTerminalOnly_forF64() {
            // Given
            double[] values = new double[4096];
            for (int i = 0; i < values.length; i++) {
                values[i] = i * 1.5;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.F64, values, ctx(0));

            // Then
            assertThat(result).isNotNull();
            assertThat(result.rootNode()).isNotNull();
            assertThat(result.buffers()).isNotEmpty();
        }

        /// 287 distinct nullable i32 below 512, one null: 1148 bytes plain, 1152 bit-packed at 9
        /// bits in one padded block. Rust holds every scheme to the canonical array with a plain
        /// bitmap (1184 bytes) and never measures the canonical array itself, so bit-packing wins;
        /// measured as a candidate, the plain values with their validity compressed undercut it.
        @Test
        void nullableArray_canonicalIsNoCandidate_bitPackingBeatsItsPlainBitmap() {
            // Given
            int[] values = new int[287];
            boolean[] validity = new boolean[values.length];
            for (int i = 0; i < values.length; i++) {
                values[i] = i + 1;
                validity[i] = i != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.I32.withNullable(true), new NullableData(values, validity), ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.FASTLANES_BITPACKED);
        }

        @Test
        void depth1_alpPlusBitpacked_producesSmallResult_forF64() {
            // Given
            double[] values = new double[4096];
            for (int i = 0; i < values.length; i++) {
                values[i] = 100.0 + (i % 50) * 0.01;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.F64, values, ctx(1));

            // Then
            long totalBytes = result.buffers().stream().mapToLong(MemorySegment::byteSize).sum();
            assertThat(totalBytes).isLessThan(4096L * 8);
        }

        @Test
        void excludedEncodings_areSkipped() {
            // Given
            double[] values = new double[512];
            for (int i = 0; i < values.length; i++) {
                values[i] = i * 1.5;
            }
            EncodeContext encodeCtx = new EncodeContext(
                    Arena.ofAuto(), toRegistry(ALL_CODECS),
                    1, Set.of(EncodingId.VORTEX_ALP), 42L, 64, 0.1, false, EncodeTrace.NONE);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.F64, values, encodeCtx);

            // Then
            assertThat(containsEncoding(result.rootNode(), EncodingId.VORTEX_ALP)).isFalse();
        }

        @Test
        void largeChunk_sampleIsAMultipleOf1024_soBitpackingWins() {
            // Given 262144 two-byte rows of 14-bit values (#458): an exact 1% sample (2622 rows)
            // made FastLanes bit-packing pad to 3072 values, 5376 packed bytes against 5244 raw,
            // so it lost though it wins on the chunk. Rust rounds its sample up to 3072 rows.
            // (Narrower values hide the bug: packing still wins even when padded. Wider ones save
            // under two bits, which Rust 0.96 never packs.)
            int n = 262_144;
            short[] values = new short[n];
            Random rng = new Random(42);
            for (int i = 0; i < n; i++) {
                values[i] = (short) rng.nextInt(1 << 14);
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Primitive(PType.U16, false), values, ctx(3));

            // Then
            assertThat(containsEncoding(result.rootNode(), EncodingId.FASTLANES_BITPACKED)).isTrue();
        }

        @Test
        void noCandidateAccepts_fallsBackToCanonicalPrimitive() {
            // Given — a custom list with no I64 encoder: Rust keeps the canonical array when no
            // configured scheme applies, so this must not throw "no encoder for dtype"
            long[] values = {1L, 2L, 3L};
            List<EncodingEncoder> floatOnly = List.of(new AlpEncodingEncoder());
            CascadingCompressor sut = new CascadingCompressor(floatOnly);

            // When
            EncodeResult result = sut.encode(DTypes.I64, values,
                    EncodeContext.ofDepth(3, Arena.ofAuto(), toRegistry(floatOnly)));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
        }

        private boolean containsEncoding(EncodeNode node, EncodingId id) {
            if (node.encodingId().equals(id)) {
                return true;
            }
            for (EncodeNode child : node.children()) {
                if (containsEncoding(child, id)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Nested
    class ChildNodeStats {

        @Test
        void dictChildren_carryTheirBoundsAndNullCount() {
            // Given
            int[] values = new int[2048];
            for (int i = 0; i < values.length; i++) {
                values[i] = (i % 10) * 1000;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.I32, values, ctx(3));

            // Then — the dict itself passes nothing on; its codes and its values are arrays of their own
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_DICT);
            assertThat(result.rootNode().stats().isEmpty()).isTrue();
            NodeStats codes = result.rootNode().children()[0].stats();
            assertThat(codes.min()).isEqualTo(ProtoScalarValue.ofUint64Value(0L));
            assertThat(codes.max()).isEqualTo(ProtoScalarValue.ofUint64Value(9L));
            assertThat(codes.nullCount()).isZero();
            assertThat(codes.isConstant()).isFalse();
            NodeStats distinct = result.rootNode().children()[1].stats();
            assertThat(distinct.min()).isEqualTo(ProtoScalarValue.ofInt64Value(0L));
            assertThat(distinct.max()).isEqualTo(ProtoScalarValue.ofInt64Value(9000L));
            assertThat(distinct.nullCount()).isZero();
        }

        static Stream<Arguments> boundedColumns() {
            int rows = 4096;
            int[] small = new int[rows];
            long[] smallLongs = new long[rows];
            short[] smallShorts = new short[rows];
            boolean[] everySeventhNull = new boolean[rows];
            for (int i = 0; i < rows; i++) {
                small[i] = (i * 7) % 16;
                smallLongs[i] = (i * 13L) % 50;
                smallShorts[i] = (short) ((i * 11) % 200);
                everySeventhNull[i] = i % 7 != 0;
            }
            return Stream.of(
                    Arguments.of("i32", new DType.Primitive(PType.I32, false), small),
                    Arguments.of("i32 with nulls", new DType.Primitive(PType.I32, true),
                            new NullableData(small, everySeventhNull)),
                    Arguments.of("u16", new DType.Primitive(PType.U16, false), smallShorts),
                    Arguments.of("u64 with nulls", new DType.Primitive(PType.U64, true),
                            new NullableData(smallLongs, everySeventhNull)),
                    Arguments.of("i64", new DType.Primitive(PType.I64, false), smallLongs));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("boundedColumns")
        void integerColumn_rootCarriesTheBoundsOfItsValidValues(String name, DType dtype, Object data) {
            // Given
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);
            MinMax expected = ZoneMapStats.of(dtype, data);

            // When
            EncodeResult result = sut.encode(dtype, data, ctx(3));

            // Then the root node, a bit-packed array here, has the bounds a scan of the valid rows finds
            NodeStats root = result.rootNode().stats();
            assertThat(root.min()).isNotNull().isEqualTo(expected.min());
            assertThat(root.max()).isNotNull().isEqualTo(expected.max());
        }

        @Test
        void constantPrimitive_keptUncompressed_carriesOnlyTheConstantFlag() {
            // Given — two equal U8 values, as many bytes as the constant's proto scalar: Rust checks for
            // a constant before any other stat and keeps the array, so only that flag is cached on it
            // (#709: the patch values of a zone table's FSST lengths)
            List<EncodingEncoder> codecs = new ArrayList<>(ALL_CODECS);
            codecs.addFirst(new ConstantEncodingEncoder());
            CascadingCompressor sut = new CascadingCompressor(codecs);

            // When
            EncodeResult result = sut.encode(DTypes.U8, new byte[]{48, 48}, ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
            assertThat(result.rootNode().stats()).isEqualTo(CachedNodeStats.ofUncompressedConstant());
        }

        @Test
        void constantBoolColumn_staysABoolUntilTheConstantIsSmaller() {
            // Given — 16 rows pack into 2 bytes, as small as a constant; 17 rows pack into 3
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult small = sut.encode(DTypes.BOOL, new boolean[16], ctx(3));
            EncodeResult large = sut.encode(DTypes.BOOL, new boolean[17], ctx(3));

            // Then
            assertThat(small.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
            assertThat(large.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({
                // 4 runs of 1000: 500 bitmap bytes / (4 * 8.125)
                "runs of 1000, 1000, 0, vortex.runend",
                // 40 flips in 4000 rows: 500 / (40 * 4 + 2)
                "one in 100 true, 0, 100, vortex.sparse",
                // every other row: neither estimate beats the bitmap
                "alternating, 1, 0, vortex.bool"
        })
        void boolColumn_takesRustsBoolScheme(String name, int run, int every, String expected) {
            // Given: a non-null bool column; Rust's run-end and sparse schemes match it (#828),
            // where vortex-java kept every bool column a plain bitmap
            boolean[] bools = new boolean[4_000];
            for (int i = 0; i < bools.length; i++) {
                bools[i] = run > 0 ? (i / run) % 2 == 1 : i % every == 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.BOOL, bools,
                    EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.loadAll()));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.parse(expected));
        }

        @Test
        void boolColumn_staysABitmapWhenTheCandidateSetHasNoRunEnd() {
            // Given: long runs, but a candidate set without vortex.runend, as a ColumnEncoding or a
            // custom encoder list makes it; emitting it would break the caller's read registry
            boolean[] bools = new boolean[4_000];
            for (int i = 0; i < bools.length; i++) {
                bools[i] = (i / 1_000) % 2 == 1;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.BOOL, bools, ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
        }

        @Test
        void nullableIntegerValidity_isABoolChildCarryingTheValidCount() {
            // Given
            int[] values = new int[1024];
            boolean[] validity = new boolean[values.length];
            for (int i = 0; i < values.length; i++) {
                values[i] = i * 3;
                validity[i] = i % 5 != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Primitive(PType.I32, true), new NullableData(values, validity), ctx(0));

            // Then
            EncodeNode[] children = result.rootNode().children();
            EncodeNode bool = children[children.length - 1];
            assertThat(bool.encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
            assertThat(bool.stats()).isEqualTo(CachedNodeStats.ofValidity(validity));
        }

        @Test
        void nullableFloatValidity_isABoolChildCarryingTheValidCount() {
            // Given
            double[] values = new double[1024];
            boolean[] validity = new boolean[values.length];
            for (int i = 0; i < values.length; i++) {
                values[i] = i * 0.5;
                validity[i] = i % 7 != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Primitive(PType.F64, true), new NullableData(values, validity), ctx(0));

            // Then
            EncodeNode[] children = result.rootNode().children();
            EncodeNode bool = children[children.length - 1];
            assertThat(bool.encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
            assertThat(bool.stats()).isEqualTo(CachedNodeStats.ofValidity(validity));
        }

    }

    @Nested
    class TextCanonical {

        @Test
        void incompressibleUtf8_staysTheCanonicalVarBinView() {
            // Given — distinct random 8-byte strings: no scheme beats the 16-byte views
            Random random = new Random(3);
            String[] values = new String[2048];
            for (int i = 0; i < values.length; i++) {
                values[i] = Long.toString(random.nextLong() & 0xffffffffL, 36);
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.UTF8, values, ctx(0));

            // Then — Rust's `VarBinScheme` re-encodes binary only
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_VARBINVIEW);
        }

        @Test
        void varBinViewRoot_carriesTheFlagNullCountAndViewSize() {
            // Given
            Random random = new Random(3);
            String[] values = new String[2048];
            for (int i = 0; i < values.length; i++) {
                values[i] = Long.toString(random.nextLong() & 0xffffffffL, 36);
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(DTypes.UTF8, values, ctx(0));

            // Then — a 16-byte view per row, values of up to 12 bytes inline
            assertThat(result.rootNode().stats())
                    .isEqualTo(new NodeStats(null, null, false, null, null, 0L, 2048L * 16, null));
        }
    }

    @Nested
    class RoundTrip {

        @Test
        void alpBitpacked_f64() {
            // Given
            double[] values = new double[1024];
            for (int i = 0; i < values.length; i++) {
                values[i] = 150.0 + (i % 100) * 0.01;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            ReadRegistry registry = ReadRegistry.loadAll();
            EncodeResult result = sut.encode(DTypes.F64, values, EncodeContext.ofDepth(1, Arena.ofAuto(), toRegistry(ALL_CODECS)));
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, values.length, DTypes.F64, registry);
            DoubleArray decoded = (DoubleArray) registry.decode(decodeCtx);

            // Then
            for (int i = 0; i < values.length; i++) {
                assertThat(decoded.getDouble(i)).isEqualTo(values[i]);
            }
        }

        @Test
        void forBitpacked_i64() {
            // Given
            long[] values = new long[1024];
            for (int i = 0; i < values.length; i++) {
                values[i] = 1_000_000L + (i % 200);
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            ReadRegistry registry = ReadRegistry.loadAll();
            EncodeResult result = sut.encode(DTypes.I64, values, EncodeContext.ofDepth(1, Arena.ofAuto(), toRegistry(ALL_CODECS)));
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, values.length, DTypes.I64, registry);
            LongArray decoded = (LongArray) registry.decode(decodeCtx);

            // Then
            for (int i = 0; i < values.length; i++) {
                assertThat(decoded.getLong(i)).isEqualTo(values[i]);
            }
        }

        @Test
        void dictBitpacked_i32() {
            // Given
            int[] values = new int[2048];
            for (int i = 0; i < values.length; i++) {
                values[i] = i % 10;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            ReadRegistry registry = ReadRegistry.loadAll();
            EncodeResult result = sut.encode(DTypes.I32, values, EncodeContext.ofDepth(1, Arena.ofAuto(), toRegistry(ALL_CODECS)));
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, values.length, DTypes.I32, registry);
            io.github.dfa1.vortex.reader.array.IntArray decoded =
                    (io.github.dfa1.vortex.reader.array.IntArray) registry.decode(decodeCtx);

            // Then
            for (int i = 0; i < values.length; i++) {
                assertThat(decoded.getInt(i)).isEqualTo(values[i]);
            }
        }
    }

    /// Property-based `decode(cascadeEncode(x)) == x` over the full writer codec set.
    ///
    /// Unlike the fixed-array cases above, these run the real encoder-selection +
    /// nesting machinery against seeded-random arrays at every depth 0..3, so a
    /// regression in any codec's cascade interaction (FoR→Bitpacked, Dict→Bitpacked,
    /// ALP→FoR→Bitpacked, RLE/Sparse fallbacks) surfaces as a lossy round-trip.
    /// Floats use ±0-collapse canonicalization to tolerate the ALP family, matching
    /// the convention in `RoundTripPropertyTest`.
    @Nested
    class RoundTripProperty {

        /// Realistic cascade: terminal `Primitive` plus every lossless transform a
        /// primitive column can pick. Order is irrelevant — the compressor competes them.
        private final List<EncodingEncoder> codecs = List.of(
                new AlpEncodingEncoder(), new FrameOfReferenceEncodingEncoder(),
                new DeltaEncodingEncoder(), new ZigZagEncodingEncoder(),
                new DictEncodingEncoder(), new BitpackedEncodingEncoder(),
                new ConstantEncodingEncoder(), new RleEncodingEncoder(),
                new RunEndEncodingEncoder(), new SparseEncodingEncoder(),
                new PcoEncodingEncoder(), new PrimitiveEncodingEncoder());

        private final ReadRegistry readRegistry = ReadRegistry.loadAll();

        private Array roundTrip(DType dtype, Object values, int n, int depth) {
            CascadingCompressor sut = new CascadingCompressor(codecs);
            EncodeContext encodeCtx = EncodeContext.ofDepth(depth, Arena.ofAuto(), toRegistry(codecs));
            EncodeResult result = sut.encode(dtype, values, encodeCtx);
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, n, dtype, readRegistry);
            return readRegistry.decode(decodeCtx);
        }

        @ParameterizedTest
        @MethodSource("intArrays")
        void int32_lossless_atEveryDepth(int[] data) {
            for (int depth = 0; depth <= 3; depth++) {
                IntArray decoded = (IntArray) roundTrip(DTypes.I32, data, data.length, depth);
                for (int i = 0; i < data.length; i++) {
                    assertThat(decoded.getInt(i)).as("depth %d index %d", depth, i).isEqualTo(data[i]);
                }
            }
        }

        @ParameterizedTest
        @MethodSource("longArrays")
        void int64_lossless_atEveryDepth(long[] data) {
            for (int depth = 0; depth <= 3; depth++) {
                LongArray decoded = (LongArray) roundTrip(DTypes.I64, data, data.length, depth);
                for (int i = 0; i < data.length; i++) {
                    assertThat(decoded.getLong(i)).as("depth %d index %d", depth, i).isEqualTo(data[i]);
                }
            }
        }

        @ParameterizedTest
        @MethodSource("doubleArrays")
        void f64_bitExact_atEveryDepth(double[] data) {
            for (int depth = 0; depth <= 3; depth++) {
                DoubleArray decoded = (DoubleArray) roundTrip(DTypes.F64, data, data.length, depth);
                for (int i = 0; i < data.length; i++) {
                    assertThat(canon(decoded.getDouble(i))).as("depth %d index %d", depth, i).isEqualTo(canon(data[i]));
                }
            }
        }

        @ParameterizedTest
        @MethodSource("floatArrays")
        void f32_bitExact_atEveryDepth(float[] data) {
            for (int depth = 0; depth <= 3; depth++) {
                FloatArray decoded = (FloatArray) roundTrip(DTypes.F32, data, data.length, depth);
                for (int i = 0; i < data.length; i++) {
                    assertThat(canon(decoded.getFloat(i))).as("depth %d index %d", depth, i).isEqualTo(canon(data[i]));
                }
            }
        }

        // ── ±0-collapse canonicalization (matches the ALP family) ───────────────

        private static long canon(double d) {
            return d == 0.0 ? 0L : Double.doubleToRawLongBits(d);
        }

        private static int canon(float f) {
            return f == 0.0f ? 0 : Float.floatToRawIntBits(f);
        }

        // ── generators (seeded) ─────────────────────────────────────────────────
        //
        // Distributions chosen so the cascade reaches each codec: constant runs
        // (Constant/RLE), low cardinality (Dict), tight clusters (FoR/Bitpacked),
        // monotone (Delta), and full-range (forces Primitive/Pco fallback).

        static Stream<int[]> intArrays() {
            Random rng = new Random(0xCA5CADEL);
            Stream.Builder<int[]> b = Stream.builder();
            b.add(new int[]{0});
            b.add(new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE, 0, -1, 1});
            for (int n = 0; n < 40; n++) {
                int len = 1 + rng.nextInt(300);
                int[] a = new int[len];
                int mode = rng.nextInt(5);
                int constant = rng.nextInt();
                for (int i = 0; i < len; i++) {
                    a[i] = switch (mode) {
                        case 0 -> constant;                       // all-equal: Constant
                        case 1 -> rng.nextInt(8);                 // low cardinality: Dict
                        case 2 -> 1_000_000 + rng.nextInt(256);   // tight cluster: FoR + Bitpacked
                        case 3 -> i;                              // monotone: Delta
                        default -> rng.nextInt();                 // full-range: fallback
                    };
                }
                b.add(a);
            }
            return b.build();
        }

        static Stream<long[]> longArrays() {
            Random rng = new Random(0xCA5CADFL);
            Stream.Builder<long[]> b = Stream.builder();
            b.add(new long[]{0L});
            b.add(new long[]{Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L, 1L});
            for (int n = 0; n < 40; n++) {
                int len = 1 + rng.nextInt(300);
                long[] a = new long[len];
                int mode = rng.nextInt(5);
                long constant = rng.nextLong();
                for (int i = 0; i < len; i++) {
                    a[i] = switch (mode) {
                        case 0 -> constant;
                        case 1 -> rng.nextInt(8);
                        case 2 -> 1_000_000_000_000L + rng.nextInt(256);
                        case 3 -> i;
                        default -> rng.nextLong();
                    };
                }
                b.add(a);
            }
            return b.build();
        }

        static Stream<double[]> doubleArrays() {
            Random rng = new Random(0xCA5CD64L);
            Stream.Builder<double[]> b = Stream.builder();
            b.add(new double[]{0.0});
            b.add(new double[]{0.0, -0.0, 1.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY, Double.MIN_VALUE, Double.MAX_VALUE});
            for (int n = 0; n < 40; n++) {
                int len = 1 + rng.nextInt(300);
                double[] a = new double[len];
                int mode = rng.nextInt(4);
                double constant = rng.nextGaussian();
                for (int i = 0; i < len; i++) {
                    a[i] = switch (mode) {
                        case 0 -> constant;                        // Constant/RLE
                        case 1 -> 100.0 + (i % 50) * 0.01;         // ALP-friendly decimals
                        case 2 -> Double.longBitsToDouble(rng.nextLong()); // arbitrary bits: fallback
                        default -> rng.nextGaussian() * Math.pow(10, rng.nextInt(20) - 10);
                    };
                }
                b.add(a);
            }
            return b.build();
        }

        static Stream<float[]> floatArrays() {
            Random rng = new Random(0xCA5CF32L);
            Stream.Builder<float[]> b = Stream.builder();
            b.add(new float[]{0.0f});
            b.add(new float[]{0.0f, -0.0f, 1.0f, -1.0f, Float.NaN, Float.POSITIVE_INFINITY,
                    Float.NEGATIVE_INFINITY, Float.MIN_VALUE, Float.MAX_VALUE});
            for (int n = 0; n < 40; n++) {
                int len = 1 + rng.nextInt(300);
                float[] a = new float[len];
                int mode = rng.nextInt(4);
                float constant = (float) rng.nextGaussian();
                for (int i = 0; i < len; i++) {
                    a[i] = switch (mode) {
                        case 0 -> constant;
                        case 1 -> 100.0f + (i % 50) * 0.01f;
                        case 2 -> Float.intBitsToFloat(rng.nextInt());
                        default -> (float) (rng.nextGaussian() * Math.pow(10, rng.nextInt(12) - 6));
                    };
                }
                b.add(a);
            }
            return b.build();
        }
    }

    /// A nullable integer keeps its validity in the encoding that stores the values, as Rust's
    /// arrays do (#604), so each case checks the tree Rust writes and that the nulls decode.
    @Nested
    class NullableInteger {

        private static final DType I32 = new DType.Primitive(PType.I32, true);

        /// The integer schemes of Rust's default compressor (no Pco or Zstd).
        private final CascadingCompressor sut = new CascadingCompressor(List.of(
                new ConstantEncodingEncoder(), new FrameOfReferenceEncodingEncoder(), new ZigZagEncodingEncoder(),
                new RunEndEncodingEncoder(), new RleEncodingEncoder(), new SparseEncodingEncoder(),
                new SequenceEncodingEncoder(), new BitpackedEncodingEncoder(), new PrimitiveEncodingEncoder()));

        @Test
        void smallValues_bitPackedWithTheBitmapAsLastChild() {
            // Given — 4 bits a row, a null every 7th: Rust bit-packs and keeps the bitmap on it
            NullableData data = nullable(4096, i -> i % 16, i -> i % 7 == 0);

            // When
            EncodeResult result = sut.encode(I32, data, EncodeTestHelper.cascadingCtx());

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.FASTLANES_BITPACKED);
            assertThat(root.children()[root.children().length - 1].encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
            assertDecodes(result, data);
        }

        @Test
        void noNull_writtenWithoutValidity() {
            // Given — nullable, but no row is null: Rust imports it as all-valid and stores no bitmap
            NullableData data = nullable(4096, i -> i % 16, _ -> false);

            // When
            EncodeResult result = sut.encode(I32, data, EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.FASTLANES_BITPACKED);
            assertThat(result.rootNode().children()).isEmpty();
        }

        @Test
        void validRowsOneValue_constantMaskedByAPlainBitmap() {
            // Given — the compressor's own constant check, before any scheme (Rust compress_constant)
            NullableData data = nullable(4096, _ -> 42, i -> i % 7 == 0);

            // When
            EncodeResult result = sut.encode(I32, data, EncodeTestHelper.cascadingCtx());

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            assertThat(root.children()).extracting(EncodeNode::encodingId)
                    .containsExactly(EncodingId.VORTEX_CONSTANT, EncodingId.VORTEX_BOOL);
            assertDecodes(result, data);
        }

        @Test
        void everyRowNull_nullConstant() {
            // Given
            NullableData data = nullable(4096, i -> i, _ -> true);

            // When
            EncodeResult result = sut.encode(I32, data, EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
            assertThat(result.rootNode().children()).isEmpty();
        }

        @Test
        void largeOffset_forPassesTheBitmapToTheBitPackedResiduals() {
            // Given — 10-bit residuals over a 1e9 reference
            NullableData data = nullable(4096, i -> 1_000_000_000 + i % 1000, i -> i % 7 == 0);

            // When
            EncodeResult result = sut.encode(I32, data, EncodeTestHelper.cascadingCtx());

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.FASTLANES_FOR);
            EncodeNode packed = root.children()[0];
            assertThat(packed.encodingId()).isEqualTo(EncodingId.FASTLANES_BITPACKED);
            assertThat(packed.children()[packed.children().length - 1].encodingId())
                    .isEqualTo(EncodingId.VORTEX_BOOL);
            assertDecodes(result, data);
        }

        @Test
        void nullRuns_runEndValuesKeepTheBitmap() {
            // Given — runs of 200, every 4th run null: a null run is one more run, invalid
            NullableData data = nullable(4096, i -> (i / 200) * 1_000_003, i -> (i / 200) % 4 == 0);

            // When
            EncodeResult result = sut.encode(I32, data, EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_RUNEND);
            assertDecodes(result, data);
        }

        /// 95% null: Rust's sparse stores only the valid rows, under a null fill. Where the edition
        /// allows `vortex.patched.integer` (here, the guard off), Rust 0.97's refine writes them
        /// around a null constant instead.
        @ParameterizedTest(name = "patched allowed: {0}")
        @ValueSource(booleans = {false, true})
        void mostlyNull_sparseWithANullFill(boolean patchedAllowed) {
            // Given
            NullableData data = nullable(4096, i -> i * 7, i -> i % 20 != 0);
            Set<EncodingId> excluded = patchedAllowed ? Set.of() : Set.of(EncodingId.VORTEX_PATCHED_INTEGER);
            EncodeContext ctx = EncodeContext.ofDepth(3, Arena.ofAuto(), WriteRegistry.loadAll(), excluded);

            // When
            EncodeResult result = sut.encode(I32, data, ctx);

            // Then
            EncodingId expected = patchedAllowed ? EncodingId.VORTEX_PATCHED_INTEGER : EncodingId.VORTEX_SPARSE;
            assertThat(result.rootNode().encodingId()).isEqualTo(expected);
            assertDecodes(result, data);
        }

        private static NullableData nullable(int n, java.util.function.IntUnaryOperator value,
                                             java.util.function.IntPredicate isNull) {
            int[] values = new int[n];
            boolean[] validity = new boolean[n];
            for (int i = 0; i < n; i++) {
                validity[i] = !isNull.test(i);
                values[i] = validity[i] ? value.applyAsInt(i) : 0;
            }
            return new NullableData(values, validity);
        }

        private static void assertDecodes(EncodeResult result, NullableData expected) {
            ReadRegistry readRegistry = ReadRegistry.loadAll();
            int n = expected.length();
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, n, I32, readRegistry);
            MaskedArray decoded = (MaskedArray) readRegistry.decode(decodeCtx);
            IntArray values = (IntArray) decoded.inner();
            int[] expectedValues = (int[]) expected.values();
            for (int i = 0; i < n; i++) {
                assertThat(decoded.isValid(i)).as("validity of row %d", i).isEqualTo(expected.validity()[i]);
                if (expected.validity()[i]) {
                    assertThat(values.getInt(i)).as("row %d", i).isEqualTo(expectedValues[i]);
                }
            }
        }
    }

    /// A winner is kept only when it comes out smaller than the array, as Rust's
    /// `choose_and_compress` accepts it: the sample alone can favor a scheme the full array does
    /// not.
    @Nested
    class Acceptance {

        @Test
        void bitPackingPaddedPastTheRawSize_keepsTheArrayCanonical() {
            // Given — 1500 u16 values of 15 bits: a 1024-row sample packs to 1920 of 2048 bytes and
            // picks bit-packing, but the full array pads to 2048 values, 3840 bytes over its 3000
            short[] values = new short[1500];
            for (int i = 0; i < values.length; i++) {
                values[i] = (short) (i * 21);
            }
            DType u16 = new DType.Primitive(PType.U16, false);
            CascadingCompressor sut = new CascadingCompressor(
                    List.of(new BitpackedEncodingEncoder(), new PrimitiveEncodingEncoder()));

            // When
            EncodeResult result = sut.encode(u16, values, EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
        }

        @Test
        void forOverAFewValues_keepsTheArrayCanonical() {
            // Given — a zone table's null counts: FoR wins on its estimate, but bit-packing the
            // residuals pads 4 values to a 1024-value block, past the 32 raw bytes
            long[] values = {4681, 4681, 4681, 4682};
            DType u64 = new DType.Primitive(PType.U64, false);
            CascadingCompressor sut = new CascadingCompressor(List.of(new FrameOfReferenceEncodingEncoder(),
                    new BitpackedEncodingEncoder(), new PrimitiveEncodingEncoder()));

            // When
            EncodeResult result = sut.encode(u64, values, EncodeTestHelper.cascadingCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_PRIMITIVE);
        }
    }

    @Nested
    class NullableStructField {

        @Test
        void nullableUtf8Field_routesThroughMaskedEncoding_notCastException() {
            // Given — a struct field carrying NullableData (nullable Utf8), matching Raincloud
            // ultrachat-200k's "messages: LIST<STRUCT{content: string?, role: string?}>" once the
            // outer nullable-list-element fix (ListEncodingEncoder) reaches this struct's own
            // field encoding under cascading. Before this fix, encodeStruct called encodeWithCtx
            // directly on the field's NullableData; for a Utf8 field that lands in
            // VarBinEncodingEncoder, which casts data straight to String[] — ClassCastException.
            // Two fields (not one): StructEncodingDecoder unwraps a single-field struct dtype
            // straight to the field's own array, which would sidestep the StructArray assertion
            // below without exercising anything different from the Leaf-level tests.
            DType.Struct dtype = new DType.Struct(
                    List.of(ColumnName.of("content"), ColumnName.of("role")),
                    List.of(new DType.Utf8(true), new DType.Utf8(false)),
                    false);
            StructData data = new StructData(List.of(
                    new NullableData(new String[]{"a", null, "c"}, new boolean[]{true, false, true}),
                    new String[]{"user", "assistant", "user"}));
            List<EncodingEncoder> codecs = List.of(new VarBinEncodingEncoder());
            CascadingCompressor sut = new CascadingCompressor(codecs);
            EncodeContext encodeCtx = EncodeContext.ofDepth(1, Arena.ofAuto(), toRegistry(codecs));
            ReadRegistry readRegistry = ReadRegistry.loadAll();

            // When
            EncodeResult result = sut.encode(dtype, data, encodeCtx);
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, 3, dtype, readRegistry);
            StructArray decoded = (StructArray) readRegistry.decode(decodeCtx);

            // Then
            MaskedArray field = (MaskedArray) decoded.field(0);
            VarBinArray values = (VarBinArray) field.inner();
            assertThat(values.getString(0)).isEqualTo("a");
            assertThat(field.isValid(1)).isFalse();
            assertThat(values.getString(2)).isEqualTo("c");
        }
    }

    /// Rust's `compress_canonical` keeps an extension scheme only when it is strictly smaller than
    /// the storage compressed under `vortex.ext` (#634): a timestamp splits into datetimeparts on a
    /// real chunk but stays plain storage on a few rows, such as a zone-stats table's bounds.
    @Nested
    class Extension {

        private static final DType.Extension TS = TimestampDtype.of(TimeUnit.Microseconds, null, false);
        private static final List<EncodingEncoder> CODECS = List.of(
                new DateTimePartsEncodingEncoder(), new ExtEncodingEncoder(), new ConstantEncodingEncoder(),
                new FrameOfReferenceEncodingEncoder(), new BitpackedEncodingEncoder(), new PrimitiveEncodingEncoder());

        /// Four zone bounds a day apart, late in the day and with sub-second jitter: U16 days plus
        /// U32 seconds and U32 microseconds are 40 B against 32 B of i64 storage.
        private static final long[] ZONE_BOUNDS = {
                1_704_067_200_000_000L + 80_000_000_123L, 1_704_153_600_000_000L + 80_001_456_789L,
                1_704_240_000_000_000L + 80_002_789_012L, 1_704_326_400_000_000L + 80_003_999_999L};

        private static EncodeContext extCtx() {
            return EncodeContext.ofDepth(3, Arena.ofAuto(), toRegistry(CODECS));
        }

        @Test
        void manyRowsInOneDay_keepsDatetimeparts() {
            // Given — one row a second over 4096 s: constant days and subseconds, 12-bit seconds,
            // against 32-bit offsets of i64 storage
            long[] micros = new long[4096];
            for (int i = 0; i < micros.length; i++) {
                micros[i] = 1_704_067_200_000_000L + i * 1_000_000L;
            }
            CascadingCompressor sut = new CascadingCompressor(CODECS);

            // When
            EncodeResult result = sut.encode(TS, micros, extCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_DATETIMEPARTS);
        }

        /// Rust's `choose_and_compress` keeps a winner picked on the sample only when its full
        /// output comes out below the canonical size (`accepted`). Here the sampled rows are a day
        /// apart at one time of day, so the parts win the sample, while every other row is a random
        /// 63-bit value whose parts take 64 bits or more: the full output must fall back to storage.
        @Test
        void schemeWinsSampleButNotFullColumn_fallsBackToStorage() {
            // Given
            int n = 65_536;
            EncodeContext ctx = extCtx();
            long[] positions = new long[n];
            for (int i = 0; i < n; i++) {
                positions[i] = i;
            }
            long[] sampled = (long[]) CascadingCompressor.stratifiedSample(
                    positions, CascadingCompressor.sampleSize(n, ctx), ctx.sampleSeed());
            java.util.Random random = new java.util.Random(42);
            long[] micros = new long[n];
            for (int i = 0; i < n; i++) {
                micros[i] = random.nextLong() >>> 1;
            }
            for (int k = 0; k < sampled.length; k++) {
                micros[(int) sampled[k]] = 1_704_067_200_000_000L + k * 86_400_000_000L;
            }
            CascadingCompressor sut = new CascadingCompressor(CODECS);

            // When
            EncodeResult result = sut.encode(TS, micros, ctx);

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_EXT);
        }

        @Test
        void zoneBounds_keepPlainStorage() {
            // Given
            CascadingCompressor sut = new CascadingCompressor(CODECS);

            // When
            EncodeResult result = sut.encode(TS, ZONE_BOUNDS, extCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_EXT);
        }

        @Test
        void preSplitCarrier_comparesAgainstItsTimestamps() {
            // Given — the Parquet importer's carrier, which vortex.ext cannot take as storage
            CascadingCompressor sut = new CascadingCompressor(CODECS);

            // When
            EncodeResult result = sut.encode(TS, new DateTimePartsData(ZONE_BOUNDS, false), extCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_EXT);
        }

        /// Rust checks an extension array for a constant before any scheme (#849): a constant that
        /// pays is a bare `vortex.constant`, one that does not (one row) is left to its storage, so
        /// `vortex.datetimeparts` never competes. The Parquet importer's carrier takes the same
        /// path, unwrapped to its timestamps.
        @ParameterizedTest(name = "{0} rows, carrier {1}")
        @CsvSource({"1, false, vortex.ext", "1, true, vortex.ext", "5000, false, vortex.constant",
                "5000, true, vortex.constant"})
        void constantTimestamp_isCheckedBeforeDatetimeparts(int rows, boolean carrier, String expected) {
            // Given
            long[] micros = new long[rows];
            Arrays.fill(micros, ZONE_BOUNDS[0]);
            Object data = carrier ? new DateTimePartsData(micros, false) : micros;
            CascadingCompressor sut = new CascadingCompressor(CODECS);

            // When
            EncodeResult result = sut.encode(TS, data, extCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.parse(expected));
            assertThat(result.rootNode().children()).noneMatch(
                    child -> child.encodingId().equals(EncodingId.VORTEX_DATETIMEPARTS));
        }

        @Test
        void nullableConstantTimestamp_isAMaskedConstantWithNoExt() {
            // Given — valid rows all one value, every 10th row null
            long[] micros = new long[5000];
            boolean[] validity = new boolean[micros.length];
            Arrays.fill(micros, ZONE_BOUNDS[0]);
            for (int i = 0; i < validity.length; i++) {
                validity[i] = i % 10 != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(CODECS);

            // When
            EncodeResult result = sut.encode(TimestampDtype.of(TimeUnit.Microseconds, null, true),
                    new NullableData(micros, validity), extCtx());

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            assertThat(result.rootNode().children()[0].encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        }

        /// #861: at depth 1 the storage child ran with the cascade exhausted and missed the masked
        /// constant (`vortex.ext(vortex.dict(...))`); Rust compresses it from a fresh root.
        @Test
        void nullableConstantTimestamp_atDepthOne_isStillAMaskedConstant() {
            // Given
            long[] micros = new long[5000];
            boolean[] validity = new boolean[micros.length];
            Arrays.fill(micros, ZONE_BOUNDS[0]);
            for (int i = 0; i < validity.length; i++) {
                validity[i] = i % 10 != 0;
            }
            List<EncodingEncoder> codecs = new ArrayList<>(CODECS);
            codecs.add(new DictEncodingEncoder());
            CascadingCompressor sut = new CascadingCompressor(codecs);

            // When
            EncodeResult result = sut.encode(TimestampDtype.of(TimeUnit.Microseconds, null, true),
                    new NullableData(micros, validity), EncodeContext.ofDepth(1, Arena.ofAuto(), toRegistry(codecs)));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            assertThat(result.rootNode().children()[0].encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        }
    }

    @Nested
    class NullableBoolsAndFixedSizeLists {

        @Test
        void nullableBool_isABoolWithItsValidityAsAChild() {
            // Given — every 3rd row null and the values alternating: no constant, and no bool
            // scheme takes a nullable array in Rust, so it stays a vortex.bool (#854)
            int rows = 1_000;
            boolean[] values = new boolean[rows];
            boolean[] validity = new boolean[rows];
            for (int i = 0; i < rows; i++) {
                values[i] = i % 2 == 0;
                validity[i] = i % 3 != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Bool(true), new NullableData(values, validity), ctx(3));

            // Then — no bounds from the filler under the nulls (the review of #854 saw min=false
            // from them): the writer bounds the valid rows itself
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
            assertThat(root.children()).hasSize(1);
            assertThat(result.statsMin()).isNull();
            assertThat(result.statsMax()).isNull();
        }

        @ParameterizedTest(name = "{0} rows")
        @ValueSource(ints = {10, 1_000})
        void nullableBoolBitmapWithoutANull_isDroppedFromSeventeenRows(int rows) {
            // Given — all valid and all true. The writer drops a batch's validity without a null
            // where it enters, so a bitmap here is Rust's, cut from a batch with nulls elsewhere:
            // from 17 rows it compresses to constant(true), which Rust reads as all valid, and the
            // values are a bare constant; below, the bitmap is kept (#856)
            boolean[] values = new boolean[rows];
            boolean[] validity = new boolean[rows];
            Arrays.fill(values, true);
            Arrays.fill(validity, true);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Bool(true), new NullableData(values, validity), ctx(3));

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(rows > 16 ? EncodingId.VORTEX_CONSTANT : EncodingId.VORTEX_BOOL);
            assertThat(root.children()).hasSize(rows > 16 ? 0 : 1);
        }

        @Test
        void nullableBoolOfOneValidValueBelowSeventeenRows_staysABool() {
            // Given — 10 rows: the 2-byte bitmap of values is no bigger than the constant
            boolean[] values = new boolean[10];
            boolean[] validity = new boolean[10];
            Arrays.fill(values, true);
            for (int i = 0; i < 10; i++) {
                validity[i] = i % 3 != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Bool(true), new NullableData(values, validity), ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
            assertThat(result.rootNode().children()).hasSize(1);
        }

        @Test
        void nullableBoolOfOneValidValue_isAMaskedConstant() {
            // Given — the valid rows all true: Rust's constant check takes it, the constant being
            // smaller than the 125-byte bitmap of values
            int rows = 1_000;
            boolean[] values = new boolean[rows];
            boolean[] validity = new boolean[rows];
            for (int i = 0; i < rows; i++) {
                values[i] = true;
                validity[i] = i % 3 != 0;
            }
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Bool(true), new NullableData(values, validity), ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_MASKED);
            assertThat(result.rootNode().children()[0].encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        }

        @Test
        void allNullBool_isANullConstant() {
            // Given
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.Bool(true),
                    new NullableData(new boolean[100], new boolean[100]), ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
        }

        @Test
        void nullableFixedSizeList_keepsItsValidityAsAChild() throws IOException {
            // Given — pairs of doubles, every 4th list null
            int rows = 500;
            double[] elements = new double[rows * 2];
            boolean[] validity = new boolean[rows];
            for (int i = 0; i < rows; i++) {
                elements[i * 2] = i * 0.5;
                elements[i * 2 + 1] = i * 1.5;
                validity[i] = i % 4 != 0;
            }
            DType dtype = new DType.FixedSizeList(DTypes.F64, 2, true);
            List<EncodingEncoder> codecs = new ArrayList<>(ALL_CODECS);
            codecs.add(new FixedSizeListEncodingEncoder());
            CascadingCompressor sut = new CascadingCompressor(codecs);

            // When
            EncodeResult result = sut.encode(dtype,
                    new NullableData(new FixedSizeListData(elements, rows), validity), ctx(3));

            // Then — Rust's FixedSizeListArray holds its own validity, never under vortex.masked,
            // and its elements are compressed like a column of their own (#855)
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_FIXED_SIZE_LIST);
            assertThat(root.children()).hasSize(2);
            assertThat(root.children()[0].encodingId()).isNotEqualTo(EncodingId.VORTEX_PRIMITIVE);

            // And it reads back
            ReadRegistry registry = ReadRegistry.loadAll();
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, rows, dtype, registry);
            assertThat(registry.decode(decodeCtx).length()).isEqualTo(rows);
        }

        /// Rust's `FixedSizeListSparseScheme`: random longs compress to nothing, so on a mostly-null
        /// list only dropping the null rows saves bytes, and the sparse array of the valid rows wins.
        /// The elements nullable too exercises the row selection on their own validity.
        @ParameterizedTest(name = "nullable elements: {0}")
        @ValueSource(booleans = {false, true})
        void mostlyNullFixedSizeList_isSparse(boolean nullableElements) {
            // Given
            int rows = 4_000;
            NullableData data = mostlyNullLongPairs(rows, nullableElements);
            DType dtype = new DType.FixedSizeList(new DType.Primitive(PType.I64, nullableElements), 2, true);
            CascadingCompressor sut = new CascadingCompressor(WITH_SPARSE);

            // When
            EncodeResult result = sut.encode(dtype, data, sparseCtx(3));

            // Then — the positions child first, then the valid rows as a list of their own
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_SPARSE);
            assertThat(root.children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_FIXED_SIZE_LIST);
            ReadRegistry registry = ReadRegistry.loadAll();
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, rows, dtype, registry);
            assertThat(registry.decode(decodeCtx).length()).isEqualTo(rows);
        }

        /// Without `vortex.sparse` (an edition or override barring it) or below the cascade, the list
        /// stays dense.
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"sparse excluded", "depth 0"})
        void mostlyNullFixedSizeList_staysDense_whenSparseIsNotACandidate(String why) {
            // Given
            int rows = 4_000;
            NullableData data = mostlyNullLongPairs(rows, false);
            DType dtype = new DType.FixedSizeList(DTypes.I64, 2, true);
            EncodeContext ctx = why.equals("depth 0") ? sparseCtx(0) : sparseCtx(3).withExcluded(EncodingId.VORTEX_SPARSE);
            CascadingCompressor sut = new CascadingCompressor(WITH_SPARSE);

            // When
            EncodeResult result = sut.encode(dtype, data, ctx);

            // Then
            assertThat(result.rootNode().encodingId()).isNotEqualTo(EncodingId.VORTEX_SPARSE);
        }

        @Test
        void fixedSizeList_compressesItsElements() {
            // Given — small integers in triples: bit-packing beats the plain 8-byte elements
            int rows = 1_000;
            long[] elements = new long[rows * 3];
            for (int i = 0; i < elements.length; i++) {
                elements[i] = i % 100;
            }
            DType dtype = new DType.FixedSizeList(DTypes.I64, 3, false);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(dtype, new FixedSizeListData(elements, rows), ctx(3));

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_FIXED_SIZE_LIST);
            assertThat(root.children()[0].encodingId()).isNotEqualTo(EncodingId.VORTEX_PRIMITIVE);
        }
    }

    @Nested
    class Lists {

        @Test
        void nullableList_keepsValidityAsAChild_andCompressesItsOffsets() {
            // Given — 2,000 lists of 4 elements, every 7th null (a null list holds no elements): the
            // offsets are a stride of 4 broken by the nulls, a shape every integer scheme beats plain
            int rows = 2_000;
            long[] offsets = new long[rows + 1];
            boolean[] validity = new boolean[rows];
            long[] flat = new long[rows * 4];
            int n = 0;
            for (int i = 0; i < rows; i++) {
                validity[i] = i % 7 != 0;
                if (validity[i]) {
                    for (int k = 0; k < 4; k++) {
                        flat[n++] = i * 10L + k;
                    }
                }
                offsets[i + 1] = n;
            }
            DType.List dtype = new DType.List(DTypes.I64, true);
            ListData list = new ListData(java.util.Arrays.copyOf(flat, n), offsets, rows);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(dtype, new NullableData(list, validity), ctx(3));

            // Then — a list with elements, offsets and validity children, and no masked wrapper (#648)
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_LIST);
            assertThat(root.children()).hasSize(3);
            assertThat(root.children()[1].encodingId()).isNotEqualTo(EncodingId.VORTEX_PRIMITIVE);
            assertThat(encodingIds(root)).doesNotContain(EncodingId.VORTEX_MASKED);

            // And it is smaller than the plain encoder's list: 8-byte offsets and a masked bitmap
            EncodeResult plain = new ListEncodingEncoder().encode(dtype, list, ctx(0));
            assertThat(bytes(result)).isLessThan(bytes(plain));

            // And the column reads back, nulls included
            ReadRegistry registry = ReadRegistry.loadAll();
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, rows, dtype, registry);
            MaskedArray decoded = (MaskedArray) registry.decode(decodeCtx);
            ListArray inner = (ListArray) decoded.inner();
            LongArray decodedOffsets = (LongArray) inner.offsets();
            for (int i = 0; i < rows; i++) {
                assertThat(decoded.isValid(i)).isEqualTo(validity[i]);
                assertThat(decodedOffsets.getLong(i + 1)).isEqualTo(offsets[i + 1]);
            }
        }

        @Test
        void nullableListView_compressesItsChildren_asRust() throws IOException {
            // Given — 2,000 lists of up to 3 nullable ints, every 5th list null: the offsets fit in
            // u16 and the sizes in u8, which Rust's compress_list_view_array narrows to before it
            // compresses them; the elements keep their own validity (#851)
            int rows = 2_000;
            int[] offsets = new int[rows];
            int[] sizes = new int[rows];
            boolean[] validity = new boolean[rows];
            int[] values = new int[rows * 3];
            boolean[] valid = new boolean[rows * 3];
            int n = 0;
            for (int i = 0; i < rows; i++) {
                offsets[i] = n;
                validity[i] = i % 5 != 0;
                sizes[i] = validity[i] ? i % 4 : 0;
                for (int k = 0; k < sizes[i]; k++) {
                    values[n] = i + k;
                    valid[n++] = k != 1;
                }
            }
            DType.List dtype = new DType.List(new DType.Primitive(PType.I32, true), true);
            ListViewData view = new ListViewData(new NullableData(Arrays.copyOf(values, n), Arrays.copyOf(valid, n)),
                    offsets, sizes, rows);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(dtype, new NullableData(view, validity), ctx(3));

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_LISTVIEW);
            assertThat(root.children()).hasSize(4);
            assertThat(root.children()[1].encodingId()).isNotEqualTo(EncodingId.VORTEX_PRIMITIVE);
            assertThat(root.children()[2].encodingId()).isNotEqualTo(EncodingId.VORTEX_PRIMITIVE);
            assertThat(encodingIds(root)).doesNotContain(EncodingId.VORTEX_MASKED);
            var metadata = ProtoListViewMetadata.decode(root.metadata(), 0, root.metadata().byteSize());
            assertThat(metadata.elements_len()).isEqualTo(n);
            assertThat(metadata.offset_ptype().value()).isEqualTo(PType.U16.ordinal());
            assertThat(metadata.size_ptype().value()).isEqualTo(PType.U8.ordinal());

            // And the narrowed, compressed children read back
            ReadRegistry registry = ReadRegistry.loadAll();
            DecodeContext decodeCtx = DecodeTestHelper.toDecodeContext(result, rows, dtype, registry);
            assertThat(registry.decode(decodeCtx).length()).isEqualTo(rows);
        }

        @Test
        void nullableListViewReferencingNoElement_isWrittenAsAList() {
            // Given — two elements no row references: Rust's compact trims them, and
            // compress_canonical turns a list view without elements into a list, validity kept
            DType.List dtype = new DType.List(DTypes.I32, true);
            ListViewData view = new ListViewData(new int[]{5, 6}, new int[3], new int[3], 3);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(dtype, new NullableData(view, new boolean[]{true, false, true}), ctx(3));

            // Then
            assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_LIST);
            assertThat(result.rootNode().children()).hasSize(3);
        }

        @Test
        void listViewOfLists_countsItsElementsAsRows() {
            // Given — list elements are a ListData, which no Java array length counts (the review
            // of #851 crashed it with "Argument is not an array")
            DType.List inner = new DType.List(DTypes.I32, false);
            ListData elements = new ListData(new int[]{1, 2, 3}, new long[]{0, 1, 3}, 2);
            ListViewData view = new ListViewData(elements, new int[]{0, 1}, new int[]{1, 1}, 2);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(new DType.List(inner, false), view, ctx(3));

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_LISTVIEW);
            assertThat(root.children()[0].encodingId()).isEqualTo(EncodingId.VORTEX_LIST);
        }

        @Test
        void nullableMap_compressesItsEntriesWithTheValidityInThem() {
            // Given — Rust's compress_map_array: the entries list view is compressed, and the map's
            // validity is its fourth child, never a masked wrapper
            int rows = 1_000;
            int[] offsets = new int[rows];
            int[] sizes = new int[rows];
            boolean[] validity = new boolean[rows];
            String[] keys = new String[rows * 2];
            long[] values = new long[rows * 2];
            boolean[] valid = new boolean[rows * 2];
            for (int i = 0; i < rows; i++) {
                offsets[i] = i * 2;
                sizes[i] = 2;
                validity[i] = i % 9 != 0;
                for (int k = 0; k < 2; k++) {
                    keys[i * 2 + k] = "key" + k;
                    values[i * 2 + k] = i;
                    valid[i * 2 + k] = k == 0;
                }
            }
            DType.Map dtype = new DType.Map(new DType.Utf8(false), new DType.Primitive(PType.I64, true), false, true);
            ListViewData entries = new ListViewData(
                    new StructData(List.of(keys, new NullableData(values, valid))), offsets, sizes, rows);
            CascadingCompressor sut = new CascadingCompressor(ALL_CODECS);

            // When
            EncodeResult result = sut.encode(dtype, new NullableData(entries, validity), ctx(3));

            // Then
            EncodeNode root = result.rootNode();
            assertThat(root.encodingId()).isEqualTo(EncodingId.VORTEX_MAP);
            EncodeNode view = root.children()[0];
            assertThat(view.encodingId()).isEqualTo(EncodingId.VORTEX_LISTVIEW);
            assertThat(view.children()).hasSize(4);
            assertThat(view.children()[1].encodingId()).isNotEqualTo(EncodingId.VORTEX_PRIMITIVE);
            assertThat(encodingIds(root)).doesNotContain(EncodingId.VORTEX_MASKED);
        }

        private static long bytes(EncodeResult result) {
            return result.encodedBuffers().stream().mapToLong(b -> b.data().byteSize()).sum();
        }

        private static List<EncodingId> encodingIds(EncodeNode node) {
            List<EncodingId> ids = new java.util.ArrayList<>();
            ids.add(node.encodingId());
            for (EncodeNode child : node.children()) {
                ids.addAll(encodingIds(child));
            }
            return ids;
        }
    }

    /// Rust 0.95's `sample_rows`: a sample of 8 FastLanes chunks or more takes them whole and
    /// aligned, one from each partition of the full chunks. The expected starts are what Rust's
    /// `sample_aligned_chunks` picks for these lengths (printed by a vortex-compressor 0.95 harness),
    /// so the draw is Rust's bit for bit.
    @ParameterizedTest(name = "{0} rows, {1} chunks")
    @CsvSource(delimiter = ';', value = {
            "1048576; 11; 47104 111616 262144 305152 443392 536576 587776 760832 801792 893952 955392",
            "800000; 8; 49152 116736 275456 320512 466944 564224 616448 797696",
            "2000000; 16; 61440 146432 344064 399360 581632 703488 770048 997376 1051648 1172480 1253376 "
                    + "1491968 1532928 1711104 1873920 1917952"})
    void compressionSlices_longArrays_takeRustsAlignedChunks(int n, int chunks, String starts) {
        // When
        List<int[]> result = CascadingCompressor.compressionSlices(n, chunks * 1024, SampleRng.RUST_SAMPLE_SEED);

        // Then
        assertThat(result.stream().mapToInt(slice -> slice[0]).toArray())
                .containsExactly(java.util.Arrays.stream(starts.split(" ")).mapToInt(Integer::parseInt).toArray());
        assertThat(result).allSatisfy(slice -> assertThat(slice[1] - slice[0]).isEqualTo(1024));
    }

    @ParameterizedTest(name = "{0} rows, sample {1}")
    @CsvSource({
            // 7 chunks: under Rust's MIN_SAMPLE_CHUNKS
            "1048576, 7168",
            // 8 chunks over only 8 full ones: Rust's sample_aligned_chunks declines
            "9000, 8192"})
    void compressionSlices_otherwise_takeStrides(int n, int sampleSize) {
        // When
        List<int[]> result = CascadingCompressor.compressionSlices(n, sampleSize, SampleRng.RUST_SAMPLE_SEED);

        // Then
        assertThat(result).hasSize(sampleSize / 64);
        assertThat(result).allSatisfy(slice -> assertThat(slice[1] - slice[0]).isEqualTo(64));
    }

    /// Pairs of random longs, one row in fifty valid; the elements optionally nullable, every
    /// third one null.
    private static NullableData mostlyNullLongPairs(int rows, boolean nullableElements) {
        Random random = new Random(11);
        long[] elements = new long[rows * 2];
        boolean[] validity = new boolean[rows];
        for (int i = 0; i < rows; i++) {
            validity[i] = i % 50 == 0;
            elements[i * 2] = random.nextLong();
            elements[i * 2 + 1] = random.nextLong();
        }
        Object carrier = elements;
        if (nullableElements) {
            boolean[] elementValidity = new boolean[elements.length];
            for (int i = 0; i < elements.length; i++) {
                elementValidity[i] = i % 3 != 0;
            }
            carrier = new NullableData(elements, elementValidity);
        }
        return new NullableData(new FixedSizeListData(carrier, rows), validity);
    }

    private static EncodeContext sparseCtx(int depth) {
        return EncodeContext.ofDepth(depth, Arena.ofAuto(), toRegistry(WITH_SPARSE));
    }
}
