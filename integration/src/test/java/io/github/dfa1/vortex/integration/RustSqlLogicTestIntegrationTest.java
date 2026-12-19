package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.calcite.VortexCalcite;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.integration.SqlLogicTestFile.Query;
import io.github.dfa1.vortex.integration.SqlLogicTestFile.Record;
import io.github.dfa1.vortex.integration.SqlLogicTestFile.Statement;
import io.github.dfa1.vortex.jdbc.JdbcImportOptions;
import io.github.dfa1.vortex.jdbc.JdbcImporter;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.impl.ViewTable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Rust's own SQL logic tests (`vortex-sqllogictest/slt` at the pinned vortex-jni tag, copied
/// verbatim to `slt/rust/`) run against vortex-java through the Calcite adapter (#893): the expected
/// answers come from Rust's engines, not from us.
///
/// Each file runs on two engines, which differ only in the writer: `java`, where vortex-java writes
/// every `COPY ... TO` file, and `jni`, where vortex-jni writes the same rows. vortex-java reads both.
/// The runner formats cells as DataFusion's runner does and so also carries its label: `onlyif
/// datafusion` records run, `onlyif duckdb` ones do not. A record that cannot run here is listed in
/// `slt/rust/SKIPS` with the reason; a wrong answer is a bug, never a skip.
class RustSqlLogicTestIntegrationTest {

    private static final String CORPUS = "slt/rust";
    /// `COPY (query) TO 'file'`, the corpus's only way to write.
    /// Statement patterns match after `run`'s `withoutSemicolon`, so carry no `;`/whitespace tail (it backtracks).
    private static final Pattern COPY = Pattern.compile("(?is)COPY\\s*\\((.*)\\)\\s*TO\\s*'([^']+)'");
    /// A quoted `.vortex` path, read as a table (DuckDB and DataFusion's `FROM 'file'`).
    private static final Pattern FILE = Pattern.compile("'([^']+\\.vortex)'");
    private static final Pattern CREATE_VIEW = Pattern.compile("(?is)CREATE\\s+VIEW\\s+(\\w+)\\s+AS\\s+(.*)");
    private static final Pattern GENERATE_SERIES = Pattern.compile(
            "(?i)generate_series\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s+(?:AS\\s+)?(\\w+)\\((\\w+)\\)");
    /// A quoted text literal, with the `CAST(` it may be the operand of; found left to right, so
    /// each match pairs its own quotes.
    private static final Pattern TEXT_LITERAL = Pattern.compile("(?i)(CAST\\(\\s*)?'[^']*+(?:''[^']*+)*+'");
    private static final Pattern DROP_VIEW = Pattern.compile("(?i)DROP\\s+VIEW\\s+(?:IF\\s+EXISTS\\s+)?(\\w+)");

    /// The writer of the files a test reads.
    enum Engine {
        JAVA, JNI;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }

