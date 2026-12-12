package io.github.dfa1.vortex.calcite;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/// Covers [VortexCalcite#connect(String, Map)] — the one-call JDBC entry point: it registers the
/// schema, the aggregate push-down rule auto-fires through it, and a reserved-word column is
/// queryable when back-tick quoted.
class VortexCalciteTest {

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void writeFile() throws Exception {
        // A small three-zone legacy file; the OHLC schema includes reserved-word columns (date, open, close).
        file = LegacyFiles.file("ohlc-30000-10000.vortex", f -> OhlcGenerator.writeLegacy(f, 30_000, 10_000));
    }

    @Test
    void connect_registersSchemaAndPushesAggregateWithNoScan() throws Exception {
        // Given a connection opened through the helper (no manual DriverManager/unwrap/add)
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("ohlc", file))) {

            // When a whole-table SUM is explained — the rule must auto-register via VortexTableScan
            String plan;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("explain plan for select sum(volume) from vtx.ohlc")) {
                rs.next();
                plan = rs.getString(1);
            }

            // Then it is answered from zone-map stats — no data segment decoded
            assertThat(plan).doesNotContain("TableScan");
        }
    }

    @Test
    void connect_reservedWordColumnsAreQueryableUnquoted() throws Exception {
        // Given the OHLC table has columns named close and open — both SQL reserved words (CLOSE /
        // OPEN cursor) that the stock parser rejects unquoted
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("ohlc", file))) {

            // When they are selected UNQUOTED — the Babel parser accepts reserved words as identifiers
            long rows = 0;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("select close, open from vtx.ohlc")) {
                while (rs.next()) {
                    rows++;
                }
            }

            // Then the query runs and returns every row, no back-ticks needed
            assertThat(rows).isEqualTo(30_000);
        }
    }

    @Test
    void connect_typeKeywordColumnStillNeedsQuoting() throws Exception {
        // Given the `date` column: even Babel keeps DATE reserved (it begins a date literal,
        // DATE '2020-01-01'), so it is the residual case that still needs quoting
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("ohlc", file))) {

            // When `date` is double-quoted
            long rows = 0;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("select \"date\" from vtx.ohlc")) {
                while (rs.next()) {
                    rows++;
                }
            }

            // Then it resolves to the column and returns every row
            assertThat(rows).isEqualTo(30_000);
        }
    }

    @Test
    void connect_sqlToolSortOnTypeKeywordColumn_runs() throws Exception {
        // Given the query IntelliJ's table editor sends when a table is opened sorted by `date`:
        // it quotes with the standard double quote, whatever the driver's own quoting is, so a
        // connection that only understood back-ticks failed to parse it
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("ohlc", file))) {

            // When it runs
            long rows = 0;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT t.*\nFROM vtx.ohlc t\nORDER BY \"date\" DESC")) {
                while (rs.next()) {
                    rows++;
                }
            }

            // Then it parses and returns every row
            assertThat(rows).isEqualTo(30_000);
        }
    }

    @Test
    void connect_identifierQuoteString_isTheDoubleQuoteTheParserAccepts() throws Exception {
        // Given a connection
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("ohlc", file))) {

            // When a tool asks which quote to wrap identifiers in
            String result = conn.getMetaData().getIdentifierQuoteString();

            // Then it is the one the parser accepts
            assertThat(result).isEqualTo("\"");
        }
    }

    @Test
    void connect_nullArguments_throw() {
        // Given / When / Then — both arguments are required
        assertThatNullPointerException().isThrownBy(() -> VortexCalcite.connect(null, Map.of()));
        assertThatNullPointerException().isThrownBy(() -> VortexCalcite.connect("vtx", null));
    }
}
