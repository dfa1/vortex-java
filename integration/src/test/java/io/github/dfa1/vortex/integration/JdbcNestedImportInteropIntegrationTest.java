package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.calcite.VortexCalcite;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.jdbc.JdbcImportOptions;
import io.github.dfa1.vortex.jdbc.JdbcImporter;
import io.github.dfa1.vortex.reader.ScanOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// vortex-jni reads the lists and structs `JdbcImporter` writes from `ARRAY` and `STRUCT` columns (#898) as
/// vortex-java does, a struct's type declared with `JdbcImportOptions.withColumnType`.
/// The source is a Calcite connection, as Rust's sqllogictest corpus imports through
/// (`RustSqlLogicTestIntegrationTest`): its driver hands an integer array back as an `int[]` and a
/// string array as an `Object[]` holding its `NULL`s. Chunks of two rows restart the offsets.
class JdbcNestedImportInteropIntegrationTest {

    @TempDir
    Path tmp;

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "ints     | SELECT * FROM (VALUES (1, ARRAY[10, 20, 30]), (2, ARRAY[40]), (3, ARRAY[50, 60])) t(id, xs) | 3",
            "nullable | SELECT * FROM (VALUES (1, ARRAY[10, 20]), (2, CAST(NULL AS INTEGER ARRAY)), (3, ARRAY[30])) t(id, xs) | 3",
            "strings  | SELECT * FROM (VALUES (1, ARRAY['a', NULL]), (2, ARRAY['b', 'c', 'd']), (3, ARRAY['e'])) t(id, xs) | 3",
            "doubles  | SELECT * FROM (VALUES (1, ARRAY[1.5, 2.5]), (2, ARRAY[3.5])) t(id, xs) | 2",
            "booleans | SELECT * FROM (VALUES (1, ARRAY[TRUE, NULL]), (2, ARRAY[FALSE]), (3, ARRAY[TRUE])) t(id, xs) | 3"})
    void jniReadsTheImportedLists(String name, String sql, long rows) throws Exception {
        // Given
        Path file = tmp.resolve(name + ".vortex");
        try (Connection conn = VortexCalcite.connect("vtx", Map.of())) {
            JdbcImporter.importQuery(conn, sql, file, JdbcImportOptions.defaults().withChunkSize(2));
        }

        // When
        long result = ArrowOracle.assertSameRead(file, ScanOptions.all());

        // Then
        assertThat(result).isEqualTo(rows);
    }

    @Test
    void jniReadsTheImportedStructs() throws Exception {
        // Given a nested struct, its type declared as JDBC names no struct field
        DType.Struct info = DType.structBuilder().field(ColumnName.of("age"), DTypes.I32)
                .field(ColumnName.of("city"), DTypes.UTF8).build();
        DType.Struct person = DType.structBuilder().field(ColumnName.of("name"), DTypes.UTF8)
                .field(ColumnName.of("info"), info).build();
        Path file = tmp.resolve("structs.vortex");
        String sql = "SELECT * FROM (VALUES ((ROW(CAST('alice' AS VARCHAR), ROW(30, CAST('NYC' AS VARCHAR)))), 100),"
                + " ((ROW(CAST('bob' AS VARCHAR), ROW(25, CAST('LA' AS VARCHAR)))), 200),"
                + " ((ROW(CAST('eve' AS VARCHAR), ROW(30, CAST('SF' AS VARCHAR)))), 300)) AS t(person, v)";
        try (Connection conn = VortexCalcite.connect("vtx", Map.of())) {
            JdbcImporter.importQuery(conn, sql, file,
                    JdbcImportOptions.defaults().withChunkSize(2).withColumnType("person", person));
        }

        // When
        long result = ArrowOracle.assertSameRead(file, ScanOptions.all());

        // Then
        assertThat(result).isEqualTo(3);
    }
}
