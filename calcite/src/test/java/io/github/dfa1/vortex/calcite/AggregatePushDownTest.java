package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;

import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.hep.HepPlanner;
import org.apache.calcite.plan.hep.HepProgram;
import org.apache.calcite.plan.hep.HepProgramBuilder;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Values;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.tools.FrameworkConfig;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Planner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 2: proves [VortexAggregatePushDownRule] rewrites a whole-table `MIN`/`MAX`/`COUNT` query
/// into a single-row `Values` computed from zone-map statistics — no table scan in the final plan.
class AggregatePushDownTest {

    private static final int ROWS = 30_000;
    private static final int CHUNK = 10_000;

    @TempDir
    static Path tmp;
    private static Path file;
    /// The same data from today's writer: its float zones carry the NaN count the legacy fixture
    /// lacks, without which a float column's MIN/MAX may be a hidden NaN and stays with the scan.
    private static Path current;

    @BeforeAll
    static void writeFile() throws Exception {
        file = LegacyFiles.file("ohlc-" + ROWS + "-" + CHUNK + ".vortex", f -> OhlcGenerator.writeLegacy(f, ROWS, CHUNK));
        current = tmp.resolve("ohlc-current.vortex");
        OhlcGenerator.write(current, ROWS, CHUNK);
    }

    @Test
    void minMaxCountRewriteToValuesFromStats() throws Exception {
        // Given a planner over the OHLC schema and a whole-table MIN/MAX/COUNT query
        SchemaPlus root = Frameworks.createRootSchema(true);
        SchemaPlus vtx = root.add("vtx", new VortexSchema(Map.of("ohlc", current)));
        FrameworkConfig config = Frameworks.newConfigBuilder()
                .defaultSchema(vtx)
                // Preserve identifier case so unquoted `ohlc` matches the registered table name.
                .parserConfig(org.apache.calcite.sql.parser.SqlParser.config()
                        .withUnquotedCasing(org.apache.calcite.avatica.util.Casing.UNCHANGED))
                .build();
        Planner planner = Frameworks.getPlanner(config);
        SqlNode parsed = planner.parse("select min(low), max(high), count(*) from ohlc");
        RelNode logical = planner.rel(planner.validate(parsed)).rel;

        // When the aggregate push-down rule runs
        HepProgram program = new HepProgramBuilder()
                .addRuleCollection(VortexAggregatePushDownRule.RULES)
                .build();
        HepPlanner hep = new HepPlanner(program);
        hep.setRoot(logical);
        RelNode optimized = hep.findBestExp();

        String plan = RelOptUtil.toString(optimized);
        System.out.println();
        System.out.println("Aggregate push-down — optimized plan:");
        plan.lines().forEach(l -> System.out.println("  " + l));

        // Then the plan is a single-row Values with no scan or aggregate left
        assertThat(plan).contains("LogicalValues").doesNotContain("TableScan").doesNotContain("Aggregate");

        Values values = findValues(optimized);
        assertThat(values).isNotNull();
        List<RexLiteral> ohlcRow = values.getTuples().getFirst();

        // And the literal values equal what the stats say (no data was decoded to produce them)
        try (VortexReader reader = VortexReader.open(file)) {
            VortexAggregates.Summary low = VortexAggregates.of(reader, ColumnName.of("low"));
            VortexAggregates.Summary high = VortexAggregates.of(reader, ColumnName.of("high"));
            assertThat(ohlcRow.get(0).getValueAs(Double.class)).isEqualTo(((Number) low.min()).doubleValue());
            assertThat(ohlcRow.get(1).getValueAs(Double.class)).isEqualTo(((Number) high.max()).doubleValue());
            assertThat(ohlcRow.get(2).getValueAs(Long.class)).isEqualTo((long) ROWS);
        }
    }

