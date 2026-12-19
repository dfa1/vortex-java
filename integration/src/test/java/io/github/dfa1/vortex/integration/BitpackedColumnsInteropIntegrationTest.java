package io.github.dfa1.vortex.integration;

import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.writer.ColumnEncoding;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// `fastlanes.bitpacked` columns of every integer ptype, written by vortex-java and read by
/// vortex-java and vortex-jni alike through [ArrowOracle] (#922). vortex-java unpacks a whole
/// 1024-row block from a heap copy of its packed words, so C2 can vectorize the lane loop, and
/// keeps the in-place loop for a block the scan cuts: both have to give the values vortex-jni
/// gives, on full, row-range and filtered scans.
///
/// Three widths cover the unpack shapes: a narrow width (most rows in one word), a width that
/// spills across words, and a wide one that spills on most rows. 20,011 rows in two batches, so each chunk
/// ends in a partial block. No writer emits a non-zero offset or a full-width column (packing at
/// the type's width saves nothing), so those two decode paths are pinned by
/// `BitpackedEncodingDecoderTest`'s round trip instead.
class BitpackedColumnsInteropIntegrationTest {

    private static final int FIRST_BATCH = 10_000;
    private static final int ROWS = 20_011;
    private static final List<PType> PTYPES = List.of(
            PType.I8, PType.U8, PType.I16, PType.U16, PType.I32, PType.U32, PType.I64, PType.U64);

    enum Width {
        NARROW, SPILLING, WIDE
    }

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static final Map<Width, Path> FILES = new EnumMap<>(Width.class);

    @BeforeAll
    static void writeFiles() throws IOException {
        for (Width width : Width.values()) {
            Path file = dir.resolve(width.name().toLowerCase(Locale.ROOT) + ".vortex");
            write(file, width, new Random(922L + width.ordinal()));
            FILES.put(width, file);
        }
    }

    static Stream<Arguments> scans() {
        List<Arguments> cases = new ArrayList<>();
        for (Width width : Width.values()) {
            cases.add(Arguments.of(width, "full", ScanOptions.all(), (long) ROWS));
            cases.add(Arguments.of(width, "row range inside one chunk",
                    ScanOptions.all().withRowRange(ScanRowRange.of(1_234, 5_678)), 4_444L));
            cases.add(Arguments.of(width, "row range across chunks",
                    ScanOptions.all().withRowRange(ScanRowRange.of(FIRST_BATCH - 777, FIRST_BATCH + 3_333)), 4_110L));
            cases.add(Arguments.of(width, "tail", ScanOptions.all().withRowRange(ScanRowRange.of(ROWS - 5, ROWS)), 5L));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("scans")
    void bothReadersAgree(Width width, String scan, ScanOptions options, long expectedRows) throws IOException {
        // Given: the files written in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(FILES.get(width), options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void bothReadersAgreeOnAFilteredScan() throws IOException {
        // Given: the spilling file, filtered on one column so every other is read on the rows it keeps
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.gt(column(PType.I32), 1 << 14));

        // When
        long rows = ArrowOracle.assertSameRead(FILES.get(Width.SPILLING), options);

        // Then: some rows, not all: the filter really selected
        assertThat(rows).isPositive().isLessThan(ROWS);
    }

    @Test
    void everyColumnIsBitpacked() throws IOException {
        // Given: the files written in @BeforeAll
        for (Map.Entry<Width, Path> file : FILES.entrySet()) {
            // When
            Map<String, Set<String>> encodings = UsedEncodings.byColumn(file.getValue());

            // Then: each column hits the decoder this test is about, else it would pass vacuously
            assertThat(encodings).as(file.getKey().name()).hasSize(PTYPES.size())
                    .allSatisfy((name, used) -> assertThat(used).as(name)
                            .contains(EncodingId.FASTLANES_BITPACKED.toString()));
        }
    }

    private static ColumnName column(PType ptype) {
        return ColumnName.of(ptype.name().toLowerCase(Locale.ROOT));
    }

    // Bits per value. The wide one stays a quarter short of the type: near the full width packing
    // saves too little and the writer keeps the column primitive, as Rust does.
    private static int bitWidth(PType ptype, Width width) {
        return switch (width) {
            case NARROW -> 3;
            case SPILLING -> ptype.bits() / 2 + 1;
            case WIDE -> ptype.bits() * 3 / 4 - 1;
        };
    }

    private static void write(Path file, Width width, Random rng) throws IOException {
        List<ColumnName> names = new ArrayList<>();
        List<DType> types = new ArrayList<>();
        WriteOptions options = WriteOptions.defaults();
        Map<ColumnName, Object> all = new LinkedHashMap<>();
        for (PType ptype : PTYPES) {
            ColumnName name = column(ptype);
            names.add(name);
            types.add(new DType.Primitive(ptype, false));
            options = options.withColumnEncoding(name, ColumnEncoding.candidates(EncodingId.FASTLANES_BITPACKED));
            all.put(name, values(ptype, bitWidth(ptype, width), rng));
        }
        DType.Struct schema = new DType.Struct(names, types, false);
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, options)) {
            writer.writeChunk(slice(all, 0, FIRST_BATCH));
            writer.writeChunk(slice(all, FIRST_BATCH, ROWS));
        }
    }

    // The column's rows as the writeChunk carrier of its ptype, uniform over [0, 2^bitWidth).
    private static Object values(PType ptype, int bitWidth, Random rng) {
        long[] raw = new long[ROWS];
        for (int i = 0; i < ROWS; i++) {
            raw[i] = rng.nextLong() >>> (64 - bitWidth);
        }
        return switch (ptype.byteSize()) {
            case 1 -> {
                byte[] v = new byte[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    v[i] = (byte) raw[i];
                }
                yield v;
            }
            case 2 -> {
                short[] v = new short[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    v[i] = (short) raw[i];
                }
                yield v;
            }
            case 4 -> {
                int[] v = new int[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    v[i] = (int) raw[i];
                }
                yield v;
            }
            default -> raw;
        };
    }

    private static Map<ColumnName, Object> slice(Map<ColumnName, Object> all, int from, int to) {
        Map<ColumnName, Object> batch = new LinkedHashMap<>();
        for (Map.Entry<ColumnName, Object> column : all.entrySet()) {
            batch.put(column.getKey(), switch (column.getValue()) {
                case byte[] a -> Arrays.copyOfRange(a, from, to);
                case short[] a -> Arrays.copyOfRange(a, from, to);
                case int[] a -> Arrays.copyOfRange(a, from, to);
                case long[] a -> Arrays.copyOfRange(a, from, to);
                default -> throw new IllegalArgumentException(column.getValue().getClass().toString());
            });
        }
        return batch;
    }
}
