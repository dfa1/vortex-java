package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;

import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.hep.HepPlanner;
import org.apache.calcite.plan.hep.HepProgram;
import org.apache.calcite.plan.hep.HepProgramBuilder;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.tools.FrameworkConfig;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Planner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// Branch coverage for [VortexAggregatePushDownRule]: each query either rewrites to a single-row
/// `LogicalValues` (answerable from zone-map stats) or is left with its `Aggregate`/`TableScan`
/// intact (the rule must abandon — wrong stats would give a wrong answer).
class AggregateRuleBranchTest {

    private static final int ROWS = 30_000;
    private static final int CHUNK = 10_000;

    @TempDir
    static Path tmp;
    private static SchemaPlus schema;

    @BeforeAll
    static void writeFile() throws Exception {
        Path file = tmp.resolve("ohlc.vortex");
        file = LegacyFiles.file("ohlc-" + ROWS + "-" + CHUNK + ".vortex", f -> OhlcGenerator.writeLegacy(f, ROWS, CHUNK));
        // A second, dedicated file for the VARCHAR MIN/MAX test below: a single 4-row chunk with
        // globalDict disabled, so the test covers the plain per-chunk Utf8 shape. The shared OHLC
        // fixture's globalDict "symbol" column covers the other shape in the same test (issue #409).
        Path stringsFile = tmp.resolve("strings.vortex");
        DType.Struct stringsSchema = DType.structBuilder().field(ColumnName.of("symbol"), DTypes.UTF8).build();
        WriteOptions stringsOpts = WriteOptions.cascading(0).withZoneMaps(true).withGlobalDict(false).withEdition(Editions.CORE_2025_10_0);
        try (var ch = FileChannel.open(stringsFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(ch, stringsSchema, stringsOpts)) {
            writer.writeChunk(Map.of(ColumnName.of("symbol"), new String[]{"AAPL", "MSFT", "NVDA", "TSLA"}));
        }
        // today's writer: its float zones carry the NaN count a float MIN/MAX needs from statistics
        Path current = tmp.resolve("ohlc-current.vortex");
        OhlcGenerator.write(current, ROWS, CHUNK);
        SchemaPlus root = Frameworks.createRootSchema(true);
        schema = root.add("vtx", new VortexSchema(Map.of("ohlc", file, "strings", stringsFile, "ohlcnow", current)));
    }

    @Test
    void countStar_noProjectPath_rewritesToValues() {
        // Given a bare COUNT(*) — Aggregate(TableScan), the NO_PROJECT operand with project == null
        // When / Then — answered from the footer row count
        assertThat(optimize("select count(*) from ohlc")).contains("LogicalValues").doesNotContain("Aggregate");
    }

    @Test
    void countColumn_withProjectPath_rewritesToValues() {
        // Given COUNT(volume) — Aggregate(Project(TableScan)); COUNT(col) = rows − nulls from stats
        // When / Then
        assertThat(optimize("select count(volume) from ohlc")).contains("LogicalValues").doesNotContain("Aggregate");
    }

    @Test
    void sum_withZoneStat_rewritesToValues() {
        // Given SUM(volume) — the Java writer emits a per-zone SUM stat, so ZoneReducer folds every
        // zone metadata-only and the whole rewrite succeeds
        // When / Then — answered from the zone-map table, no Aggregate/TableScan left
        assertThat(optimize("select sum(volume) from ohlc")).contains("LogicalValues").doesNotContain("Aggregate");
    }

    @Test
    void sumOverComputedExpression_abandonsRewrite() {
        // Given SUM(volume + 1) — the projected input is an expression, not a bare column ref, so
        // resolveColumn returns null and the SUM branch abandons
        // When / Then — the Aggregate survives for the normal scan path
        assertThat(optimize("select sum(volume + 1) from ohlc")).contains("Aggregate");
    }

    @Test
    void minMaxOnVarcharColumn_rewritesToValues() {
        // Given MIN/MAX(symbol) over a VARCHAR column with a real zone-map min/max (issue #406
        // gap 4) — minMaxLiteral wraps the String stat as an NlsString literal instead of abandoning
        // When / Then
        assertThat(optimize("select min(symbol), max(symbol) from strings"))
                .contains("LogicalValues").doesNotContain("Aggregate");
        // And the same holds for a globalDict-encoded Utf8 column, whose min/max the reader folds
        // from the zone-map table rather than from the dictionary-code flats below it (issue #409)
        assertThat(optimize("select min(symbol), max(symbol) from ohlc"))
                .contains("LogicalValues").doesNotContain("Aggregate");
    }

    @Test
    void minOnEpochDayColumn_rewritesToValues() {
        // Given MIN("date") — the column is an I32 epoch day, which toSqlType maps to INTEGER, not
        // DATE ("date" is a reserved word, so it needs quoting here: this planner isn't wired with
        // the Babel parser). This asserted an abandon until issue #409: the reason was never the
        // output type but a missing stat, the column carrying no folded min/max at all.
        // When / Then — an ordinary numeric min/max push-down, answered as epoch days
        assertThat(optimize("select min(\"date\") from ohlc"))
                .contains("LogicalValues(tuples=[[{ 18263 }]])").doesNotContain("Aggregate");
    }

    @Test
    void minOverComputedExpression_abandonsRewrite() {
        // Given MIN(low + 1) — the projected input is an expression, not a bare column ref, so
        // resolveColumn returns null and the rewrite is abandoned
        // When / Then
        assertThat(optimize("select min(low + 1) from ohlc")).contains("Aggregate");
    }

    @Test
    void groupedOnDictionaryString_rewritesToValues() {
        // Given a GROUP BY on the dictionary-encoded symbol column
        // When / Then — folded per dictionary code into one Values row per symbol
        assertThat(optimize("select symbol, max(high), count(*) from ohlcnow group by symbol"))
                .contains("LogicalValues").doesNotContain("Aggregate");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // more distinct volumes than the 10,000 groups a rewrite emits as literal rows
            "select volume, count(*) from ohlc group by volume",
            // only a single group key is folded
            "select symbol, volume, count(*) from ohlc group by symbol, volume",
            // AVG reaches the rule unreduced here; only COUNT/SUM/MIN/MAX fold
            "select symbol, avg(high) from ohlc group by symbol"})
    void groupedAggregateTheFoldCannotAnswer_isLeftUntouched(String sql) {
        // Given / When / Then — Aggregate stays
        assertThat(optimize(sql)).contains("Aggregate");
    }

