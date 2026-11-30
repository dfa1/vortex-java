package io.github.dfa1.vortex.integration;

import dev.hardwood.InputFile;
import dev.hardwood.metadata.RepetitionType;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.reader.RowReader;
import dev.hardwood.schema.ColumnSchema;
import dev.hardwood.schema.FileSchema;
import io.github.dfa1.vortex.csv.CsvExporter;
import io.github.dfa1.vortex.csv.ExportOptions;
import io.github.dfa1.vortex.parquet.ParquetImporter;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/// Oracle vs SUT correctness test for the parquet importer.
///
/// Oracle: hardwood reads the parquet file row-by-row and emits a CSV using the same
/// formatting rules as `CsvExporter` (`Long.toString` / `Double.toString` / raw string).
///
/// SUT: `ParquetImporter` converts the parquet file to a Vortex file, then
/// `CsvExporter` exports it to CSV.
///
/// A zero-diff between the two CSVs proves the Java parquet importer preserves every
/// value exactly.
///
/// Tagged `slow` (~14 s for ~3M rows): skipped locally, run on CI. Ordered first: one test of
/// 27-63 s on a CI runner, the longest class, so it bounds the run unless it starts at once.
@Tag("slow")
@Order(1)
class TaxiParquetOracleVsJavaIntegrationTest {

    // NYC Yellow Taxi 2024-01, cached under LocalHttpCache.ROOT.
    private static final String TAXI_URL =
            "https://d37ci6vzurychx.cloudfront.net/trip-data/yellow_tripdata_2024-01.parquet";
    private static final String TAXI_NAME = "yellow_tripdata_2024-01.parquet";

    // CsvExporter writes RFC 4180 records (FastCSV's default), whatever the platform: not newLine()
    private static final String RECORD_SEPARATOR = "\r\n";

    @Test
    void parquetImport_csvExport_matchesDirectParquetRead(@TempDir Path tmp) throws Exception {
        // Given
        Path taxiParquet = LocalHttpCache.downloadIfMissingOrSkip(
                tmp, LocalHttpCache.ROOT, URI.create(TAXI_URL), TAXI_NAME);

        Path oracleCsv = tmp.resolve("oracle.csv");
        Path sutVortex = tmp.resolve("sut.vortex");
        Path sutCsv = tmp.resolve("sut.csv");

        // When — oracle: hardwood → CSV
        writeOracleCsv(taxiParquet, oracleCsv);

        // When — SUT: parquet → vortex → CSV
        ParquetImporter.importParquet(taxiParquet, sutVortex);
        try (BufferedWriter writer = Files.newBufferedWriter(sutCsv)) {
            CsvExporter.exportCsv(sutVortex, writer, ExportOptions.defaults());
        }

        // Then — zero diff, compared without loading either 3M-line file into the heap
        long result = Files.mismatch(oracleCsv, sutCsv);
        assertThat(result).as(() -> firstDifferentLine(oracleCsv, sutCsv)).isEqualTo(-1L);
    }

    /// The first line where the two files differ: built only when [Files#mismatch] found a
    /// difference, for the assertion message.
    private static String firstDifferentLine(Path expected, Path actual) {
        try (BufferedReader e = Files.newBufferedReader(expected);
             BufferedReader a = Files.newBufferedReader(actual)) {
            long line = 1;
            while (true) {
                String expectedLine = e.readLine();
                String actualLine = a.readLine();
                if (!Objects.equals(expectedLine, actualLine)) {
                    return "line " + line + ": expected <" + expectedLine + "> but was <" + actualLine + ">";
                }
                if (expectedLine == null) {
                    return "the files differ only in line terminators";
                }
                line++;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @SuppressWarnings("SameParameterValue")
    private static void writeOracleCsv(Path parquet, Path csv) throws IOException {
        try (ParquetFileReader pfr = ParquetFileReader.open(InputFile.of(parquet));
             RowReader rows = pfr.rowReader();
             BufferedWriter out = Files.newBufferedWriter(csv)) {

            FileSchema schema = pfr.getFileSchema();
            List<ColumnSchema> cols = schema.getColumns();

            // header
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < cols.size(); c++) {
                if (c > 0) {
                    sb.append(',');
                }
                sb.append(cols.get(c).name());
            }
            out.write(sb.toString());
            out.write(RECORD_SEPARATOR);

            // rows — same formatting rules as CsvExporter.cellValue()
            while (rows.hasNext()) {
                rows.next();
                sb.setLength(0);
                for (int c = 0; c < cols.size(); c++) {
                    if (c > 0) {
                        sb.append(',');
                    }
                    sb.append(formatCell(cols.get(c), rows));
                }
                out.write(sb.toString());
                out.write(RECORD_SEPARATOR);
            }
        }
    }

    /// Formats a parquet cell using the same rules as `CsvExporter.cellValue`: a null field
    /// renders as an empty CSV field regardless of the column's type, matching how a
    /// `MaskedArray`'s validity bit — not a type-specific zero default — decides nullness.
    ///
    /// @param col    the column schema
    /// @param reader the row reader positioned at the current row
    /// @return the formatted cell string
    private static String formatCell(ColumnSchema col, RowReader reader) {
        String name = col.name();
        if (col.repetitionType() == RepetitionType.OPTIONAL && reader.isNull(name)) {
            return "";
        }
        return switch (col.type()) {
            case INT32 -> Integer.toString(reader.getInt(name));
            case INT64 -> Long.toString(reader.getLong(name));
            case FLOAT -> Float.toString(reader.getFloat(name));
            case DOUBLE -> Double.toString(reader.getDouble(name));
            case BOOLEAN -> Boolean.toString(reader.getBoolean(name));
            case BYTE_ARRAY -> reader.getString(name);
            default -> throw new UnsupportedOperationException(
                    "unsupported parquet type: " + col.type() + " (column: " + name + ")");
        };
    }
}
