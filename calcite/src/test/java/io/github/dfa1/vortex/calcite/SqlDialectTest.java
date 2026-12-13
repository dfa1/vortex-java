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

/// The SQL a Vortex connection speaks leans to DuckDB's and PostgreSQL's (#897): names match in any
/// case, and PostgreSQL's functions come on top of the standard ones. Rust's sqllogictest corpus
/// builds its data with `repeat` and `lpad` in lower case, which a case-sensitive connection only
/// resolved spelled `REPEAT` and `LPAD`.
class SqlDialectTest {

    private static final ColumnName PRICE = ColumnName.of("price");

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void write() throws Exception {
        file = tmp.resolve("t.vortex");
        DType.Struct schema = DType.structBuilder().field(PRICE, DTypes.I64).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(PRICE, new long[]{7}));
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT repeat('ab', 3) FROM vtx.t                | ababab",
            "SELECT lpad(CAST(price AS VARCHAR), 4, '0') FROM vtx.t | 0007",
            "SELECT REPEAT('x', 2) FROM vtx.t                 | xx",
            "SELECT PRICE FROM VTX.T                          | 7",
            "SELECT \"Price\" FROM vtx.t                      | 7"})
    void speaksDuckDbFlavoredSql(String sql, String expected) throws Exception {
        // Given — the file written in write()

        // When
        String result;
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("t", file));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            result = rs.getString(1);
        }

        // Then
        assertThat(result).isEqualTo(expected);
    }
}
