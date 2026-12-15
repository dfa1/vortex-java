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
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// `vortex.pco` columns of every ptype with a `writeChunk` carrier, written by vortex-java and read
/// by vortex-java and vortex-jni alike through [ArrowOracle] (#920). vortex-java decodes a batch of
/// a page with its bit position in a local and one load per read once the batch provably fits the
/// page, reads a float's 64-bit offsets with two loads, falls back to checked reads near the end
/// of a page, and converts the latents back to values with one loop per width: every one of those
/// paths has to give the values vortex-jni gives, on full, row-range and filtered scans.
///
/// Three shapes cover the decode paths: uniform values over each type's full range (wide offsets),
/// a random walk (pcodec's delta), and uniform values with one row in ten null. 20,011 rows in two
/// batches, so the batches of a page and the pages of a chunk end short.
class PcoColumnsInteropIntegrationTest {

    private static final int FIRST_BATCH = 10_000;
    private static final int ROWS = 20_011;
    private static final List<PType> PTYPES = List.of(
            PType.I16, PType.U16, PType.I32, PType.U32, PType.I64, PType.U64, PType.F32, PType.F64);

    enum Shape {
        UNIFORM, RANDOM_WALK, WITH_NULLS
    }

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static final Map<Shape, Path> FILES = new EnumMap<>(Shape.class);

    @BeforeAll
    static void writeFiles() throws IOException {
        for (Shape shape : Shape.values()) {
            Path file = dir.resolve(shape.name().toLowerCase() + ".vortex");
            write(file, shape, new Random(920L + shape.ordinal()));
            FILES.put(shape, file);
        }
    }

    static Stream<Arguments> scans() {
        List<Arguments> cases = new ArrayList<>();
        for (Shape shape : Shape.values()) {
            cases.add(Arguments.of(shape, "full", ScanOptions.all(), (long) ROWS));
            cases.add(Arguments.of(shape, "row range inside one chunk",
                    ScanOptions.all().withRowRange(ScanRowRange.of(1_234, 5_678)), 4_444L));
            cases.add(Arguments.of(shape, "row range across chunks",
                    ScanOptions.all().withRowRange(ScanRowRange.of(FIRST_BATCH - 777, FIRST_BATCH + 3_333)), 4_110L));
            cases.add(Arguments.of(shape, "tail", ScanOptions.all().withRowRange(ScanRowRange.of(ROWS - 5, ROWS)), 5L));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("scans")
    void bothReadersAgree(Shape shape, String scan, ScanOptions options, long expectedRows) throws IOException {
        // Given: the files written in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(FILES.get(shape), options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void bothReadersAgreeOnAFilteredScan() throws IOException {
        // Given: the uniform file, filtered on one column so every other is read on the rows it keeps
        ScanOptions options = ScanOptions.all().withFilter(ScanFilter.gt(column(PType.I32), 0));

        // When
        long rows = ArrowOracle.assertSameRead(FILES.get(Shape.UNIFORM), options);

        // Then: some rows, not all: the filter really selected
        assertThat(rows).isPositive().isLessThan(ROWS);
    }

    @Test
    void everyColumnIsPco() throws IOException {
        // Given: the files written in @BeforeAll
        for (Map.Entry<Shape, Path> file : FILES.entrySet()) {
            // When
            Map<String, Set<String>> encodings = UsedEncodings.byColumn(file.getValue());

            // Then: each column hits the decoder this test is about, else it would pass vacuously
            assertThat(encodings).as(file.getKey().name()).hasSize(PTYPES.size())
                    .allSatisfy((name, used) -> assertThat(used).as(name).contains(EncodingId.VORTEX_PCO.toString()));
        }
    }

    private static ColumnName column(PType ptype) {
        return ColumnName.of(ptype.name().toLowerCase());
    }

    private static void write(Path file, Shape shape, Random rng) throws IOException {
        boolean nullable = shape == Shape.WITH_NULLS;
        List<ColumnName> names = new ArrayList<>();
        List<DType> types = new ArrayList<>();
        WriteOptions options = WriteOptions.defaults();
        Map<ColumnName, Object> all = new LinkedHashMap<>();
        for (PType ptype : PTYPES) {
            ColumnName name = column(ptype);
            names.add(name);
            types.add(new DType.Primitive(ptype, nullable));
            options = options.withColumnEncoding(name, ColumnEncoding.candidates(EncodingId.VORTEX_PCO));
            all.put(name, values(ptype, shape, rng));
        }
        DType.Struct schema = new DType.Struct(names, types, false);
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, options)) {
            writer.writeChunk(slice(all, 0, FIRST_BATCH));
            writer.writeChunk(slice(all, FIRST_BATCH, ROWS));
        }
    }

