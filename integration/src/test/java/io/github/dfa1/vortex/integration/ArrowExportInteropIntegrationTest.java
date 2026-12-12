package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanLimit;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.ScanSelection;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.Decimal256Vector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.TimeMicroVector;
import org.apache.arrow.vector.Float2Vector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// vortex-jni (Rust) writes a file whose columns cover every path of the Arrow export, then
/// [ArrowOracle] compares vortex-java's export with vortex-jni's own Arrow output over it: same
/// schema (Rust's default mapping: strings as views) and same rows, for a full scan, a filtered scan
/// and a limited one. The columns are fixed-width with and without nulls, a bool bitmap, dictionary
/// string columns with and without nulls (gathered views), unique strings around the 12-byte inline
/// limit with nulls, binary, Decimal128 and Decimal256, the temporal extensions, unsigned integers
/// and F16, a list, a fixed-size list and a struct. A filter on each dtype whose vortex-jni literal
/// needs the column's dtype checks the oracle's literal mapping (#831).
class ArrowExportInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator JNI_ALLOCATOR = ArrowAllocation.rootAllocator();
    // two batches, so the file has several chunks and the stream several Arrow batches
    private static final int BATCH = 3 * 8192 + 123;
    private static final String[] SYMBOLS = {"AAPL", "MSFT", "a symbol longer than twelve bytes"};

    @TempDir
    static Path dir;
    private static Path file;

    static {
        NativeLoader.loadJni();
    }

    @BeforeAll
    static void writeWithJni() throws Exception {
        file = dir.resolve("rust.vortex");
        Schema schema = new Schema(List.of(
                Field.notNullable("id", new ArrowType.Int(64, true)),
                Field.notNullable("price", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                Field.nullable("qty", new ArrowType.Int(32, true)),
                Field.nullable("flag", ArrowType.Bool.INSTANCE),
                Field.notNullable("sym", ArrowType.Utf8.INSTANCE),
                // low cardinality with nulls: a dictionary whose validity rides along with it
                Field.nullable("tag", ArrowType.Utf8.INSTANCE),
                Field.nullable("note", ArrowType.Utf8.INSTANCE),
                Field.notNullable("blob", ArrowType.Binary.INSTANCE),
                // Decimal128 and, past precision 38, Decimal256; Rust stores both in narrower integers
                Field.nullable("amount", new ArrowType.Decimal(10, 2, 128)),
                Field.nullable("big", new ArrowType.Decimal(40, 3, 256)),
                // Rust imports these as vortex.date/time/timestamp; the export must give them back
                Field.nullable("day", new ArrowType.Date(DateUnit.DAY)),
                Field.notNullable("clock", new ArrowType.Time(TimeUnit.MICROSECOND, 64)),
                Field.nullable("at", new ArrowType.Timestamp(TimeUnit.MICROSECOND, "UTC")),
                // unsigned integers past the signed range, and F16: each takes a literal of its own (#831)
                Field.notNullable("u8", new ArrowType.Int(8, false)),
                Field.notNullable("u16", new ArrowType.Int(16, false)),
                Field.notNullable("u32", new ArrowType.Int(32, false)),
                Field.notNullable("u64", new ArrowType.Int(64, false)),
                Field.nullable("half", new ArrowType.FloatingPoint(FloatingPointPrecision.HALF)),
                // nested: a nullable list of nullable ints, a fixed-size list, a nullable struct
                new Field("nums", FieldType.nullable(ArrowType.List.INSTANCE),
                        List.of(Field.nullable("item", new ArrowType.Int(32, true)))),
                new Field("vec", FieldType.notNullable(new ArrowType.FixedSizeList(3)),
                        List.of(Field.notNullable("item",
                                new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)))),
                new Field("pt", FieldType.nullable(ArrowType.Struct.INSTANCE), List.of(
                        Field.nullable("x", new ArrowType.Int(64, true)),
                        Field.nullable("label", ArrowType.Utf8.INSTANCE)))));
        Random rng = new Random(729);
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toAbsolutePath().toUri().toString(), schema,
                JNI_ALLOCATOR).build()) {
            for (int batch = 0; batch < 2; batch++) {
                try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, JNI_ALLOCATOR)) {
                    root.allocateNew();
                    for (int i = 0; i < BATCH; i++) {
                        long row = (long) batch * BATCH + i;
                        ((BigIntVector) root.getVector("id")).setSafe(i, row);
                        ((Float8Vector) root.getVector("price")).setSafe(i, rng.nextInt(100_000) / 100.0);
                        if (i % 9 == 0) {
                            ((IntVector) root.getVector("qty")).setNull(i);
                            ((BitVector) root.getVector("flag")).setNull(i);
                            ((VarCharVector) root.getVector("note")).setNull(i);
                        } else {
                            ((IntVector) root.getVector("qty")).setSafe(i, rng.nextInt(1_000));
                            ((BitVector) root.getVector("flag")).setSafe(i, rng.nextBoolean() ? 1 : 0);
                            ((VarCharVector) root.getVector("note")).setSafe(i,
                                    ("n".repeat(i % 20) + row).getBytes(StandardCharsets.UTF_8));
                        }
                        ((VarCharVector) root.getVector("sym")).setSafe(i,
                                SYMBOLS[rng.nextInt(SYMBOLS.length)].getBytes(StandardCharsets.UTF_8));
                        if (i % 7 == 0) {
                            ((VarCharVector) root.getVector("tag")).setNull(i);
                        } else {
                            ((VarCharVector) root.getVector("tag")).setSafe(i,
                                    SYMBOLS[rng.nextInt(SYMBOLS.length)].getBytes(StandardCharsets.UTF_8));
                        }
                        if (i % 11 == 0) {
                            ((DecimalVector) root.getVector("amount")).setNull(i);
                            ((Decimal256Vector) root.getVector("big")).setNull(i);
                        } else {
                            ((DecimalVector) root.getVector("amount")).setSafe(i,
                                    BigDecimal.valueOf(rng.nextLong(-99_999_999L, 99_999_999L), 2));
                            // a few values past 128 bits, the rest small, both signs
                            BigInteger unscaled = BigInteger.valueOf(rng.nextInt(-1_000_000, 1_000_000));
                            if (i % 13 == 0) {
                                unscaled = BigInteger.TEN.pow(39).subtract(BigInteger.valueOf(row));
                                if (i % 2 == 1) {
                                    unscaled = unscaled.negate();
                                }
                            }
                            ((Decimal256Vector) root.getVector("big")).setSafe(i, new BigDecimal(unscaled, 3));
                        }
                        ((TimeMicroVector) root.getVector("clock")).setSafe(i, row * 997 % 86_400_000_000L);
                        if (i % 6 == 0) {
                            ((DateDayVector) root.getVector("day")).setNull(i);
                            ((TimeStampMicroTZVector) root.getVector("at")).setNull(i);
                        } else {
                            ((DateDayVector) root.getVector("day")).setSafe(i, (int) (row % 40_000) - 10_000);
                            ((TimeStampMicroTZVector) root.getVector("at")).setSafe(i,
                                    1_700_000_000_000_000L + row * 1_000_003L);
                        }
                        // the top bit set on about half the rows, where a signed read goes negative
                        ((UInt1Vector) root.getVector("u8")).setSafe(i, (int) (row * 7 & 0xFF));
                        ((UInt2Vector) root.getVector("u16")).setSafe(i, (int) (row * 131 & 0xFFFF));
                        ((UInt4Vector) root.getVector("u32")).setSafe(i, (int) (row * 2_654_435_761L));
                        ((UInt8Vector) root.getVector("u64")).setSafe(i, row * 0x9E37_79B9_7F4A_7C15L);
                        if (i % 5 == 0) {
                            ((Float2Vector) root.getVector("half")).setNull(i);
                        } else {
                            ((Float2Vector) root.getVector("half")).setSafeWithPossibleTruncate(i,
                                    rng.nextInt(-4_000, 4_000) / 4f);
                        }
                        writeNested(root, i, row, rng);
                        byte[] blob = new byte[i % 30];
                        rng.nextBytes(blob);
                        ((VarBinaryVector) root.getVector("blob")).setSafe(i, blob);
                    }
                    root.setRowCount(BATCH);
                    try (ArrowArray array = ArrowArray.allocateNew(JNI_ALLOCATOR);
                         ArrowSchema arrowSchema = ArrowSchema.allocateNew(JNI_ALLOCATOR)) {
                        Data.exportVectorSchemaRoot(JNI_ALLOCATOR, root, null, array, arrowSchema);
                        writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
                    }
                }
            }
        }
    }

    /// Row `i` of the nested columns: lists of 0 to 4 ints with some null elements and some null
    /// lists, a 3-float vector, and a struct that is null every 8th row and present with both fields
    /// null every 9th: the row a struct without its own validity exported as null (#825).
    private static void writeNested(VectorSchemaRoot root, int i, long row, Random rng) {
        ListVector nums = (ListVector) root.getVector("nums");
        if (i % 10 == 0) {
            nums.setNull(i);
        } else {
            IntVector items = (IntVector) nums.getDataVector();
            int start = nums.startNewValue(i);
            int size = i % 5;
            for (int k = 0; k < size; k++) {
                if ((i + k) % 7 == 0) {
                    items.setNull(start + k);
                } else {
                    items.setSafe(start + k, rng.nextInt(-500, 500));
                }
            }
            nums.endValue(i, size);
        }
        FixedSizeListVector vec = (FixedSizeListVector) root.getVector("vec");
        Float4Vector coords = (Float4Vector) vec.getDataVector();
        vec.setNotNull(i);
        for (int k = 0; k < 3; k++) {
            coords.setSafe(i * 3 + k, rng.nextInt(10_000) / 8f);
        }
        StructVector pt = (StructVector) root.getVector("pt");
        BigIntVector x = pt.getChild("x", BigIntVector.class);
        VarCharVector label = pt.getChild("label", VarCharVector.class);
        if (i % 8 == 0) {
            pt.setNull(i);
            return;
        }
        pt.setIndexDefined(i);
        if (i % 9 == 0) {
            x.setNull(i);
            label.setNull(i);
            return;
        }
        x.setSafe(i, row * 3);
        if (i % 3 == 0) {
            label.setNull(i);
        } else {
            label.setSafe(i, SYMBOLS[i % SYMBOLS.length].getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void fullScanMatchesJni() throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When: [ArrowOracle] reads it through both readers and compares their Arrow schemas and rows
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all());

        // Then
        assertThat(rows).isEqualTo(2L * BATCH);
    }

    @Test
    void filteredScanMatchesJni() throws IOException {
        // Given: a range cutting into the second chunk, so zones are pruned and a chunk is cut by rows
        long from = BATCH + 5_000L;

        // When
        long rows = ArrowOracle.assertSameRead(file,
                ScanOptions.all().withFilter(ScanFilter.gte(ColumnName.of("id"), from)));

        // Then
        assertThat(rows).isEqualTo(2L * BATCH - from);
    }

    /// A filter on each dtype whose vortex-jni literal is not the value's own type (#831): a literal
    /// of the wrong type is refused by Rust or compared against the raw storage, so these need the
    /// column's dtype to build. Temporal values are the raw storage in the column's unit, as
    /// vortex-java's filter takes them.
    static Stream<Arguments> literalDtypes() {
        return Stream.of(
                Arguments.of("u8 past 127", ScanFilter.gt(ColumnName.of("u8"), 200)),
                Arguments.of("u16 past 32767", ScanFilter.gte(ColumnName.of("u16"), 40_000)),
                Arguments.of("u32 past 2^31", ScanFilter.lt(ColumnName.of("u32"), 3_000_000_000L)),
                Arguments.of("u64 past 2^63", ScanFilter.gt(ColumnName.of("u64"), Long.MIN_VALUE + 1_000)),
                Arguments.of("f16", ScanFilter.lt(ColumnName.of("half"), -12.5f)),
                Arguments.of("decimal128", ScanFilter.gte(ColumnName.of("amount"), new BigDecimal("123.4"))),
                Arguments.of("decimal256", ScanFilter.lt(ColumnName.of("big"), new BigDecimal("-500.125"))),
                Arguments.of("date, days", ScanFilter.lt(ColumnName.of("day"), 0)),
                Arguments.of("time, micros", ScanFilter.eq(ColumnName.of("clock"), 997L * 4_242)),
                Arguments.of("timestamp UTC, micros",
                        ScanFilter.gte(ColumnName.of("at"), 1_700_000_000_000_000L + 30_000L * 1_000_003L)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("literalDtypes")
    void filterOnEachLiteralDtypeMatchesJni(String name, ScanFilter filter) throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll, and a filter that keeps some rows of it
        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all().withFilter(filter));

        // Then: both kept the same rows, and not none, where any filter would agree
        assertThat(rows).isPositive().isLessThan(2L * BATCH);
    }

    /// Row ranges (#830), each against vortex-jni's own `rowRangeBegin`/`rowRangeEnd`: the range
    /// comes first, then the filter inside it, then the limit, as Rust's `ScanBuilder` applies them.
    static Stream<Arguments> rowRanges() {
        long total = 2L * BATCH;
        ColumnName id = ColumnName.of("id");
        return Stream.of(
                Arguments.of("inside the first chunk", ScanOptions.all().withRowRange(ScanRowRange.of(100, 9_000)),
                        8_900L),
                Arguments.of("across the chunk boundary",
                        ScanOptions.all().withRowRange(ScanRowRange.of(BATCH - 777, BATCH + 4_321)), 5_098L),
                Arguments.of("a filter and a limit inside it",
                        ScanOptions.all().withRowRange(ScanRowRange.of(BATCH - 777, total))
                                .withFilter(ScanFilter.gte(ColumnName.of("qty"), 500)).withLimit(ScanLimit.of(700)),
                        700L),
                Arguments.of("a filter on the range's own rows",
                        ScanOptions.columns(id).withRowRange(ScanRowRange.of(10, 20))
                                .withFilter(ScanFilter.lt(id, 15L)), 5L),
                Arguments.of("empty", ScanOptions.all().withRowRange(ScanRowRange.of(5_000, 5_000)), 0L),
                Arguments.of("reversed, so empty", ScanOptions.all().withRowRange(ScanRowRange.of(6_000, 5_000)), 0L),
                Arguments.of("starting past the last row",
                        ScanOptions.all().withRowRange(ScanRowRange.of(total + 10, total + 20)), 0L),
                Arguments.of("to the last row", ScanOptions.all().withRowRange(ScanRowRange.of(total - 3, total)),
                        3L),
                Arguments.of("past the last row",
                        ScanOptions.all().withRowRange(ScanRowRange.of(total - 3, total + 100)), 3L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rowRanges")
    void rowRangeScanMatchesJni(String name, ScanOptions options, long expectedRows) throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    /// Row selections (#841), each against vortex-jni's own `selectionIndices`/`selectionMode`: the
    /// selection applies inside the row range, then the filter, then the limit, as Rust's
    /// `ScanBuilder`. The file's two chunks split at row `BATCH`, so the sparse cases select rows on
    /// both sides of it and a chunk the selection keeps no row of is skipped.
    static Stream<Arguments> selections() {
        long total = 2L * BATCH;
        ColumnName id = ColumnName.of("id");
        return Stream.of(
                Arguments.of("include, across the chunks",
                        ScanOptions.all().withSelection(ScanSelection.include(0, 5, BATCH - 1, BATCH, total - 1)), 5L),
                Arguments.of("include, one chunk only",
                        ScanOptions.all().withSelection(ScanSelection.include(BATCH + 1, BATCH + 2)), 2L),
                Arguments.of("include, a dense run",
                        ScanOptions.all().withSelection(ScanSelection.include(LongStream.range(100, 9_000).toArray())),
                        8_900L),
                Arguments.of("include, past the last row",
                        ScanOptions.all().withSelection(ScanSelection.include(10, total + 5)), 1L),
                Arguments.of("include nothing", ScanOptions.all().withSelection(ScanSelection.include()), 0L),
                Arguments.of("exclude, across the chunks and past the last row",
                        ScanOptions.all().withSelection(ScanSelection.exclude(0, 7, BATCH, total - 1, total + 3)),
                        total - 4),
                Arguments.of("exclude nothing", ScanOptions.all().withSelection(ScanSelection.exclude()), total),
                Arguments.of("include inside a row range",
                        ScanOptions.all().withRowRange(ScanRowRange.of(2, BATCH))
                                .withSelection(ScanSelection.include(1, 2, 100, BATCH + 1)), 2L),
                Arguments.of("exclude inside a row range",
                        ScanOptions.all().withRowRange(ScanRowRange.of(0, 10))
                                .withSelection(ScanSelection.exclude(5, 6)), 8L),
                Arguments.of("include and a filter",
                        ScanOptions.columns(id).withSelection(ScanSelection.include(5, 100, 200, BATCH + 3))
                                .withFilter(ScanFilter.gte(id, 100L)), 3L),
                Arguments.of("exclude, a filter and a limit",
                        ScanOptions.all().withSelection(ScanSelection.exclude(LongStream.range(0, 1_000).toArray()))
                                .withFilter(ScanFilter.lt(id, 3_000L)).withLimit(ScanLimit.of(700)), 700L),
                Arguments.of("include and a limit",
                        ScanOptions.all().withSelection(ScanSelection.include(3, 4, 5, BATCH + 1))
                                .withLimit(ScanLimit.of(3)), 3L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("selections")
    void selectionScanMatchesJni(String name, ScanOptions options, long expectedRows) throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    @Test
    void limitedScanMatchesJni() throws IOException {
        // Given: a limit inside the first chunk, so the export sees a row-range slice of it
        int limit = 10_001;

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all().withLimit(ScanLimit.of(limit)));

        // Then
        assertThat(rows).isEqualTo(limit);
    }
}
