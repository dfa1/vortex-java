package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.calcite.VortexCalcite;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// SQL reads list and struct columns vortex-jni writes as it reads vortex-java's (#899): the same rows
/// written by vortex-java and rewritten by vortex-jni answer every query alike, and as expected. Rust's
/// sqllogictest corpus covers the lists through both writers; its struct records still wait on a
/// struct import, so this is where structs Rust wrote are read through SQL, a null struct row and a
/// fixed-size list included.
class NestedSqlInteropIntegrationTest {

    @TempDir
    static Path tmp;
    private static Path java;
    private static Path jni;

    @BeforeAll
    static void write() throws Exception {
        java = tmp.resolve("java.vortex");
        jni = tmp.resolve("jni.vortex");
        DType.Struct info = DType.structBuilder().field(ColumnName.of("age"), DTypes.I64)
                .field(ColumnName.of("city"), DTypes.UTF8).build();
        DType.Struct person = DType.structBuilder().field(ColumnName.of("name"), DTypes.UTF8)
                .field(ColumnName.of("info"), info).build();
        DType.Struct schema = DType.structBuilder()
                .field(ColumnName.of("xs"), new DType.List(DTypes.UTF8.asNullable(), true))
                .field(ColumnName.of("person"), person).field(ColumnName.of("value"), DTypes.I64)
                .field(ColumnName.of("maybe"), new DType.Struct(List.of(ColumnName.of("n")), List.of(DTypes.I64), true))
                .field(ColumnName.of("pair"), new DType.FixedSizeList(DTypes.I64, 2, false))
                .field(ColumnName.of("dup"), DType.structBuilder().field(ColumnName.of("n"), DTypes.I64).build()).build();
        try (var ch = FileChannel.open(java, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var w = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            w.writeChunk(Map.of(
                    ColumnName.of("xs"), new NullableData(
                            new ListData(new String[]{"a", "b", "c"}, new long[]{0, 2, 2, 3}, 3),
                            new boolean[]{true, false, true}),
                    ColumnName.of("person"), new StructData(List.of(new String[]{"alice", "bob", "charlie"},
                            new StructData(List.of(new long[]{30, 25, 35}, new String[]{"NYC", "LA", "NYC"})))),
                    ColumnName.of("value"), new long[]{100, 200, 300},
                    ColumnName.of("maybe"), new NullableData(new StructData(List.of(new long[]{1, 0, 3})),
                            new boolean[]{true, false, true}),
                    ColumnName.of("pair"), new FixedSizeListData(new long[]{1, 2, 3, 4, 5, 6}, 3),
                    ColumnName.of("dup"), new StructData(List.of(new long[]{1, 2, 1}))));
        }
        WriteParityOracle.rewriteWithJni(java, jni);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "SELECT xs FROM vtx.t ORDER BY \"value\"                                   | [a, b];null;[c]",
            "SELECT t.person.name FROM vtx.t AS t ORDER BY \"value\"                   | alice;bob;charlie",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.person.info.city = 'NYC' ORDER BY \"value\" | 100;300",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.person.info.age > 28 ORDER BY \"value\" | 100;300",
            "SELECT t.maybe.n FROM vtx.t AS t ORDER BY \"value\"                          | 1;null;3",
            "SELECT \"value\" FROM vtx.t AS t WHERE t.maybe IS NULL                       | 200",
            "SELECT pair FROM vtx.t ORDER BY \"value\"                                     | [1, 2];[3, 4];[5, 6]",
            // dup's two {n: 1} rows are one value: they counted twice, and never matched themselves (#928)
            "SELECT COUNT(DISTINCT t.dup) FROM vtx.t AS t                                 | 2",
            "SELECT COUNT(*) FROM (SELECT dup FROM vtx.t GROUP BY dup)                    | 2",
            "SELECT COUNT(*) FROM (SELECT dup FROM vtx.t INTERSECT SELECT dup FROM vtx.t) | 2",
            "SELECT COUNT(*) FROM vtx.t AS a JOIN vtx.t AS b ON a.dup = b.dup             | 5",
            "SELECT COUNT(*) FROM (SELECT DISTINCT maybe FROM vtx.t)                      | 3"})
    void jniWrittenNestedColumnsAnswerAsJavaWritten(String sql, String expected) throws Exception {
        // Given — the same rows written by vortex-java and by vortex-jni

        // When
        String fromJava = rows(java, sql);
        String fromJni = rows(jni, sql);

        // Then
        assertThat(fromJni).isEqualTo(fromJava).isEqualTo(expected);
    }

    private static String rows(Path file, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection conn = VortexCalcite.connect("vtx", Map.of("t", file));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return String.join(";", rows);
    }
}