    // The column's rows as the writeChunk carrier of its ptype: primitives, or boxed with nulls.
    private static Object values(PType ptype, Shape shape, Random rng) {
        long[] raw = new long[ROWS];
        long walk = 0;
        for (int i = 0; i < ROWS; i++) {
            if (shape == Shape.RANDOM_WALK) {
                walk += rng.nextInt(201) - 100;
                raw[i] = walk;
            } else {
                raw[i] = rng.nextLong();
            }
        }
        boolean[] isNull = new boolean[ROWS];
        if (shape == Shape.WITH_NULLS) {
            for (int i = 0; i < ROWS; i++) {
                isNull[i] = rng.nextInt(10) == 0;
            }
        }
        return switch (ptype) {
            case I16, U16 -> {
                Short[] boxed = new Short[ROWS];
                short[] plain = new short[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    plain[i] = (short) raw[i];
                    boxed[i] = isNull[i] ? null : plain[i];
                }
                yield shape == Shape.WITH_NULLS ? boxed : plain;
            }
            case I32, U32 -> {
                Integer[] boxed = new Integer[ROWS];
                int[] plain = new int[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    plain[i] = (int) raw[i];
                    boxed[i] = isNull[i] ? null : plain[i];
                }
                yield shape == Shape.WITH_NULLS ? boxed : plain;
            }
            case I64, U64 -> {
                Long[] boxed = new Long[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    boxed[i] = isNull[i] ? null : raw[i];
                }
                yield shape == Shape.WITH_NULLS ? boxed : raw;
            }
            case F32 -> {
                Float[] boxed = new Float[ROWS];
                float[] plain = new float[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    plain[i] = shape == Shape.RANDOM_WALK ? raw[i] / 8.0f : (float) (rng.nextGaussian() * 1e6);
                    boxed[i] = isNull[i] ? null : plain[i];
                }
                yield shape == Shape.WITH_NULLS ? boxed : plain;
            }
            case F64 -> {
                Double[] boxed = new Double[ROWS];
                double[] plain = new double[ROWS];
                for (int i = 0; i < ROWS; i++) {
                    plain[i] = shape == Shape.RANDOM_WALK ? raw[i] / 8.0 : Double.longBitsToDouble(raw[i] & 0x7FEF_FFFF_FFFF_FFFFL)
                            * (raw[i] < 0 ? -1 : 1);
                    boxed[i] = isNull[i] ? null : plain[i];
                }
                yield shape == Shape.WITH_NULLS ? boxed : plain;
            }
            default -> throw new IllegalArgumentException("no carrier for " + ptype);
        };
    }

    private static Map<ColumnName, Object> slice(Map<ColumnName, Object> all, int from, int to) {
        Map<ColumnName, Object> batch = new LinkedHashMap<>();
        for (Map.Entry<ColumnName, Object> column : all.entrySet()) {
            batch.put(column.getKey(), switch (column.getValue()) {
                case short[] a -> Arrays.copyOfRange(a, from, to);
                case int[] a -> Arrays.copyOfRange(a, from, to);
                case long[] a -> Arrays.copyOfRange(a, from, to);
                case float[] a -> Arrays.copyOfRange(a, from, to);
                case double[] a -> Arrays.copyOfRange(a, from, to);
                case Object[] a -> Arrays.copyOfRange(a, from, to);
                default -> throw new IllegalArgumentException(column.getValue().getClass().toString());
            });
        }
        return batch;
    }
}
