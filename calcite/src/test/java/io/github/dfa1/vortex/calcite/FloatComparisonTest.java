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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// Comparisons Calcite evaluates itself, not pushed into the scan, follow DuckDB's float order too
/// (#896): every `NaN` equals every other and sorts above every value, and `-0.0 = 0.0`. Calcite's own
/// operators follow IEEE 754, where `NaN = NaN` is false and `1.0 < NaN` too. The expected counts
/// are DuckDB 2.0.1's over the same rows.
///
/// `t` holds `(x, y)`: `(NaN, NaN)`, `(1, NaN)`, `(-0.0, 0.0)`, `(2, 1)`, `(-NaN, NaN)`.
class FloatComparisonTest {

    private static final ColumnName X = ColumnName.of("x");
    private static final ColumnName Y = ColumnName.of("y");
    // javac may fold -Double.NaN to the canonical NaN: spell the sign bit out
    private static final double NEG_NAN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void write() throws Exception {
        file = tmp.resolve("t.vortex");
        DType.Struct schema = DType.structBuilder().field(X, DTypes.F64).field(Y, DTypes.F64).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(X, new double[]{Double.NaN, 1.0, -0.0, 2.0, NEG_NAN},
                    Y, new double[]{Double.NaN, Double.NaN, 0.0, 1.0, Double.NaN}));
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT COUNT(*) FROM vtx.t WHERE x = y                                  | 3",
            "SELECT COUNT(*) FROM vtx.t WHERE x < y                                  | 1",
            "SELECT COUNT(*) FROM vtx.t WHERE x > y                                  | 1",
            "SELECT COUNT(*) FROM vtx.t WHERE x <> y                                 | 2",
            "SELECT COUNT(*) FROM vtx.t WHERE x >= y                                 | 4",
            "SELECT COUNT(*) FROM vtx.t WHERE x IS DISTINCT FROM y                   | 2",
            "SELECT COUNT(*) FROM vtx.t WHERE x BETWEEN 0.0 AND y                    | 4",
            "SELECT COUNT(*) FROM vtx.t WHERE x > 1.5 OR y = 0.0                     | 4",
            "SELECT SUM(CASE WHEN x = y THEN 1 ELSE 0 END) FROM vtx.t                | 3",
            "SELECT COUNT(*) FROM vtx.t a JOIN vtx.t b ON a.x = b.y                  | 8",
            "SELECT COUNT(*) FROM (SELECT y FROM vtx.t GROUP BY y HAVING MAX(x) >= CAST('NaN' AS DOUBLE)) | 1",
            // the pushed forms still answer as DuckDB does
            "SELECT COUNT(*) FROM vtx.t WHERE x > 1.0                                | 3",
            "SELECT COUNT(*) FROM vtx.t WHERE x = CAST('NaN' AS DOUBLE)              | 2",
            "SELECT COUNT(*) FROM vtx.t WHERE x IN (1.0, 2.0)                        | 2",
            "SELECT COUNT(*) FROM vtx.t WHERE x = 0.0 OR x = 2.0                     | 2"})
    void comparisonsFollowDuckDb(String sql, long expected) throws Exception {
        // Given — the file written in write()

        // When
        long result;
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("t", file));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            result = rs.getLong(1);
        }

        // Then
        assertThat(result).isEqualTo(expected);
    }
}
