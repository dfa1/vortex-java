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

/// Windows and an aggregate's own ordering follow DuckDB's float order, as a plain `MIN`/`MAX` and
/// `ORDER BY` do: a window `MAX` is `NaN` when any value is (#908), and ordering a window or an
/// aggregate by a float holding `NaN` or an infinity answers instead of failing (#909). The expected
/// rows are DuckDB 2.0.1's.
///
/// `t` holds `(i, x)`: `(1, NaN)`, `(2, 1)`, `(3, 2)`, `(4, Infinity)`.
class FloatWindowTest {

    private static final ColumnName I = ColumnName.of("i");
    private static final ColumnName X = ColumnName.of("x");

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void write() throws Exception {
        file = tmp.resolve("t.vortex");
        DType.Struct schema = DType.structBuilder().field(I, DTypes.I64).field(X, DTypes.F64).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(I, new long[]{1, 2, 3, 4},
                    X, new double[]{Double.NaN, 1.0, 2.0, Double.POSITIVE_INFINITY}));
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT MAX(x) OVER () FROM vtx.t ORDER BY i                 | NaN;NaN;NaN;NaN",
            "SELECT MIN(x) OVER () FROM vtx.t ORDER BY i                 | 1.0;1.0;1.0;1.0",
            "SELECT MAX(x) OVER (ORDER BY i) FROM vtx.t ORDER BY i       | NaN;NaN;NaN;NaN",
            "SELECT COUNT(*) OVER (ORDER BY x) FROM vtx.t ORDER BY i     | 4;1;2;3",
            "SELECT ROW_NUMBER() OVER (ORDER BY x) FROM vtx.t ORDER BY i | 4;1;2;3",
            "SELECT LISTAGG(CAST(i AS VARCHAR), ',') WITHIN GROUP (ORDER BY x) FROM vtx.t | 2,3,4,1",
            // a frame offset is a constant the window reads past its input's columns, which the keys shift
            "SELECT MAX(x) OVER (ORDER BY i ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM vtx.t ORDER BY i | NaN;NaN;2.0;Infinity",
            "SELECT ROW_NUMBER() OVER (ORDER BY x DESC) FROM vtx.t ORDER BY i | 1;4;3;2",
            "SELECT MAX(x) OVER (PARTITION BY MOD(i, 2)) FROM vtx.t ORDER BY i | NaN;Infinity;NaN;Infinity",
            "SELECT MIN(x) OVER (PARTITION BY MOD(i, 2) ORDER BY x) FROM vtx.t ORDER BY i | 2.0;1.0;2.0;1.0"})
    void windowsOrderFloatsAsDuckDbDoes(String sql, String expected) throws Exception {
        // Given — the file written in write()

        // When
        List<String> rows = new ArrayList<>();
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("t", file));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        String result = String.join(";", rows);

        // Then
        assertThat(result).isEqualTo(expected);
    }
}
