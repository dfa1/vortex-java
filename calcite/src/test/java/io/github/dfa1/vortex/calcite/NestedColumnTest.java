package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;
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

/// List columns read as `ARRAY` and struct columns as `ROW` (#899), nested as they are: they mapped to
/// `ANY`, and selecting one failed. Field access reaches into a struct in the select list and the
/// filter alike. The rows mirror Rust's `11_int_lists.slt` and `24_structs.slt`.
///
/// `t` holds `xs` (a list of `i64`), `person` (a struct of `name` and `info`, itself a struct of `age`
/// and `city`) and `value`.
class NestedColumnTest {

    private static final ColumnName XS = ColumnName.of("xs");
    private static final ColumnName PERSON = ColumnName.of("person");
    private static final ColumnName VALUE = ColumnName.of("value");
    private static final ColumnName MAYBE = ColumnName.of("maybe");
    private static final ColumnName PAIR = ColumnName.of("pair");
    private static final ColumnName DUP = ColumnName.of("dup");

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void write() throws Exception {
        file = tmp.resolve("t.vortex");
        DType.Struct info = DType.structBuilder().field(ColumnName.of("age"), DTypes.I64)
                .field(ColumnName.of("city"), DTypes.UTF8).build();
        DType.Struct person = DType.structBuilder().field(ColumnName.of("name"), DTypes.UTF8)
                .field(ColumnName.of("info"), info).build();
        // a nullable struct keeps its validity on the struct itself, not under a mask
        DType.Struct maybe = new DType.Struct(List.of(ColumnName.of("n")), List.of(DTypes.I64), true);
        DType.Struct schema = DType.structBuilder().field(XS, new DType.List(DTypes.I64, false))
                .field(PERSON, person).field(VALUE, DTypes.I64).field(MAYBE, maybe)
                .field(PAIR, new DType.FixedSizeList(DTypes.I64, 2, false))
                .field(DUP, DType.structBuilder().field(ColumnName.of("n"), DTypes.I64).build()).build();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(
                    XS, new ListData(new long[]{10, 20, 30, 40, 50, 80}, new long[]{0, 3, 5, 6}, 3),
                    PERSON, new StructData(List.of(new String[]{"alice", "bob", "charlie"},
                            new StructData(List.of(new long[]{30, 25, 35}, new String[]{"NYC", "LA", "NYC"})))),
                    VALUE, new long[]{100, 200, 300},
                    MAYBE, new NullableData(new StructData(List.of(new long[]{1, 0, 3})), new boolean[]{true, false, true}),
                    PAIR, new FixedSizeListData(new long[]{1, 2, 3, 4, 5, 6}, 3),
                    DUP, new StructData(List.of(new long[]{1, 2, 1}))));
        }
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT xs FROM vtx.t ORDER BY \"value\"                           | [10, 20, 30];[40, 50];[80]",
            "SELECT CARDINALITY(xs) FROM vtx.t ORDER BY \"value\"              | 3;2;1",
            "SELECT xs[1] FROM vtx.t ORDER BY \"value\"                        | 10;40;80",
            "SELECT t.person.name FROM vtx.t AS t ORDER BY \"value\"           | alice;bob;charlie",
            "SELECT t.person.info.city FROM vtx.t AS t ORDER BY \"value\"      | NYC;LA;NYC",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.person.name = 'bob'      | 200",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.person.info.age > 28 ORDER BY \"value\" | 100;300",
            "SELECT t.maybe.n FROM vtx.t AS t ORDER BY \"value\"            | 1;null;3",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.maybe IS NULL         | 200",
            "SELECT COUNT(*) FROM vtx.t AS t WHERE t.maybe IS NOT NULL       | 2",
            "SELECT pair FROM vtx.t ORDER BY \"value\"                       | [1, 2];[3, 4];[5, 6]",
            // a list sort key has no order the scan compares by: Calcite sorts it, the scan does not
            "SELECT \"value\" FROM vtx.t ORDER BY xs LIMIT 2                | 100;200",
            "SELECT \"value\" FROM vtx.t ORDER BY xs DESC LIMIT 1           | 300",
            // a distinct top-N sorts on every column, a list or struct one too: Calcite does it
            "SELECT DISTINCT \"value\", xs FROM vtx.t ORDER BY \"value\" LIMIT 2     | 100;200",
            "SELECT DISTINCT \"value\", person FROM vtx.t ORDER BY \"value\" LIMIT 2 | 100;200",
            // equal structs are one value: a ROW held as an Object[] compared by identity, so dup's
            // {n: 1} rows counted twice in DISTINCT and GROUP BY and never matched in INTERSECT (#928)
            "SELECT COUNT(DISTINCT t.dup) FROM vtx.t AS t                         | 2",
            "SELECT COUNT(*) FROM (SELECT DISTINCT dup FROM vtx.t)                | 2",
            "SELECT COUNT(*) FROM (SELECT dup FROM vtx.t GROUP BY dup)            | 2",
            "SELECT COUNT(*) FROM (SELECT dup FROM vtx.t INTERSECT SELECT dup FROM vtx.t) | 2",
            "SELECT COUNT(*) FROM (SELECT dup FROM vtx.t EXCEPT SELECT dup FROM vtx.t)    | 0",
            "SELECT COUNT(*) FROM vtx.t AS a JOIN vtx.t AS b ON a.dup = b.dup     | 5",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.dup = ROW(2)              | 200",
            // an implicit join's condition is a filter until the planner pushes it into the join
            "SELECT COUNT(*) FROM vtx.t AS a, vtx.t AS b WHERE a.dup = b.dup      | 5",
            // decorrelated into a join and an aggregate on the struct
            "SELECT COUNT(*) FROM vtx.t AS a WHERE EXISTS (SELECT 1 FROM vtx.t AS b WHERE b.dup = a.dup AND b.\"value\" <> a.\"value\") | 2",
            // grouping sets must stay sorted after a struct column moves to its key's position; the cube
            // is 3 + 2 + 3 + 1 groups, 10 if dup's equal rows were two
            "SELECT COUNT(*) FROM vtx.t GROUP BY GROUPING SETS ((person), (\"value\")) | 1;1;1;1;1;1",
            "SELECT COUNT(*) FROM (SELECT COUNT(*) FROM vtx.t GROUP BY CUBE(dup, \"value\")) | 9",
            // a DISTINCT aggregate carrying the struct into its result keeps the struct
            "SELECT CARDINALITY(ARRAY_AGG(DISTINCT t.person)) FROM vtx.t AS t     | 3",
            "SELECT ARRAY_AGG(DISTINCT t.person)[1].name IS NOT NULL FROM vtx.t AS t | true"})
    void readsListsAndStructs(String sql, String expected) throws Exception {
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
