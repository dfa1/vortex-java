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

/// SQL holds `-0.0 = 0.0`, while a pushed filter compares floats in total order, as Rust's do,
/// where `-0.0 < 0.0`. Pushed as is, `x = 0.0` dropped the `-0.0` row; Rust's `10_floats.slt`
/// ("signed-zero IN/OR pruning") caught it through the Calcite adapter.
class SignedZeroFilterTest {

    private static final ColumnName X = ColumnName.of("x");

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void write() throws Exception {
        file = tmp.resolve("zeros.vortex");
        DType.Struct schema = DType.structBuilder().field(X, DTypes.F64).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(X, new double[]{-1.0, -0.0, 0.0, 1.0}));
        }
    }

    @ParameterizedTest(name = "WHERE {0} -> {1} rows")
    @CsvSource(delimiter = '|', value = {
            "x = 0.0          | 2",
            "x = -0.0         | 2",
            "x <> 0.0         | 2",
            "x < 0.0          | 1",
            "x <= 0.0         | 3",
            "x > -0.0         | 1",
            "x >= -0.0        | 3",
            "x IN (0.0, 2.0)  | 2",
            "x = 0.0 OR x = 1.0 | 3"})
    void bothZerosCompareAsSqlDoes(String where, long expected) throws Exception {
        // Given
        String sql = "SELECT COUNT(*) FROM vtx.zeros WHERE " + where;

        // When
        long result;
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("zeros", file));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            result = rs.getLong(1);
        }

        // Then
        assertThat(result).isEqualTo(expected);
    }
}