        Set<String> labels() {
            return Set.of(label(), "datafusion");
        }
    }

    @TempDir
    Path workRoot;

    @TestFactory
    Stream<DynamicNode> rustCorpus() throws IOException, URISyntaxException {
        Path corpus = Path.of(getClass().getClassLoader().getResource(CORPUS).toURI());
        Map<String, String> skips = skips(corpus.resolve("SKIPS"));
        List<Path> files;
        try (Stream<Path> list = Files.list(corpus)) {
            files = list.filter(p -> p.getFileName().toString().endsWith(".slt"))
                    .sorted(Comparator.comparingInt(RustSqlLogicTestIntegrationTest::number)).toList();
        }
        return Stream.of(Engine.values()).map(engine -> DynamicContainer.dynamicContainer(
                engine.label(), files.stream().map(file -> fileNode(engine, file, skips))));
    }

    private DynamicNode fileNode(Engine engine, Path file, Map<String, String> skips) {
        String name = file.getFileName().toString();
        List<Record> records;
        try {
            records = SqlLogicTestFile.parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Run run = new Run(engine, workRoot.resolve(engine.label()).resolve(name));
        List<DynamicNode> tests = new ArrayList<>();
        for (Record record : records) {
            if (!record.runsOn(engine.labels())) {
                continue;
            }
            String id = name + ":" + record.line();
            tests.add(DynamicTest.dynamicTest(id, () -> {
                // Given — the record, unless SKIPS lists it
                String skip = skips.get(id);
                Assumptions.assumeTrue(skip == null, () -> "SKIPS: " + skip);

                // When / Then — execute asserts the record's expected outcome
                run.execute(record);
            }));
        }
        return DynamicContainer.dynamicContainer(name, tests);
    }

    /// The leading number of `12_integers.slt`, so files run in the corpus's order.
    private static int number(Path file) {
        String name = file.getFileName().toString();
        return Integer.parseInt(name.substring(0, name.indexOf('_')));
    }

    /// Rewrites DuckDB and DataFusion SQL the corpus uses into Calcite's, where the meaning is the
    /// same: `x::T` casts, `!=`, `[a, b]` list literals, `generate_series`, `string_agg`,
    /// `contains`, and `avg` of an integer, which Calcite keeps an integer.
    static String dialect(String sql) {
        String s = sql.replaceAll("('[^']*'|\\b[\\w.]+)::(\\w+)", "CAST($1 AS $2)")
                .replace("!=", "<>")
                .replaceAll("(?i)\\bstring_agg\\(", "LISTAGG(")
                .replaceAll("(?i)\\bcontains\\(\\s*(\\w+)\\s*,\\s*('[^']*')\\s*\\)", "POSITION($2 IN $1) > 0")
                .replaceAll("(?i)\\bavg\\(\\s*(\\w+)\\s*\\)", "avg(CAST($1 AS DOUBLE))")
                .replaceAll("\\(\\s*\\[", "(ARRAY[");
        return GENERATE_SERIES.matcher(s).replaceAll(m -> Matcher.quoteReplacement(
                LongStream.rangeClosed(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)))
                        .mapToObj(i -> "(" + i + ")")
                        .collect(Collectors.joining(", ", "(VALUES ", ") AS " + m.group(3) + "(" + m.group(4) + ")"))));
    }

    /// Casts every text literal of `sql` that is not already a `CAST` operand to `VARCHAR`.
    private static String varcharLiterals(String sql) {
        return TEXT_LITERAL.matcher(sql).replaceAll(m -> Matcher.quoteReplacement(
                m.group(1) != null ? m.group() : "CAST(" + m.group() + " AS VARCHAR)"));
    }

    /// `file.slt:line reason` per line; `#` comments.
    private static Map<String, String> skips(Path path) throws IOException {
        Map<String, String> skips = new HashMap<>();
        for (String line : Files.readAllLines(path)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int space = line.indexOf(' ');
            skips.put(line.substring(0, space), line.substring(space + 1).strip());
        }
        return skips;
    }

    /// One file on one engine: its work directory and the views its statements created.
    private static final class Run {

        private final Engine engine;
        private final Path workDir;
        private final Map<String, String> views;

        Run(Engine engine, Path workDir) {
            this.engine = engine;
            this.workDir = workDir;
            this.views = new LinkedHashMap<>();
        }

        void execute(Record record) throws Exception {
            Files.createDirectories(workDir);
            switch (record) {
                case Statement s when s.expectError() -> assertThatThrownBy(() -> run(s.sql()))
                        .as("statement at line %d must fail", s.line()).isInstanceOf(Exception.class);
                case Statement s -> run(s.sql());
                case Query q when q.expectError() -> assertThatThrownBy(() -> run(q.sql()))
                        .as("query at line %d must fail", q.line()).isInstanceOf(Exception.class);
                case Query q -> check(q, run(q.sql()));
            }
        }

        private void check(Query query, Result result) {
            assertThat(result.types()).as("column types").isEqualTo(query.types());
            List<List<String>> rows = new ArrayList<>(result.rows());
            switch (query.sort()) {
                case ROWSORT -> rows.sort((a, b) -> Arrays.compare(a.toArray(String[]::new), b.toArray(String[]::new)));
                case VALUESORT -> rows = rows.stream().flatMap(List::stream).sorted().map(List::of).toList();
                case NOSORT -> {
                    // as returned
                }
            }
            List<String> actual = rows.stream().map(row -> String.join(" ", row).stripTrailing()).toList();
            List<String> expected = query.expected().stream().map(String::stripTrailing).toList();
            assertThat(actual).isEqualTo(expected);
        }

        /// Runs `sql` and returns its rows, or a one-row count for `COPY`.
        private Result run(String raw) throws SQLException, IOException {
            String sql = dialect(withoutSemicolon(raw)).replace("${TMP_FILE}", workDir.resolve("tmp.vortex").toString())
                    .replace("${WORK_DIR}", workDir.toString())
                    .replace("$__TEST_DIR__", workDir.toString()); // sqllogictest-rs's own temp directory
            Matcher copy = COPY.matcher(sql);
            if (copy.matches()) {
                return copy(copy.group(1), Path.of(copy.group(2)));
            }
            Matcher create = CREATE_VIEW.matcher(sql);
            if (create.matches()) {
                views.put(create.group(1), create.group(2));
                return Result.EMPTY;
            }
            Matcher drop = DROP_VIEW.matcher(sql);
            if (drop.matches()) {
                views.remove(drop.group(1));
                return Result.EMPTY;
            }
            Map<String, Path> tables = new LinkedHashMap<>();
            String query = qualifyStructs(tables(sql, tables), tables);
            Map<String, String> viewSql = new LinkedHashMap<>();
            views.forEach((name, body) -> viewSql.put(name, tables(body, tables)));
            try (Connection connection = connect(tables, viewSql);
                 java.sql.Statement statement = connection.createStatement()) {
                if (!statement.execute(query)) {
                    return Result.EMPTY;
                }
                try (ResultSet rs = statement.getResultSet()) {
                    return Result.of(rs);
                }
            }
        }

        /// `COPY (query) TO 'file'`: the query's rows written by this engine's writer, its count
        /// the result.
        private Result copy(String query, Path target) throws SQLException, IOException {
            Map<String, Path> tables = new LinkedHashMap<>();
            // Calcite types a text literal CHAR(n) and pads the shorter ones in a VALUES list, which
            // the import would store padded; DuckDB and DataFusion write them as they are
            StructLiterals structs = StructLiterals.rewrite(query);
            String select = tables(varcharLiterals(structs.sql()), tables);
            Path written = engine == Engine.JAVA ? target : target.resolveSibling(target.getFileName() + ".java");
            Files.deleteIfExists(written);
            long rows;
            try (Connection connection = connect(tables, Map.of())) {
                rows = JdbcImporter.importQuery(connection, select, written, structTypes(connection, select, structs))
                        .rowCount();
            }
            if (engine == Engine.JNI) {
                Files.deleteIfExists(target);
                WriteParityOracle.rewriteWithJni(written, target);
                Files.delete(written);
            }
            return new Result("I", List.of(List.of(Long.toString(rows))));
        }

        /// The import options declaring each STRUCT column's type, which JDBC cannot give: the
        /// literals' types, matched to the STRUCT columns in order (each row repeats the same shape).
        private static JdbcImportOptions structTypes(Connection connection, String select, StructLiterals structs)
                throws SQLException {
            JdbcImportOptions options = JdbcImportOptions.defaults();
            try (PreparedStatement statement = connection.prepareStatement(select)) {
                ResultSetMetaData meta = statement.getMetaData();
                int literal = 0;
                for (int c = 1; c <= meta.getColumnCount(); c++) {
                    if (meta.getColumnType(c) == Types.STRUCT) {
                        options = options.withColumnType(meta.getColumnLabel(c), structs.types().get(literal++));
                    }
                }
            }
            return options;
        }

        /// Each existing table's struct columns, for [StructQualifier] to qualify.
        private static String qualifyStructs(String sql, Map<String, Path> tables) throws IOException {
            Map<String, List<String>> structColumns = new LinkedHashMap<>();
            for (Map.Entry<String, Path> table : tables.entrySet()) {
                if (!Files.exists(table.getValue())) {
                    continue;
                }
                try (VortexReader reader = VortexReader.open(table.getValue())) {
                    DType.Struct schema = (DType.Struct) reader.dtype();
                    List<String> columns = new ArrayList<>();
                    for (int f = 0; f < schema.fieldNames().size(); f++) {
                        if (schema.fieldTypes().get(f) instanceof DType.Struct) {
                            columns.add(schema.fieldNames().get(f).value());
                        }
                    }
                    structColumns.put(table.getKey(), columns);
                }
            }
            return StructQualifier.qualify(sql, structColumns);
        }

        private static Connection connect(Map<String, Path> tables, Map<String, String> views) throws SQLException {
            Connection connection = VortexCalcite.connect("vtx", tables);
            SchemaPlus root = connection.unwrap(CalciteConnection.class).getRootSchema();
            views.forEach((name, sql) -> root.add(name, ViewTable.viewMacro(root, sql, List.of(), List.of(name), false)));
            return connection;
        }

        /// Replaces each quoted `.vortex` path with its table, `vtx."name"`, recording it in `tables`.
        private static String tables(String sql, Map<String, Path> tables) {
            return FILE.matcher(sql).replaceAll(m -> {
                Path path = Path.of(m.group(1));
                String name = path.getFileName().toString().replaceFirst("\\.vortex$", "");
                tables.put(name, path);
                return Matcher.quoteReplacement("\"vtx\".\"" + name + "\"");
            });
        }

        private static String withoutSemicolon(String sql) {
            String s = sql.strip();
            return s.endsWith(";") ? s.substring(0, s.length() - 1).stripTrailing() : s;
        }
    }

    /// A query's column type letters and its rows, each cell formatted as DataFusion's runner does.
    private record Result(String types, List<List<String>> rows) {

        static final Result EMPTY = new Result("", List.of());

        static Result of(ResultSet rs) throws SQLException {
            ResultSetMetaData meta = rs.getMetaData();
            StringBuilder types = new StringBuilder();
            for (int c = 1; c <= meta.getColumnCount(); c++) {
                types.append(typeLetter(meta.getColumnType(c)));
            }
            List<List<String>> rows = new ArrayList<>();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int c = 1; c <= meta.getColumnCount(); c++) {
                    row.add(cell(rs, c, meta.getColumnType(c)));
                }
                rows.add(row);
            }
            return new Result(types.toString(), rows);
        }

        /// DataFusion's `convert_schema_to_types`.
        private static char typeLetter(int sqlType) {
            return switch (sqlType) {
                case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> 'I';
                case Types.REAL, Types.FLOAT, Types.DOUBLE, Types.DECIMAL, Types.NUMERIC -> 'R';
                case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR -> 'T';
                case Types.BOOLEAN -> 'B';
                case Types.DATE, Types.TIME -> 'D';
                case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> 'P';
                default -> '?';
            };
        }

        /// DataFusion's `cell_to_string`: `NULL`, booleans as `true`/`false`, floats rounded to 12
        /// decimals in plain notation, decimals at their scale, empty text as `(empty)`.
        private static String cell(ResultSet rs, int column, int sqlType) throws SQLException {
            Object value = rs.getObject(column);
            if (value == null) {
                return "NULL";
            }
            return switch (value) {
                case Double d -> floatString(d, Double.toString(d));
                case Float f -> floatString(f, Float.toString(f));
                case BigDecimal d -> d.toPlainString();
                // Calcite types a text literal CHAR(n), padding shorter ones; DataFusion has no CHAR
                case String s when sqlType == Types.CHAR -> text(s.stripTrailing());
                case String s -> text(s);
                default -> value.toString();
            };
        }

        private static String text(String s) {
            if (s.isEmpty()) {
                return "(empty)";
            }
            // not replaceAll("\n+$"): quadratic on newline runs; not stripTrailing(): spaces must stay
            int end = s.length();
            while (end > 0 && s.charAt(end - 1) == '\n') {
                end--;
            }
            return s.substring(0, end).replace("\u0000", "\\0");
        }

        private static String floatString(double value, String shortest) {
            if (Double.isNaN(value)) {
                return "NaN";
            }
            if (Double.isInfinite(value)) {
                return value > 0 ? "Infinity" : "-Infinity";
            }
            return new BigDecimal(shortest).setScale(12, RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString();
        }
    }
}
