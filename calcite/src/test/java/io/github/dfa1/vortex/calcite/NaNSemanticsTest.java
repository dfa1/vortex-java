package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// SQL over Vortex orders floats as DuckDB does: `NaN` equals itself and sorts above every value,
/// `+Infinity` included. Calcite's own operators follow IEEE 754 instead (`NaN` unordered, equal to
/// nothing, skipped by `MIN`/`MAX`); Rust's `1_aggregates_edge_cases_floats.slt` caught the
/// difference.
///
/// `nan` holds `NaN, 1, 2`, `negnan` `-NaN, 1, 2` and `allnan` only `NaN`. `zoned` holds `1, 2` then `NaN, 3` in two
/// zones: the second's max statistic is 3, as min/max skip `NaN`, so `x > 5` must not prune it.
class NaNSemanticsTest {

    private static final ColumnName X = ColumnName.of("x");
    // javac may fold -Double.NaN to the canonical NaN: spell the sign bit out
    private static final double NEG_NAN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);

    @TempDir
    static Path tmp;
    private static Map<String, Path> tables;

    @BeforeAll
    static void write() throws Exception {
        tables = Map.of(
                "nan", write("nan", new double[]{Double.NaN, 1.0, 2.0}),
                "allnan", write("allnan", new double[]{Double.NaN, Double.NaN}),
                "zoned", write("zoned", new double[]{1.0, 2.0}, new double[]{Double.NaN, 3.0}),
                "real", writeReal(),
                "negnan", write("negnan", new double[]{NEG_NAN, 1.0, 2.0}),
                "zeros", write("zeros", new double[]{Double.NaN, 0.0, -0.0}),
                "orezs", write("orezs", new double[]{Double.NaN, -0.0, 0.0}),
                "mixed", write("mixed", new double[]{1.0, Double.NaN, Double.NEGATIVE_INFINITY, -0.0,
                        Double.POSITIVE_INFINITY, NEG_NAN, -1.0}),
                // no NaN, so the statistics answer MIN/MAX/SUM, as literals
                "edges", write("edges", new double[]{-0.0, 1.0, Double.POSITIVE_INFINITY}));
    }

    private static Path write(String name, double[]... chunks) throws Exception {
        Path file = tmp.resolve(name + ".vortex");
        DType.Struct schema = DType.structBuilder().field(X, DTypes.F64).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            for (double[] chunk : chunks) {
                w.writeChunk(Map.of(X, chunk));
            }
        }
        return file;
    }

    // an F32 column reaches Calcite as REAL: the total-order MIN/MAX must take it, and a REAL cast
    // compares at float precision (0.1f widened is not the double 0.1)
    private static Path writeReal() throws Exception {
        Path file = tmp.resolve("real.vortex");
        DType.Struct schema = DType.structBuilder().field(X, DTypes.F32).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(X, new float[]{Float.NaN, 0.1f, 2.0f}));
        }
        return file;
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT MAX(x) FROM vtx.nan                                   | NaN",
            "SELECT MIN(x) FROM vtx.nan                                   | 1.0",
            "SELECT MAX(x) FROM vtx.allnan                                | NaN",
            "SELECT MIN(x) FROM vtx.allnan                                | NaN",
            "SELECT COUNT(*) FROM vtx.nan WHERE x = CAST('NaN' AS DOUBLE) | 1",
            "SELECT COUNT(*) FROM vtx.nan WHERE x > 1.0                   | 2",
            "SELECT COUNT(*) FROM vtx.nan WHERE x < CAST('Infinity' AS DOUBLE) | 2",
            "SELECT COUNT(*) FROM vtx.zoned WHERE x > 5.0                 | 1",
            "SELECT MAX(x) FROM vtx.zoned WHERE x > 1.5                   | NaN",
            "SELECT MAX(x) FROM vtx.real                                  | NaN",
            "SELECT MIN(x) FROM vtx.real                                  | 0.1",
            "SELECT COUNT(*) FROM vtx.real WHERE x = CAST('0.1' AS REAL)  | 1",
            // -NaN is NaN to DuckDB; the reader's total order puts it below -Infinity
            "SELECT COUNT(*) FROM vtx.negnan WHERE x < 0.5                | 0",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x <= 0.0               | 0",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x > 1.0                | 2",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x <> 1.0               | 2",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x = CAST('NaN' AS DOUBLE)  | 1",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x >= CAST('NaN' AS DOUBLE) | 1",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x < CAST('NaN' AS DOUBLE)  | 2",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x <= CAST('NaN' AS DOUBLE) | 3",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x > CAST('NaN' AS DOUBLE)  | 0",
            "SELECT COUNT(*) FROM vtx.negnan WHERE x <> CAST('NaN' AS DOUBLE) | 2",
            "SELECT MAX(x) FROM vtx.negnan                                | NaN",
            // the zeros tie, and DuckDB keeps the later one (the NaN keeps the statistics out of it)
            "SELECT MIN(x) FROM vtx.zeros                                 | -0.0",
            "SELECT MIN(x) FROM vtx.orezs                                 | 0.0",
            "SELECT MIN(x) FROM vtx.edges                                 | -0.0",
            "SELECT MAX(x) FROM vtx.edges                                 | Infinity",
            "SELECT SUM(x) FROM vtx.edges                                 | Infinity",
            "SELECT x FROM vtx.edges ORDER BY x LIMIT 1                   | -0.0"})
    void floatsCompareAsDuckDbDoes(String sql, String expected) throws Exception {
        // Given — the files written in write()

        // When
        List<String> result = rows(sql);

        // Then
        assertThat(result).containsExactly(expected);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT x FROM vtx.nan ORDER BY x                  | 1.0;2.0;NaN",
            "SELECT x FROM vtx.nan ORDER BY x DESC             | NaN;2.0;1.0",
            "SELECT x FROM vtx.mixed ORDER BY x                | -Infinity;-1.0;-0.0;1.0;Infinity;NaN;NaN",
            "SELECT x FROM vtx.mixed ORDER BY x DESC           | NaN;NaN;Infinity;1.0;-0.0;-1.0;-Infinity",
            "SELECT x FROM vtx.mixed ORDER BY x DESC LIMIT 3   | NaN;NaN;Infinity",
            "SELECT x FROM vtx.mixed ORDER BY x LIMIT 2 OFFSET 1 | -1.0;-0.0",
            "SELECT x FROM vtx.real ORDER BY x DESC            | NaN;2.0;0.1"})
    void orderByPutsNaNLast(String sql, String expected) throws Exception {
        // Given — the files written in write()

        // When
        List<String> result = rows(sql);

        // Then
        assertThat(String.join(";", result)).isEqualTo(expected);
    }

    private static List<String> rows(String sql) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection conn = VortexCalcite.connect("vtx", tables);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }
}
