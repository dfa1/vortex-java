package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.error.VortexException;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.DurationVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.extension.DurationExtensionDecoder;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Rust 0.96 has a `vortex.duration` extension (#827) Java did not know: a file holding one failed
/// to open. vortex-jni cannot write it (Rust admits the dtype only in the `unstable2026.10.0`
/// edition, which vortex-jni's session does not enable), so `fixtures/duration_0_96.vortex` is
/// written by Rust 0.96 itself under that edition (`scripts/fixtures/duration-0-96`): one column
/// per unit, with nulls, negative counts and the `I64` extremes. Both readers must agree on it
/// through [ArrowOracle] — `Duration(unit)` on both sides, as Rust's `to_data_type_naive` — on a
/// full, a filtered and a row-range scan, while Java decodes each count to the written [Duration].
/// Java then writes the same values, under that edition as Rust must, and vortex-jni must read them
/// back the same way.
class DurationInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final List<TimeUnit> UNITS = List.of(TimeUnit.Seconds, TimeUnit.Milliseconds,
            TimeUnit.Microseconds, TimeUnit.Nanoseconds);
    /// Two batches past a zone (8192), so the scans prune and cut chunks.
    private static final int BATCH = 10_000;
    private static final int BATCHES = 2;
    private static final ColumnName ID = ColumnName.of("id");

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static Path rustFile;
    private static Path javaFile;

    @BeforeAll
    static void writeFiles() throws Exception {
        rustFile = Path.of(Objects.requireNonNull(
                DurationInteropIntegrationTest.class.getResource("/fixtures/duration_0_96.vortex")).toURI());
        javaFile = dir.resolve("java-duration.vortex");
        writeWithJava(javaFile);
    }

    static Stream<Arguments> scans() {
        return Stream.of(Named.of("Rust wrote", "rust"), Named.of("vortex-java wrote", "java"))
                .flatMap(writer -> Stream.of(
                        Arguments.of(writer, "full", ScanOptions.all(), (long) BATCH * BATCHES),
                        Arguments.of(writer, "filtered", ScanOptions.all().withFilter(
                                ScanFilter.and(ScanFilter.gte(ID, 3_000L), ScanFilter.lt(ID, 14_000L))), 11_000L),
                        Arguments.of(writer, "row range", ScanOptions.all()
                                .withRowRange(ScanRowRange.of(BATCH - 500, BATCH + 700)), 1_200L)));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("scans")
    void bothReadersAgree(String writer, String name, ScanOptions options, long expectedRows) throws IOException {
        // Given: the file the named writer wrote in @BeforeAll
        Path file = "rust".equals(writer) ? rustFile : javaFile;

        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void javaDecodesTheDurationsRustWrote() throws IOException {
        // Given: the fixture Rust wrote
        // When
        Map<TimeUnit, List<Duration>> result = readWithJava(rustFile);

        // Then: the count of each row in its own unit, nulls included
        for (TimeUnit unit : UNITS) {
            List<Duration> expected = new ArrayList<>();
            for (long row = 0; row < (long) BATCH * BATCHES; row++) {
                expected.add(expectedDuration(row, unit));
            }
            assertThat(result.get(unit)).as("the %s column", unit).isEqualTo(expected);
        }
    }

    /// Rust admits `vortex.duration` only under `unstable2026.10.0`, and vortex-jni's session enables
    /// only `core`: its writer refuses the column. Java's default editions are the same, so it refuses
    /// too, when the writer is created.
    @Test
    void bothWritersRefuseADurationOutsideTheUnstableEdition(@TempDir Path tmp) {
        // Given: one Arrow Duration column for vortex-jni, its Vortex dtype for vortex-java
        Schema arrow = new Schema(List.of(Field.nullable("d", new ArrowType.Duration(
                org.apache.arrow.vector.types.TimeUnit.MICROSECOND))));
        DType.Struct schema = DType.structBuilder().field(ColumnName.of("d"), DurationDtype.of(true)).build();

        // When / Then
        assertThatThrownBy(() -> writeOneRowWithJni(tmp.resolve("jni.vortex"), arrow))
                .hasStackTraceContaining("vortex.duration not permitted by enabled editions");
        assertThatThrownBy(() -> {
            try (var channel = FileChannel.open(tmp.resolve("java.vortex"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE);
                 var writer = io.github.dfa1.vortex.writer.VortexWriter.create(channel, schema, WriteOptions.defaults())) {
                assertThat(writer).isNotNull();
            }
        }).isInstanceOf(VortexException.class).hasMessageContaining("it joins unstable2026.10.0");
    }

    /// Row `row`'s count, as the fixture generator writes it: null every 9th row, the `I64` extremes at rows 1 and 2, else a spread of
    /// negative and positive counts.
    private static Long count(long row) {
        if (row % 9 == 0) {
            return null;
        }
        if (row == 1) {
            return Long.MIN_VALUE;
        }
        if (row == 2) {
            return Long.MAX_VALUE;
        }
        return row * 7_919L - 50_000_000L;
    }

    private static Duration expectedDuration(long row, TimeUnit unit) {
        Long count = count(row);
        if (count == null) {
            return null;
        }
        return Duration.of(count, chronoUnit(unit));
    }

    private static ChronoUnit chronoUnit(TimeUnit unit) {
        return switch (unit) {
            case Seconds -> ChronoUnit.SECONDS;
            case Milliseconds -> ChronoUnit.MILLIS;
            case Microseconds -> ChronoUnit.MICROS;
            case Nanoseconds -> ChronoUnit.NANOS;
            case Days -> throw new IllegalArgumentException("no duration in days");
        };
    }

    private static String column(TimeUnit unit) {
        return "d_" + unit.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static void writeOneRowWithJni(Path file, Schema schema) throws IOException {
        Session session = Session.create();
        try (VortexWriter writer = VortexWriter.builder(session, file.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build();
             VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            ((DurationVector) root.getVector("d")).setSafe(0, 42L);
            root.setRowCount(1);
            try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                 ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, arrowSchema);
                writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
            }
        }
    }

    private static void writeWithJava(Path file) throws IOException {
        var builder = DType.structBuilder().field(ID, DTypes.I64);
        for (TimeUnit unit : UNITS) {
            builder = builder.field(ColumnName.of(column(unit)), DurationDtype.of(unit, true));
        }
        DType.Struct schema = builder.build();
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = io.github.dfa1.vortex.writer.VortexWriter.create(channel, schema,
                     WriteOptions.defaults().withEdition(Editions.UNSTABLE_2026_10_0))) {
            for (int batch = 0; batch < BATCHES; batch++) {
                long[] ids = new long[BATCH];
                Map<TimeUnit, List<Duration>> durations = new HashMap<>();
                for (TimeUnit unit : UNITS) {
                    durations.put(unit, new ArrayList<>(BATCH));
                }
                for (int i = 0; i < BATCH; i++) {
                    long row = (long) batch * BATCH + i;
                    ids[i] = row;
                    for (TimeUnit unit : UNITS) {
                        durations.get(unit).add(expectedDuration(row, unit));
                    }
                }
                writer.writeChunk(chunk -> {
                    chunk.put(ID, ids);
                    for (TimeUnit unit : UNITS) {
                        chunk.put(ColumnName.of(column(unit)), durations.get(unit));
                    }
                });
            }
        }
    }

    private static Map<TimeUnit, List<Duration>> readWithJava(Path file) throws IOException {
        Map<TimeUnit, List<Duration>> out = new HashMap<>();
        for (TimeUnit unit : UNITS) {
            out.put(unit, new ArrayList<>());
        }
        try (VortexReader reader = VortexReader.open(file); var scan = reader.scan(ScanOptions.all())) {
            while (scan.hasNext()) {
                try (Chunk chunk = scan.next()) {
                    for (TimeUnit unit : UNITS) {
                        Chunk.Column column = chunk.columns().get(ColumnName.of(column(unit)));
                        out.get(unit).addAll(DurationExtensionDecoder.INSTANCE.decodeAll(
                                (DType.Extension) column.dtype(), column.array()));
                    }
                }
            }
        }
        return out;
    }
}
