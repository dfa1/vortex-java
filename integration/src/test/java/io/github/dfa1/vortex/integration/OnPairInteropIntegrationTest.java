package io.github.dfa1.vortex.integration;

import dev.vortex.api.DataSource;
import dev.vortex.api.Expression;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.ScanOptions;
import dev.vortex.api.Session;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.fbs.FbsArray;
import io.github.dfa1.vortex.core.fbs.FbsArrayNode;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoOnPairMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.testing.TestSegments;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.SegmentSpec;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.ColumnEncoding;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.EncodeContext;
import io.github.dfa1.vortex.writer.encode.EncodeNode;
import io.github.dfa1.vortex.writer.encode.EncodeResult;
import io.github.dfa1.vortex.writer.encode.EncodedBuffer;
import io.github.dfa1.vortex.writer.encode.EncodingEncoder;
import io.github.dfa1.vortex.writer.encode.OnPairEncodingEncoder;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/// vortex-java writes `vortex.onpair` (edition `core2026.08.1`, so default writes may pick it), vortex-jni reads it back (#425).
///
/// Beyond full scans, a pushed-down string equality runs Rust's compressed-domain compare kernel,
/// which tokenizes the needle with its own greedy longest-match and compares codes: it returns the
/// right rows only if the Java encoder segmented every row exactly that way over a sorted, complete
/// dictionary. A row range slices the codes window, which a full scan never exercises.
class OnPairInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final DType.Struct SCHEMA = new DType.Struct(
            List.of(ColumnName.of("s")), List.of(DTypes.UTF8), false);

    static {
        NativeLoader.loadJni();
    }

    @Test
    void forcedOnPair_jniReadsFullFilteredAndRowRange(@TempDir Path tmp) throws IOException {
        // Given — OnPair as the only encoder, so the column is guaranteed to be vortex.onpair
        Path file = tmp.resolve("java_onpair.vtx");
        String[] data = urls(5_000, 1);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA,
                     WriteOptions.defaults(),
                     List.of(new OnPairEncodingEncoder()))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        assertThat(usedEncodings(file)).contains("vortex.onpair");
        assertJniMatches(file, data);
    }

    @Test
    void cascadingWithUnstableEdition_picksOnPair_jniReadsFullFilteredAndRowRange(@TempDir Path tmp)
            throws IOException {
        // Given — several chunks through the cascade: OnPair competes with FSST/dict/varbin on size
        // and its integer children are cascaded (bit-packed, FoR) independently.
        Path file = tmp.resolve("java_onpair_cascade.vtx");
        List<String[]> chunks = List.of(urls(4_000, 2), urls(4_000, 3), urls(1_234, 4));
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA,
                     WriteOptions.cascading(3))) {
            // When
            for (String[] chunk : chunks) {
                sut.writeChunk(Map.of(ColumnName.of("s"), chunk));
            }
        }

        // Then
        assertThat(usedEncodings(file)).contains("vortex.onpair");
        assertJniMatches(file, chunks.stream().flatMap(Arrays::stream).toArray(String[]::new));
    }

    @Test
    void cascadingWithAnEditionBeforeOnPair_neverPicksOnPair(@TempDir Path tmp) throws IOException {
        // Given — same data, targeting core2026.08.0, the edition just before OnPair joined core
        Path file = tmp.resolve("java_no_onpair.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA,
                     WriteOptions.cascading(3).withEdition(io.github.dfa1.vortex.core.model.Editions.CORE_2026_08_0))) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("s"), urls(4_000, 2)));
        }

        // Then
        assertThat(usedEncodings(file)).doesNotContain("vortex.onpair");
    }

    /// The decode side (#923): vortex-java reads the codes from their segment with one loop per code
    /// width and copies each token's 16 unpacked bytes, so its read has to match vortex-jni's row for
    /// row. The writer narrows the codes to the largest one: a tiny vocabulary keeps the dictionary
    /// under 256 tokens (`u8` codes), URL-like rows and random words train past it (`u16` codes);
    /// each with and without nulls, on full, row-range, tail and filtered scans.
    @ParameterizedTest(name = "{0} vocabulary, nullable {1}")
    @CsvSource({"tiny, false", "tiny, true", "small, false", "small, true", "large, false", "large, true"})
    void javaAndJniReadTheSameRows(String vocabulary, boolean nullable, @TempDir Path tmp) throws IOException {
        // Given — 20,011 rows in two chunks, OnPair as the only string encoder
        Path file = tmp.resolve("onpair_" + vocabulary + "_" + nullable + ".vtx");
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("s")), List.of(new DType.Utf8(nullable)), false);
        Random random = new Random(923L);
        String[] first = rows(10_000, vocabulary, nullable, random);
        String[] second = rows(10_011, vocabulary, nullable, random);
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(ch, schema, WriteOptions.defaults()
                     .withColumnEncoding(ColumnName.of("s"), ColumnEncoding.candidates(
                             EncodingId.VORTEX_ONPAIR,
                             EncodingId.FASTLANES_BITPACKED)))) {
            writer.writeChunk(Map.of(ColumnName.of("s"), first));
            writer.writeChunk(Map.of(ColumnName.of("s"), second));
        }
        assertThat(usedEncodings(file)).contains("vortex.onpair");
        // the writer narrows codes to the largest: pin the width each vocabulary is meant to cover
        assertThat(onPairCodesPtypes(file)).as("codes ptypes").containsOnly(vocabulary.equals("tiny") ? PType.U8 : PType.U16);

        for (io.github.dfa1.vortex.reader.ScanOptions scan : List.of(
                io.github.dfa1.vortex.reader.ScanOptions.all(),
                io.github.dfa1.vortex.reader.ScanOptions.all().withRowRange(ScanRowRange.of(1_234, 5_678)),
                io.github.dfa1.vortex.reader.ScanOptions.all().withRowRange(ScanRowRange.of(9_000, 13_000)),
                io.github.dfa1.vortex.reader.ScanOptions.all().withRowRange(ScanRowRange.of(20_006, 20_011)),
                io.github.dfa1.vortex.reader.ScanOptions.all().withFilter(ScanFilter.eq(ColumnName.of("s"), firstNonNull(first))))) {
            // When
            long rows = ArrowOracle.assertSameRead(file, scan);

            // Then — both readers agree (ArrowOracle), and on a non-empty result
            assertThat(rows).as(scan.toString()).isPositive();
        }
    }

    /// A dictionary past 2^16 tokens, which no writer trains (ours and Rust's stop at 4,096): vortex-java
    /// copies its tokens straight from it rather than unpack a 17-bytes-per-token table (#923), and
    /// must still read every code vortex-jni reads, the last `u16` one and the first past it alike. A
    /// test encoder writes 65,537 one-byte tokens and a single code.
    @ParameterizedTest(name = "code {0}")
    @ValueSource(ints = {65_535, 65_536})
    void dictionaryPastU16Tokens_bothReadersDecodeEveryCode(int code, @TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("onpair_code_" + code + ".vtx");
        String expected = String.valueOf(HugeDictionaryOnPair.token(code));
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults(), List.of(new HugeDictionaryOnPair(code)))) {
            writer.writeChunk(Map.of(ColumnName.of("s"), new String[]{expected}));
        }

        // When
        long rows = ArrowOracle.assertSameRead(file, io.github.dfa1.vortex.reader.ScanOptions.all());

        // Then — both readers agree (ArrowOracle), on the token the code names
        assertThat(rows).isEqualTo(1L);
        assertThat(read(file, ScanOptions.of())).containsExactly(expected);
    }

    /// Writes a `vortex.onpair` node of 65,537 one-byte tokens (plus the read padding) whose one row is
    /// the single code `code`, every child a `u32` primitive.
    private record HugeDictionaryOnPair(int code) implements EncodingEncoder {

        static final int TOKENS = 65_537;

        static char token(int t) {
            return (char) ('a' + t % 26);
        }

        @Override
        public EncodingId encodingId() {
            return EncodingId.VORTEX_ONPAIR;
        }

        @Override
        public boolean accepts(DType dtype) {
            return dtype instanceof DType.Utf8;
        }

        @Override
        public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
            byte[] dict = new byte[TOKENS + 16];
            for (int t = 0; t < TOKENS; t++) {
                dict[t] = (byte) token(t);
            }
            List<EncodedBuffer> buffers = List.of(
                    EncodedBuffer.bytes(MemorySegment.ofArray(dict)),
                    EncodedBuffer.of(TestSegments.leInts(IntStream.rangeClosed(0, TOKENS).toArray()), PType.U32),
                    EncodedBuffer.of(TestSegments.leInts(code), PType.U32),
                    EncodedBuffer.of(TestSegments.leInts(0, 1), PType.U32),
                    EncodedBuffer.of(TestSegments.leInts(1), PType.U32));
            EncodeNode[] children = new EncodeNode[4];
            for (int i = 0; i < 4; i++) {
                children[i] = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, i + 1);
            }
            byte[] meta = new ProtoOnPairMetadata(ProtoPType.U32, TOKENS, 1, ProtoPType.U32, ProtoPType.U32,
                    ProtoPType.U32).encode();
            return new EncodeResult(new EncodeNode(EncodingId.VORTEX_ONPAIR, MemorySegment.ofArray(meta), children,
                    new int[]{0}), buffers, null, null);
        }
    }

    // The codes ptype of every vortex.onpair array node in the file, from its metadata.
    private static Set<PType> onPairCodesPtypes(Path file) throws IOException {
        Set<PType> ptypes = new HashSet<>();
        try (VortexReader reader = VortexReader.open(file)) {
            List<EncodingId> specs = reader.footer().arraySpecs();
            for (SegmentSpec spec : reader.footer().segmentSpecs()) {
                MemorySegment seg = reader.rawSegment(spec);
                int fbLen = seg.get(VortexFormat.LE_INT, seg.byteSize() - 4L);
                collectCodesPtypes(FbsArray.getRootAsFbsArray(seg.asSlice(seg.byteSize() - 4L - fbLen, fbLen)).root(),
                        specs, ptypes);
            }
        }
        return ptypes;
    }

    private static void collectCodesPtypes(FbsArrayNode node, List<EncodingId> specs, Set<PType> ptypes)
            throws IOException {
        if (specs.get(node.encoding()) == EncodingId.VORTEX_ONPAIR) {
            MemorySegment meta = node.metadataAsSegment();
            ptypes.add(PType.fromOrdinal(ProtoOnPairMetadata.decode(meta, 0, meta.byteSize()).codes_ptype().value()));
        }
        for (int i = 0; i < node.childrenLength(); i++) {
            collectCodesPtypes(node.children(i), specs, ptypes);
        }
    }

    private static String firstNonNull(String[] rows) {
        return Arrays.stream(rows).filter(Objects::nonNull).findFirst().orElseThrow();
    }

    // Tiny: 1 to 4 letters over {a, b}, too few byte pairs for 256 tokens. Small: URL-like rows over
    // a small vocabulary. Large: random hex words. One row in ten null when nullable.
    private static String[] rows(int n, String vocabulary, boolean nullable, Random random) {
        String[] out = new String[n];
        String[] small = urls(n, random.nextLong());
        for (int i = 0; i < n; i++) {
            if (nullable && random.nextInt(10) == 0) {
                continue;
            }
            if (vocabulary.equals("tiny")) {
                StringBuilder word = new StringBuilder();
                for (int k = 1 + random.nextInt(4); k > 0; k--) {
                    word.append(random.nextBoolean() ? 'a' : 'b');
                }
                out[i] = word.toString();
            } else if (vocabulary.equals("small")) {
                out[i] = small[i];
            } else {
                out[i] = Long.toHexString(random.nextLong()) + "-" + Integer.toHexString(random.nextInt(1 << 20));
            }
        }
        return out;
    }

    private static void assertJniMatches(Path file, String[] data) throws IOException {
        assertThat(read(file, ScanOptions.of())).containsExactlyInAnyOrder(data);

        String needle = data[data.length / 2];
        long expectedHits = Arrays.stream(data).filter(needle::equals).count();
        List<String> filtered = read(file, ScanOptions.builder()
                .filter(Expression.binary(Expression.BinaryOp.EQ, Expression.column("s"), Expression.literal(needle)))
                .build());
        assertThat(filtered).hasSize((int) expectedHits).containsOnly(needle);

        int begin = 1_501;
        int end = 3_333;
        List<String> range = read(file, ScanOptions.builder().rowRangeBegin(begin).rowRangeEnd(end).build());
        assertThat(range).containsExactlyInAnyOrder(Arrays.copyOfRange(data, begin, end));
    }

    /// URL-like strings over a small vocabulary: repetitive enough for OnPair to train merges and
    /// beat the other string encodings, with a few empty and multi-byte UTF-8 rows mixed in.
    private static String[] urls(int n, long seed) {
        Random random = new Random(seed);
        String[] hosts = {"example.com", "shop.example.org", "città.it", "data.example.net"};
        return IntStream.range(0, n)
                .mapToObj(i -> i % 97 == 0 ? ""
                        : "https://" + hosts[random.nextInt(hosts.length)] + "/item/" + random.nextInt(200)
                        + "?ref=" + (random.nextBoolean() ? "home" : "search"))
                .toArray(String[]::new);
    }

    private static List<String> read(Path file, ScanOptions opts) throws IOException {
        var out = new ArrayList<String>();
        Scan scan = DataSource.open(SESSION, file.toAbsolutePath().toUri().toString()).scan(JniScans.ordered(opts));
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ALLOCATOR)) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    var vec = root.getVector("s");
                    for (int i = 0; i < root.getRowCount(); i++) {
                        out.add(vec.getObject(i).toString());
                    }
                }
            }
        }
        return out;
    }

    private static List<String> usedEncodings(Path file) throws IOException {
        try (VortexReader reader = VortexReader.open(file, ReadRegistry.loadAll())) {
            return new ArrayList<>(InspectorTree.build(reader).usedEncodings());
        }
    }
}
