package io.github.dfa1.vortex.integration;

import dev.hardwood.InputFile;
import dev.hardwood.metadata.RepetitionType;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.reader.RowReader;
import dev.hardwood.schema.ColumnSchema;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.parquet.ParquetImporter;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// The Parquet importer against a direct Parquet read, on a real file: the NYC Yellow Taxi
/// 2024-01 month, about 3M rows of integers, timestamps, doubles, strings and nulls. hardwood
/// (the oracle) reads the Parquet rows, [VortexReader] the file `ParquetImporter` wrote, and every
/// cell must match: integers, booleans and strings by value, floats bit for bit, nulls as nulls.
///
/// Tagged `slow` (a 50 MB download, ~3M rows): skipped locally, run on CI.
@Tag("slow")
class TaxiParquetOracleVsJavaIntegrationTest {

    // NYC Yellow Taxi 2024-01, cached under LocalHttpCache.ROOT.
    private static final String TAXI_URL =
            "https://d37ci6vzurychx.cloudfront.net/trip-data/yellow_tripdata_2024-01.parquet";
    private static final String TAXI_NAME = "yellow_tripdata_2024-01.parquet";

    @Test
    void parquetImport_preservesEveryCell(@TempDir Path tmp) throws Exception {
        // Given
        Path taxiParquet = LocalHttpCache.downloadIfMissingOrSkip(
                tmp, LocalHttpCache.ROOT, URI.create(TAXI_URL), TAXI_NAME);
        Path vortex = tmp.resolve("taxi.vortex");

        // When
        ParquetImporter.importParquet(taxiParquet, vortex);

        // Then — every row of both, cell by cell; the month has about 3M trips
        long result = compareEveryCell(taxiParquet, vortex);
        assertThat(result).isGreaterThan(2_900_000L);
    }

    /// Walks the Parquet rows and the Vortex chunks in step, failing on the first cell that
    /// differs or on either side running out first; returns the number of rows compared.
    private static long compareEveryCell(Path parquet, Path vortex) throws Exception {
        try (ParquetFileReader pfr = ParquetFileReader.open(InputFile.of(parquet));
             RowReader rows = pfr.rowReader();
             VortexReader reader = VortexReader.open(vortex);
             var scan = reader.scan(ScanOptions.all())) {
            List<ColumnSchema> cols = pfr.getFileSchema().getColumns();
            long row = 0;
            while (scan.hasNext()) {
                try (Chunk chunk = scan.next()) {
                    Array[] columns = new Array[cols.size()];
                    for (int c = 0; c < cols.size(); c++) {
                        columns[c] = chunk.column(ColumnName.of(cols.get(c).name()));
                    }
                    for (long i = 0; i < chunk.rowCount(); i++, row++) {
                        if (!rows.hasNext()) {
                            fail("the Vortex file has more rows than the Parquet file's " + row);
                        }
                        rows.next();
                        for (int c = 0; c < cols.size(); c++) {
                            compareCell(cols.get(c), rows, columns[c], i, row);
                        }
                    }
                }
            }
            if (rows.hasNext()) {
                fail("the Parquet file has more rows than the Vortex file's " + row);
            }
            return row;
        }
    }

    /// One cell. A plain check, not an AssertJ assertion: this runs some 57M times.
    private static void compareCell(ColumnSchema col, RowReader rows, Array column, long i, long row) {
        String name = col.name();
        boolean parquetNull = col.repetitionType() == RepetitionType.OPTIONAL && rows.isNull(name);
        Array values = column;
        if (column instanceof MaskedArray masked) {
            if (!masked.isValid(i)) {
                if (!parquetNull) {
                    fail("row " + row + ", " + name + ": null in Vortex, a value in Parquet");
                }
                return;
            }
            values = masked.inner();
        }
        if (parquetNull) {
            fail("row " + row + ", " + name + ": a value in Vortex, null in Parquet");
        }
        boolean same = switch (col.type()) {
            case INT32 -> rows.getInt(name) == ((IntArray) values).getInt(i);
            case INT64 -> rows.getLong(name) == ((LongArray) values).getLong(i);
            case FLOAT -> Float.floatToIntBits(rows.getFloat(name)) == Float.floatToIntBits(((FloatArray) values).getFloat(i));
            case DOUBLE -> Double.doubleToLongBits(rows.getDouble(name))
                    == Double.doubleToLongBits(((DoubleArray) values).getDouble(i));
            case BOOLEAN -> rows.getBoolean(name) == ((BoolArray) values).getBoolean(i);
            case BYTE_ARRAY -> rows.getString(name).equals(((VarBinArray) values).getString(i));
            default -> throw new UnsupportedOperationException(
                    "unsupported parquet type: " + col.type() + " (column: " + name + ")");
        };
        if (!same) {
            fail("row " + row + ", " + name + ": Vortex differs from Parquet");
        }
    }
}
