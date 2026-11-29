package io.github.dfa1.vortex.csv;

import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.WriteSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ForkJoinPool;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class CsvImporterTest {

    @Test
    void infersTypedColumnsAndRoundTrips(@TempDir Path tmp) throws Exception {
        // Given
        Path csv = tmp.resolve("data.csv");
        Files.writeString(csv, "id,price,active,name\n1,1.5,true,Alice\n2,2.7,false,Bob\n");
        Path vortex = tmp.resolve("data.vortex");

        // When
        CsvImporter.importCsv(csv, vortex);

        // Then
        try (VortexReader reader = VortexReader.open(vortex)) {
            assertThat(reader.dtype()).isInstanceOf(DType.Struct.class);
            DType.Struct schema = (DType.Struct) reader.dtype();
            assertThat(schema.fieldNames().stream().map(ColumnName::value).toList()).containsExactly("id", "price", "active", "name");
            // inferred numbers and booleans are nullable, text is not (#592)
            assertThat(schema.fieldTypes().get(0)).isEqualTo(DTypes.I64.asNullable());
            assertThat(schema.fieldTypes().get(1)).isEqualTo(DTypes.F64.asNullable());
            assertThat(schema.fieldTypes().get(2)).isEqualTo(DTypes.BOOL.asNullable());
            assertThat(schema.fieldTypes().get(3)).isEqualTo(DTypes.UTF8);

            try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                assertThat(iter.hasNext()).isTrue();
                try (Chunk chunk = iter.next()) {
                    assertThat(chunk.rowCount()).isEqualTo(2);
                    LongArray ids = (LongArray) MaskedArray.unwrap(chunk.column(ColumnName.of("id"))).inner();
                    assertThat(ids.getLong(0)).isEqualTo(1L);
                    assertThat(ids.getLong(1)).isEqualTo(2L);
                    VarBinArray names = chunk.column(ColumnName.of("name"));
                    assertThat(names.getString(0)).isEqualTo("Alice");
                    assertThat(names.getString(1)).isEqualTo("Bob");
                }
            }
        }
    }

    /// The import returns the writer's summary (#728), so a caller need not reopen the file for its
    /// size or statistics. The empty `id` cell checks the summary carries the null the CSV holds.
    @Test
    void returnsTheSummaryOfTheWrittenFile(@TempDir Path tmp) throws Exception {
        // Given
        Path csv = tmp.resolve("data.csv");
        Files.writeString(csv, "id,name\n1,Alice\n,Bob\n3,Carol\n");
        Path vortex = tmp.resolve("data.vortex");

        // When
        WriteSummary result = CsvImporter.importCsv(csv, vortex);

        // Then
        assertThat(result.fileSize()).isEqualTo(Files.size(vortex));
        assertThat(result.rowCount()).isEqualTo(3);
        assertThat(result.columns()).containsOnlyKeys(ColumnName.of("id"), ColumnName.of("name"));
        assertThat(result.columns().get(ColumnName.of("id")).stats())
                .extracting(ArrayStats::nullCount, ArrayStats::min, ArrayStats::max)
                .containsExactly(1L, 1L, 3L);
    }

    @Test
    void usesCustomDelimiter(@TempDir Path tmp) throws Exception {
        // Given
        Path csv = tmp.resolve("data.csv");
        Files.writeString(csv, "id;name\n1;Alice\n2;Bob\n");
        Path vortex = tmp.resolve("data.vortex");

        // When
        CsvImporter.importCsv(csv, vortex, ImportOptions.defaults().withDelimiter(';').withWriteOptions(WriteOptions.defaults()));

        // Then
        try (VortexReader reader = VortexReader.open(vortex)) {
            DType.Struct schema = (DType.Struct) reader.dtype();
            assertThat(schema.fieldNames().stream().map(ColumnName::value).toList()).containsExactly("id", "name");
        }
    }

    @Test
    void generatesHeadersWhenMissing(@TempDir Path tmp) throws Exception {
        // Given
        Path csv = tmp.resolve("data.csv");
        Files.writeString(csv, "1,Alice\n2,Bob\n");
        Path vortex = tmp.resolve("data.vortex");

        // When
        CsvImporter.importCsv(csv, vortex, ImportOptions.defaults().withHeader(false).withWriteOptions(WriteOptions.defaults()));

        // Then
        try (VortexReader reader = VortexReader.open(vortex)) {
            DType.Struct schema = (DType.Struct) reader.dtype();
            assertThat(schema.fieldNames().stream().map(ColumnName::value).toList()).containsExactly("col0", "col1");
        }
    }

    @Test
    void respectsSchemaOverride(@TempDir Path tmp) throws Exception {
        // Given
        Path csv = tmp.resolve("data.csv");
        Files.writeString(csv, "value\n42\n99\n");
        Path vortex = tmp.resolve("data.vortex");
        DType.Struct forcedSchema = new DType.Struct(
                java.util.List.of(ColumnName.of("value")),
                java.util.List.of(DTypes.UTF8),
                false);

        // When
        CsvImporter.importCsv(csv, vortex, ImportOptions.defaults().withSchema(forcedSchema));

        // Then
        try (VortexReader reader = VortexReader.open(vortex)) {
            DType.Struct schema = (DType.Struct) reader.dtype();
            assertThat(schema.fieldTypes().getFirst()).isEqualTo(DTypes.UTF8);
            try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                assertThat(iter.hasNext()).isTrue();
                try (Chunk chunk = iter.next()) {
                    VarBinArray values = chunk.column(ColumnName.of("value"));
                    assertThat(values.getString(0)).isEqualTo("42");
                }
            }
        }
    }

    @Test
    void emptyCellsInNumberAndBooleanColumnsAreNull(@TempDir Path tmp) throws Exception {
        // Given: qty and active have one empty cell, bc is empty everywhere, name has an empty
        // text cell (#592: the numbers and booleans were stored as 0 and false)
        String text = "id,qty,active,name,bc\n1,5,true,a,\n2,,,,\n3,0,false,c,\n";
        Path csv = tmp.resolve("empties.csv");
        Files.writeString(csv, text);
        Path vortex = tmp.resolve("empties.vortex");
        Path exported = tmp.resolve("exported.csv");

        // When
        CsvImporter.importCsv(csv, vortex);
        CsvExporter.exportCsv(vortex, exported, ExportOptions.defaults());

        // Then: numbers and booleans nullable, text keeps "", and a null exports as an empty cell
        // again, so the file round-trips where zeros would have read back as "0"
        try (VortexReader reader = VortexReader.open(vortex)) {
            DType.Struct schema = (DType.Struct) reader.dtype();
            assertThat(schema.fieldTypes()).containsExactly(DTypes.I64.asNullable(), DTypes.I64.asNullable(),
                    DTypes.BOOL.asNullable(), DTypes.UTF8, DTypes.I64.asNullable());
        }
        assertThat(Files.readAllLines(exported)).isEqualTo(text.lines().toList());
    }

    @Test
    void anEmptyCellAfterTheInferredRowsIsNull(@TempDir Path tmp) throws Exception {
        // Given: qty has no empty cell in the rows types are inferred from, then one in the last
        // row; it must still be a null, not a 0 and not a failed import
        int rows = ImportOptions.defaults().chunkSize() + 10;
        StringBuilder text = new StringBuilder("id,qty\n");
        for (int i = 0; i < rows; i++) {
            text.append(i).append(',').append(i == rows - 1 ? "" : String.valueOf(i % 9)).append('\n');
        }
        Path csv = tmp.resolve("late-empty.csv");
        Files.writeString(csv, text);
        Path vortex = tmp.resolve("late-empty.vortex");
        Path exported = tmp.resolve("late-empty-exported.csv");

        // When
        CsvImporter.importCsv(csv, vortex);
        CsvExporter.exportCsv(vortex, exported, ExportOptions.defaults());

        // Then
        assertThat(Files.readAllLines(exported)).isEqualTo(text.toString().lines().toList());
    }

    @ParameterizedTest
    @MethodSource("numberAndBooleanTypes")
    void anEmptyCellInANonNullableSchemaColumnFails(DType type, @TempDir Path tmp) throws Exception {
        // Given: a quoted "" is an empty cell (a bare empty line in a one-column file is skipped);
        // a non-nullable number or boolean has no value to store for it (#592: it stored 0 or false)
        Path csv = tmp.resolve("schema.csv");
        Files.writeString(csv, "qty\n1\n\"\"\n");
        ImportOptions options = ImportOptions.defaults().withSchema(DType.structBuilder()
                .field(ColumnName.of("qty"), type)
                .build());

        // When
        Throwable result = catchThrowable(() -> CsvImporter.importCsv(csv, tmp.resolve("schema.vortex"), options));

        // Then
        assertThat(result).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("column 'qty' has an empty cell");
    }

    @ParameterizedTest
    @MethodSource("numberAndBooleanTypes")
    void aSchemaColumnTheFileLacksIsNullWhenNullable(DType type, @TempDir Path tmp) throws Exception {
        // Given: the schema has one more column than the file, which is empty in every row
        Path csv = tmp.resolve("short.csv");
        Files.writeString(csv, "id\n1\n2\n");
        Path vortex = tmp.resolve("short.vortex");
        ImportOptions options = ImportOptions.defaults().withSchema(DType.structBuilder()
                .field(ColumnName.of("id"), DTypes.I64)
                .field(ColumnName.of("extra"), type.asNullable())
                .build());

        // When
        CsvImporter.importCsv(csv, vortex, options);

        // Then: every row of the extra column is null
        try (VortexReader reader = VortexReader.open(vortex);
             ScanIterator iter = reader.scan(ScanOptions.all());
             Chunk chunk = iter.next()) {
            MaskedArray.Unwrapped result = MaskedArray.unwrap(chunk.column(ColumnName.of("extra")));
            assertThat(result.validity()).isNotNull();
            assertThat(result.validity().getBoolean(0)).isFalse();
            assertThat(result.validity().getBoolean(1)).isFalse();
        }
    }

    @ParameterizedTest
    @MethodSource("numberAndBooleanTypes")
    void aSchemaColumnTheFileLacksFailsWhenNotNullable(DType type, @TempDir Path tmp) throws Exception {
        // Given: before #592 the missing column was written as zeros or false
        Path csv = tmp.resolve("short.csv");
        Files.writeString(csv, "id\n1\n2\n");
        ImportOptions options = ImportOptions.defaults().withSchema(DType.structBuilder()
                .field(ColumnName.of("id"), DTypes.I64)
                .field(ColumnName.of("extra"), type)
                .build());

        // When
        Throwable result = catchThrowable(() -> CsvImporter.importCsv(csv, tmp.resolve("short.vortex"), options));

        // Then
        assertThat(result).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("the CSV has no column for 'extra'");
    }

    @Test
    void aNullableTextSchemaStoresEmptyCellsAsNull(@TempDir Path tmp) throws Exception {
        // Given: inferred text keeps "", but a schema asking for nullable text gets null
        Path csv = tmp.resolve("text.csv");
        Files.writeString(csv, "id,name\n1,a\n2,\n");
        Path vortex = tmp.resolve("text.vortex");
        ImportOptions options = ImportOptions.defaults().withSchema(DType.structBuilder()
                .field(ColumnName.of("id"), DTypes.I64)
                .field(ColumnName.of("name"), DTypes.UTF8.asNullable())
                .build());

        // When
        CsvImporter.importCsv(csv, vortex, options);

        // Then
        try (VortexReader reader = VortexReader.open(vortex);
             ScanIterator iter = reader.scan(ScanOptions.all());
             Chunk chunk = iter.next()) {
            MaskedArray.Unwrapped name = MaskedArray.unwrap(chunk.column(ColumnName.of("name")));
            assertThat(name.validity()).isNotNull();
            assertThat(name.validity().getBoolean(0)).isTrue();
            assertThat(name.validity().getBoolean(1)).isFalse();
        }
    }

    @Test
    void chunksWrittenInTheBackgroundKeepFileOrder(@TempDir Path tmp) throws Exception {
        // Given: two full chunks and a partial one, so each is converted while the next is parsed
        int rows = 2 * ImportOptions.defaults().chunkSize() + 123;
        StringBuilder text = new StringBuilder("id\n");
        for (int i = 0; i < rows; i++) {
            text.append(i).append('\n');
        }
        Path csv = tmp.resolve("ordered.csv");
        Files.writeString(csv, text);
        Path vortex = tmp.resolve("ordered.vortex");

        // When
        CsvImporter.importCsv(csv, vortex);

        // Then: every row back once, in file order
        long expected = 0;
        try (VortexReader reader = VortexReader.open(vortex);
             ScanIterator iter = reader.scan(ScanOptions.all())) {
            while (iter.hasNext()) {
                try (Chunk chunk = iter.next()) {
                    LongArray ids = (LongArray) MaskedArray.unwrap(chunk.column(ColumnName.of("id"))).inner();
                    for (int i = 0; i < chunk.rowCount(); i++) {
                        assertThat(ids.getLong(i)).isEqualTo(expected++);
                    }
                }
            }
        }
        assertThat(expected).isEqualTo(rows);
    }

    @Test
    void aBadValueAfterTheFirstChunkFailsWithItsOwnException(@TempDir Path tmp) throws Exception {
        // Given: the first chunk infers a long column; a later chunk, converted on the background
        // thread, holds a value that is not one
        int rows = ImportOptions.defaults().chunkSize() + 10;
        StringBuilder text = new StringBuilder("qty\n");
        for (int i = 0; i < rows; i++) {
            text.append(i == rows - 1 ? "N/A" : String.valueOf(i)).append('\n');
        }
        Path csv = tmp.resolve("late.csv");
        Files.writeString(csv, text);
        Path vortex = tmp.resolve("late.vortex");

        // When
        Throwable result = catchThrowable(() -> CsvImporter.importCsv(csv, vortex));

        // Then: the conversion's own exception, not the executor's wrapper around it
        assertThat(result).isInstanceOf(NumberFormatException.class).hasMessageContaining("N/A");
    }

    @ParameterizedTest
    @CsvSource({
            "I8, -128, -128", "I8, 127, 127", "U8, 255, 255", "I16, -32768, -32768", "U16, 65535, 65535",
            "I32, -2147483648, -2147483648", "U32, 4294967295, 4294967295",
            "U64, 18446744073709551615, -1", "U64, 9223372036854775808, -9223372036854775808",
            "U64, 123, 123", "I64, -9223372036854775808, -9223372036854775808"})
    void parseInteger_acceptsEachTypesBounds(PType ptype, String text, long expected) {
        // Given: the extremes of each type; a U64 above Long.MAX_VALUE comes back as its bits
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        // When
        long result = CsvImporter.parseInteger(ptype, "c", bytes, 0, bytes.length);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"I8, -129", "I8, 128", "U8, -1", "U8, 256", "I16, 32768", "U16, 65536", "U16, -1",
            "I32, 2147483648", "U32, 4294967296", "U32, -1", "U64, -1"})
    void parseInteger_rejectsAValueOutOfRange(PType ptype, String text) {
        // Given: one past each bound, which a cast would silently wrap
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        // When
        Throwable result = catchThrowable(() -> CsvImporter.parseInteger(ptype, "c", bytes, 0, bytes.length));

        // Then
        assertThat(result).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("column 'c' has " + text + ", which is out of range for " + ptype);
    }

    @Test
    void parseInteger_rejectsANegativeLongU64() {
        // Given: 19+ bytes take Long.parseUnsignedLong, which refuses a sign
        byte[] bytes = "-9223372036854775808".getBytes(StandardCharsets.UTF_8);

        // When
        Throwable result = catchThrowable(() -> CsvImporter.parseInteger(PType.U64, "c", bytes, 0, bytes.length));

        // Then
        assertThat(result).isInstanceOf(NumberFormatException.class);
    }

    @Test
    void aSchemaWithNarrowTypesStoresThem(@TempDir Path tmp) throws Exception {
        // Given: every integer width, signed and not, and F32, with an empty cell in a nullable one
        Path csv = tmp.resolve("narrow.csv");
        Files.writeString(csv, """
            a,b,c,d,e,f,g,h,i
            -1,255,-2,65535,-3,4294967295,-4,18446744073709551615,1.5
            1,,2,0,3,0,4,0,-0.25
            """);
        Path vortex = tmp.resolve("narrow.vortex");
        DType.Struct schema = DType.structBuilder()
                .field(ColumnName.of("a"), DTypes.I8)
                .field(ColumnName.of("b"), DTypes.U8.asNullable())
                .field(ColumnName.of("c"), DTypes.I16)
                .field(ColumnName.of("d"), DTypes.U16)
                .field(ColumnName.of("e"), DTypes.I32)
                .field(ColumnName.of("f"), DTypes.U32)
                .field(ColumnName.of("g"), DTypes.I64)
                .field(ColumnName.of("h"), DTypes.U64)
                .field(ColumnName.of("i"), DTypes.F32)
                .build();
        Path exported = tmp.resolve("narrow-exported.csv");

        // When
        CsvImporter.importCsv(csv, vortex, ImportOptions.defaults().withSchema(schema));
        CsvExporter.exportCsv(vortex, exported, ExportOptions.defaults());

        // Then: the file keeps the schema's types, and every value, unsigned ones included, reads back
        try (VortexReader reader = VortexReader.open(vortex)) {
            assertThat(reader.dtype()).isEqualTo(schema);
        }
        assertThat(Files.readAllLines(exported)).isEqualTo(Files.readAllLines(csv));
    }

    @Test
    void withSchemaRejectsATypeCsvCannotProduce() {
        // Given: a type no CSV text parses into, refused when the schema is set, not at the first chunk
        DType.Struct schema = DType.structBuilder()
                .field(ColumnName.of("id"), DTypes.I64)
                .field(ColumnName.of("half"), DTypes.F16)
                .build();

        // When
        Throwable result = catchThrowable(() -> ImportOptions.defaults().withSchema(schema));

        // Then
        assertThat(result).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("column 'half'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0", "+5", "-42", "123456789012345678", "1234567890123456789",
            "9223372036854775807", "-9223372036854775808", "9223372036854775808", "1_0", " 1", "1e3",
            "-", "+", "--1", "١٢٣", "12a"})
    void parseLong_agreesWithLongParseLong(String text) {
        // Given: 18 digits stay on the byte path, longer, signed-only and non-ASCII digits fall back
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Object expected = parsed(() -> Long.parseLong(text));

        // When
        Object result = parsed(() -> CsvImporter.parseLong(bytes, 0, bytes.length));

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0", "-0.0", "+1.5", "364.99", "007.50", "1.", ".5", ".", "-", "1.2.3", "1e3",
            " 1.5", "NaN", "Infinity", "0x1p3", "1.5d", "9007199254740993", "9007199254740992.5",
            "123456789012345678", "1234567890123456789", "0.1234567890123456789012", "3.14159265358979323846"})
    void parseDouble_agreesWithDoubleParseDouble(String text) {
        // Given: the fast path's edges (2^53, 22 fraction digits, 18 digits) and everything it hands back
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Object expected = parsedDouble(() -> Double.parseDouble(text));

        // When
        Object result = parsedDouble(() -> CsvImporter.parseDouble(bytes, 0, bytes.length));

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5})
    void parseDouble_agreesWithDoubleParseDoubleOnRandomDecimals(long seed) {
        // Given: decimals of up to 18 digits with up to 22 fraction digits, bit-for-bit
        java.util.Random random = new java.util.Random(seed);
        for (int k = 0; k < 4_000; k++) {
            long digits = random.nextLong() >>> (1 + random.nextInt(63));
            int fraction = random.nextInt(23);
            String text = new java.math.BigDecimal(java.math.BigInteger.valueOf(digits), fraction).toPlainString();
            if (random.nextBoolean()) {
                text = "-" + text;
            }
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

            // When
            double result = CsvImporter.parseDouble(bytes, 0, bytes.length);

            // Then
            assertThat(Double.doubleToRawLongBits(result)).as(text)
                    .isEqualTo(Double.doubleToRawLongBits(Double.parseDouble(text)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "abcdefg", "abcdefgh", "abcdefghi", "abcdefghé", "éabcdefghijklmnop"})
    void isAscii_findsAHighByteAnywhere(String text) {
        // Given: lengths around the 8-byte word, the high byte in the word part and in the tail
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);

        // When
        boolean result = CsvImporter.isAscii(bytes, 0, bytes.length);

        // Then
        assertThat(result).isEqualTo(text.chars().allMatch(c -> c < 0x80));
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", "tRuE", "true ", "false", "t", "truee", "trué", "true"})
    void parseBoolean_agreesWithBooleanParseBoolean(String text) {
        // Given
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        boolean expected = Boolean.parseBoolean(text);

        // When
        boolean result = CsvImporter.parseBoolean(bytes, 0, bytes.length);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @Test
    void utf8_replacesMalformedBytesAsTheDecoderDoes() {
        // Given: a lone lead byte between ASCII, which FastCSV's decoding turned into U+FFFD
        byte[] bytes = {'a', (byte) 0xc3, 'b'};

        // When
        byte[] result = CsvImporter.utf8(bytes, 0, bytes.length);

        // Then
        assertThat(new String(result, StandardCharsets.UTF_8)).isEqualTo("a�b");
    }

    @Test
    void buildChunkOnAnExecutorKeepsTheColumnsAndTheirOrder() throws IOException {
        // Given: a column of each kind, so every conversion path runs off the caller thread
        DType.Struct schema = DType.structBuilder()
                .field(ColumnName.of("id"), DTypes.I64)
                .field(ColumnName.of("price"), DTypes.F64)
                .field(ColumnName.of("name"), DTypes.UTF8)
                .build();
        ColumnChunk rows = new ColumnChunk(2);
        try (CsvByteReader reader = new CsvByteReader(
                new ByteArrayInputStream("1,1.5,a\n2,2.5,b\n".getBytes(StandardCharsets.UTF_8)), ',')) {
            while (reader.readRecord(rows)) {
                // read both rows
            }
        }

        // When
        var result = CsvImporter.buildChunk(schema, rows, ForkJoinPool.commonPool());

        // Then: strings come out as their UTF-8 bytes, which the writer takes for a Utf8 column
        assertThat(result.keySet()).extracting(ColumnName::value).containsExactly("id", "price", "name");
        assertThat((long[]) result.get(ColumnName.of("id"))).containsExactly(1L, 2L);
        assertThat((double[]) result.get(ColumnName.of("price"))).containsExactly(1.5, 2.5);
        assertThat((byte[][]) result.get(ColumnName.of("name"))).isDeepEqualTo(new byte[][]{
                "a".getBytes(StandardCharsets.UTF_8), "b".getBytes(StandardCharsets.UTF_8)});
    }

    /// The parsed value's bits, or the exception's class and message when parsing fails.
    private static Object parsedDouble(DoubleSupplier parse) {
        try {
            return Double.doubleToRawLongBits(parse.getAsDouble());
        } catch (NumberFormatException e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    /// The parsed value, or the exception's class and message when parsing fails.
    private static Object parsed(LongSupplier parse) {
        try {
            return parse.getAsLong();
        } catch (NumberFormatException e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    /// The column types that have no stand-in for an empty cell: every type but text.
    private static Stream<DType> numberAndBooleanTypes() {
        return Stream.of(DTypes.I64, DTypes.F64, DTypes.BOOL);
    }
}
