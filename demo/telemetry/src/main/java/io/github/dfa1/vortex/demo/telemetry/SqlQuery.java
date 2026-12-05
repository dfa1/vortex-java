package io.github.dfa1.vortex.demo.telemetry;

import io.github.dfa1.vortex.calcite.VortexCalcite;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.impl.ViewTable;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/// SQL over the sealed files through vortex-java's Calcite adapter, for `POST /sql`.
///
/// The adapter maps one `.vortex` file to one table, and the store is many files, so each query
/// registers them as `files.f0`, `files.f1`, ... and a view `logs` that is their `UNION ALL`:
///
/// ```sql
/// select service, count(*) as errors from logs where level = 'ERROR' group by service
/// ```
///
/// Calcite pushes filters, projections and aggregates into each file's scan, so the zone maps
/// still skip what the `where` clause rules out.
final class SqlQuery {

    /// Most rows a response holds; a bigger result is cut, and the response says so.
    static final int MAX_ROWS = 10_000;

    private SqlQuery() {
    }

    /// Runs `sql` over `files` and returns the result as CSV, a header line first.
    ///
    /// @throws IllegalArgumentException when there is no sealed file yet, or the SQL is invalid
    static String csv(List<Path> files, String sql) {
        if (files.isEmpty()) {
            throw new IllegalArgumentException("no sealed file yet: POST /flush first");
        }
        Map<String, Path> tables = new LinkedHashMap<>();
        for (int i = 0; i < files.size(); i++) {
            tables.put("f" + i, files.get(i));
        }
        try (Connection connection = VortexCalcite.connect("files", tables)) {
            SchemaPlus root = connection.unwrap(CalciteConnection.class).getRootSchema();
            // quoted: a view is parsed with Calcite's default rules, which upper-case bare names
            String union = tables.keySet().stream().map(t -> "select * from \"files\".\"" + t + "\"")
                    .collect(Collectors.joining(" union all "));
            root.add("logs", ViewTable.viewMacro(root, union, List.of(), List.of("logs"), false));
            try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
                return toCsv(rows);
            }
        } catch (SQLException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    private static String toCsv(ResultSet rows) throws SQLException {
        ResultSetMetaData meta = rows.getMetaData();
        int columns = meta.getColumnCount();
        StringBuilder out = new StringBuilder();
        for (int c = 1; c <= columns; c++) {
            out.append(c > 1 ? "," : "").append(field(meta.getColumnLabel(c)));
        }
        out.append('\n');
        int count = 0;
        while (rows.next()) {
            if (count++ == MAX_ROWS) {
                out.append("# cut at ").append(MAX_ROWS).append(" rows\n");
                break;
            }
            for (int c = 1; c <= columns; c++) {
                Object value = rows.getObject(c);
                out.append(c > 1 ? "," : "").append(value == null ? "" : field(value.toString()));
            }
            out.append('\n');
        }
        return out.toString();
    }

    // RFC 4180: quote a field holding a comma, quote or line break, doubling its quotes
    private static String field(String value) {
        if (value.chars().noneMatch(c -> c == ',' || c == '"' || c == '\n' || c == '\r')) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