    /// Zone statistics cover every row, so they cannot answer an aggregate over a subset of rows:
    /// answering these from stats returned the row count for `COUNT(DISTINCT)` and ignored `FILTER`.
    /// An ungrouped `COUNT(DISTINCT)` is now counted by its own pass, so a `SUM(DISTINCT)` stands in.
    @ParameterizedTest
    @ValueSource(strings = {
            // COUNT(DISTINCT) has its own count (CountDistinctTest); any other DISTINCT stays with Calcite
            "select sum(distinct volume) from ohlc",
            "select count(*) filter (where volume > 0) from ohlc",
            "select min(low) filter (where high > 0), count(*) from ohlc"})
    void distinctOrFilteredAggregate_isLeftUntouched(String sql) {
        // Given an aggregate call the stats cannot answer
        // When / Then — Aggregate stays
        assertThat(optimize(sql)).contains("Aggregate");
    }

    private static String optimize(String sql) {
        FrameworkConfig config = Frameworks.newConfigBuilder()
                .defaultSchema(schema)
                .parserConfig(SqlParser.config().withUnquotedCasing(Casing.UNCHANGED))
                .build();
        Planner planner = Frameworks.getPlanner(config);
        try {
            SqlNode parsed = planner.parse(sql);
            RelNode logical = planner.rel(planner.validate(parsed)).rel;
            HepProgram program = new HepProgramBuilder()
                    .addRuleCollection(VortexAggregatePushDownRule.RULES)
                    .build();
            HepPlanner hep = new HepPlanner(program);
            hep.setRoot(logical);
            return RelOptUtil.toString(hep.findBestExp());
        } catch (Exception e) {
            throw new IllegalStateException("planning failed for: " + sql, e);
        }
    }
}