    @Test
    void minMaxOnVarcharColumnRewritesToValuesFromStats(@TempDir Path localTmp) throws Exception {
        // Given a whole-table MIN/MAX over a VARCHAR "symbol" column (issue #406 gap 4: string
        // MIN/MAX push-down) — the writer records the full string as the zone-map min/max, not a
        // numeric summary. A dedicated file, not the shared OHLC fixture: OHLC's "symbol" writes
        // with globalDict=true, which — a separate, pre-existing gap — carries no zone-map min/max
        // at all, so it would abandon regardless of this fix.
        Path stringsFile = localTmp.resolve("strings.vortex");
        DType.Struct stringsSchema = DType.structBuilder().field(ColumnName.of("symbol"), DTypes.UTF8).build();
        WriteOptions stringsOpts = WriteOptions.cascading(0).withZoneMaps(true).withGlobalDict(false).withEdition(Editions.CORE_2025_10_0);
        try (var ch = FileChannel.open(stringsFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(ch, stringsSchema, stringsOpts)) {
            writer.writeChunk(Map.of(ColumnName.of("symbol"), new String[]{"AAPL", "MSFT", "NVDA", "TSLA"}));
        }

        SchemaPlus root = Frameworks.createRootSchema(true);
        SchemaPlus vtx = root.add("vtx", new VortexSchema(Map.of("strings", stringsFile)));
        FrameworkConfig config = Frameworks.newConfigBuilder()
                .defaultSchema(vtx)
                .parserConfig(org.apache.calcite.sql.parser.SqlParser.config()
                        .withUnquotedCasing(org.apache.calcite.avatica.util.Casing.UNCHANGED))
                .build();
        Planner planner = Frameworks.getPlanner(config);
        SqlNode parsed = planner.parse("select min(symbol), max(symbol) from strings");
        RelNode logical = planner.rel(planner.validate(parsed)).rel;

        // When the aggregate push-down rule runs
        HepProgram program = new HepProgramBuilder()
                .addRuleCollection(VortexAggregatePushDownRule.RULES)
                .build();
        HepPlanner hep = new HepPlanner(program);
        hep.setRoot(logical);
        RelNode optimized = hep.findBestExp();

        // Then the plan is a single-row Values with no scan or aggregate left
        String plan = RelOptUtil.toString(optimized);
        assertThat(plan).contains("LogicalValues").doesNotContain("TableScan").doesNotContain("Aggregate");

        Values values = findValues(optimized);
        assertThat(values).isNotNull();
        List<RexLiteral> symbolRow = values.getTuples().getFirst();

        // And the literal values are the lexicographic min/max of the written symbols
        assertThat(symbolRow.get(0).getValueAs(String.class)).isEqualTo("AAPL");
        assertThat(symbolRow.get(1).getValueAs(String.class)).isEqualTo("TSLA");
    }

    @Test
    void minMaxOfStringsOutsideLatin1_answerInsteadOfFailing(@TempDir Path localTmp) throws Exception {
        // Given a VARCHAR column whose zone-map max holds a character ISO-8859-1 cannot encode.
        // Calcite types VARCHAR as ISO-8859-1, so a literal built from that stat failed the whole
        // query ("Failed to encode 'Ω'"); the scan returns the same string without a literal
        Path stringsFile = localTmp.resolve("greek.vortex");
        DType.Struct stringsSchema = DType.structBuilder().field(ColumnName.of("s"), DTypes.UTF8).build();
        WriteOptions stringsOpts = WriteOptions.cascading(0).withZoneMaps(true).withGlobalDict(false)
                .withEdition(Editions.CORE_2025_10_0);
        try (var ch = FileChannel.open(stringsFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(ch, stringsSchema, stringsOpts)) {
            writer.writeChunk(Map.of(ColumnName.of("s"), new String[]{"MSFT", "Ωmega", "AAPL"}));
        }

        // When
        String min;
        String max;
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("t", stringsFile));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select min(s), max(s) from vtx.t")) {
            rs.next();
            min = rs.getString(1);
            max = rs.getString(2);
        }

        // Then
        assertThat(min).isEqualTo("AAPL");
        assertThat(max).isEqualTo("Ωmega");
    }

    @Test
    void sumRewritesToValuesFromZoneStats() throws Exception {
        // Given a whole-table SUM over an integer column (volume, I64 → exact Long) and a floating
        // column (low, F64 → Double) — both answerable by folding the per-zone SUM rows
        SchemaPlus root = Frameworks.createRootSchema(true);
        SchemaPlus vtx = root.add("vtx", new VortexSchema(Map.of("ohlc", file)));
        FrameworkConfig config = Frameworks.newConfigBuilder()
                .defaultSchema(vtx)
                .parserConfig(org.apache.calcite.sql.parser.SqlParser.config()
                        .withUnquotedCasing(org.apache.calcite.avatica.util.Casing.UNCHANGED))
                .build();
        Planner planner = Frameworks.getPlanner(config);
        SqlNode parsed = planner.parse("select sum(volume), sum(low) from ohlc");
        RelNode logical = planner.rel(planner.validate(parsed)).rel;

        // When the aggregate push-down rule runs
        HepProgram program = new HepProgramBuilder()
                .addRuleCollection(VortexAggregatePushDownRule.RULES)
                .build();
        HepPlanner hep = new HepPlanner(program);
        hep.setRoot(logical);
        RelNode optimized = hep.findBestExp();

        // Then the plan is a single-row Values — no scan, no aggregate, no data segment decoded
        String plan = RelOptUtil.toString(optimized);
        assertThat(plan).contains("LogicalValues").doesNotContain("TableScan").doesNotContain("Aggregate");

        Values values = findValues(optimized);
        assertThat(values).isNotNull();
        List<RexLiteral> sumRow = values.getTuples().getFirst();

        // And the folded sums equal what ZoneReducer computes — exact Long for volume (not widened
        // to Double), Double for low
        try (VortexReader reader = VortexReader.open(file)) {
            Number volumeSum = VortexAggregates.of(reader, ColumnName.of("volume")).sum();
            Number lowSum = VortexAggregates.of(reader, ColumnName.of("low")).sum();
            assertThat(volumeSum).isInstanceOf(Long.class);
            assertThat(sumRow.get(0).getValueAs(Long.class)).isEqualTo(volumeSum.longValue());
            assertThat(sumRow.get(1).getValueAs(Double.class)).isEqualTo(lowSum.doubleValue());
        }
    }

    @Test
    void pushDownRunsEndToEndThroughJdbcPlanner() throws Exception {
        // Given a plain JDBC Calcite connection over the OHLC schema — no rule is wired by hand; the
        // VortexTableScan auto-registers the push-down rules when the planner first sees it
        Properties info = new Properties();
        info.setProperty("lex", "JAVA");
        String sql = "select min(low) lo, max(high) hi, count(*) c from vtx.ohlc";

        try (Connection conn = DriverManager.getConnection("jdbc:calcite:", info)) {
            conn.unwrap(CalciteConnection.class).getRootSchema()
                    .add("vtx", new VortexSchema(Map.of("ohlc", current)));

            // When EXPLAIN is run, the chosen plan answers from stats — a Values, no scan/aggregate
            String plan;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("explain plan for " + sql)) {
                rs.next();
                plan = rs.getString(1);
            }
            System.out.println();
            System.out.println("JDBC aggregate push-down — chosen plan:");
            plan.lines().forEach(l -> System.out.println("  " + l));

            // And the query executes, producing the stats-derived row
            double lo;
            double hi;
            long c;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                lo = rs.getDouble("lo");
                hi = rs.getDouble("hi");
                c = rs.getLong("c");
            }

            // Then the plan touched no table scan and the values match the zone-map stats
            assertThat(plan).containsIgnoringCase("Values").doesNotContain("TableScan").doesNotContain("Aggregate");
            try (VortexReader reader = VortexReader.open(file)) {
                assertThat(lo).isEqualTo(((Number) VortexAggregates.of(reader, ColumnName.of("low")).min()).doubleValue());
                assertThat(hi).isEqualTo(((Number) VortexAggregates.of(reader, ColumnName.of("high")).max()).doubleValue());
            }
            assertThat(c).isEqualTo(ROWS);
        }
    }

    @Test
    void filteredAggregateIsNotAnsweredFromWholeTableStats() throws Exception {
        // Given the auto-registered rule and a WHERE that pushes a predicate into the scan — whole-
        // table stats must not be used to answer a filtered aggregate
        Properties info = new Properties();
        info.setProperty("lex", "JAVA");
        try (Connection conn = DriverManager.getConnection("jdbc:calcite:", info)) {
            conn.unwrap(CalciteConnection.class).getRootSchema()
                    .add("vtx", new VortexSchema(Map.of("ohlc", file)));

            // When MIN(low) is taken over only the rows with low > 10
            double min;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("select min(low) lo from vtx.ohlc where low > 10")) {
                rs.next();
                min = rs.getDouble("lo");
            }

            // Then it is the filtered minimum (> 10), not the whole-table MIN (≈ 0.x) the rule would
            // wrongly return if it ignored the pushed-down filter
            assertThat(min).isGreaterThan(10.0);
        }
    }

    @Test
    void avgRewritesViaSumAndCountWithNoScan() throws Exception {
        // Given a plain JDBC connection — AVG must be reduced to SUM/COUNT by the auto-registered
        // AggregateReduceFunctionsRule so both halves ride the zone-map push-down, leaving no scan
        Properties info = new Properties();
        info.setProperty("lex", "JAVA");
        try (Connection conn = DriverManager.getConnection("jdbc:calcite:", info)) {
            conn.unwrap(CalciteConnection.class).getRootSchema()
                    .add("vtx", new VortexSchema(Map.of("ohlc", file)));

            // When EXPLAIN runs over AVG of a non-null DOUBLE column
            String plan;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("explain plan for select avg(low) a from vtx.ohlc")) {
                rs.next();
                plan = rs.getString(1);
            }

            // Then the plan decodes no data segment — the SUM and COUNT were both answered from stats
            assertThat(plan).doesNotContain("TableScan");

            // And the value equals sum/count folded from the zone-map stats (low is non-null, so
            // COUNT = ROWS); AVG over a DOUBLE column is exact double division, no integer truncation
            double avg;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("select avg(low) a from vtx.ohlc")) {
                rs.next();
                avg = rs.getDouble("a");
            }
            try (VortexReader reader = VortexReader.open(file)) {
                double sum = VortexAggregates.of(reader, ColumnName.of("low")).sum().doubleValue();
                assertThat(avg).isEqualTo(sum / ROWS);
            }
        }
    }

    // Note: the absent-MIN/MAX-stat and absent-NULL_COUNT guards in VortexAggregatePushDownRule are
    // defensive for files whose writer omits per-column stats (e.g. some Rust-written columns or
    // future stat-less encodings). The in-house Java writer always emits min/max/null_count for
    // primitive columns (verified), so those abandon paths cannot be exercised from this module.

    private static Values findValues(RelNode node) {
        if (node instanceof Values v) {
            return v;
        }
        for (RelNode input : node.getInputs()) {
            Values found = findValues(input);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
