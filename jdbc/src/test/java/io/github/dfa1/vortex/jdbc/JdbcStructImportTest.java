package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A `STRUCT` column imports as a Vortex struct when its type is declared (#898): JDBC metadata names
/// neither its fields nor their types, so `JdbcImportOptions.withColumnType` gives them, and the
/// driver's values fill them positionally. Undeclared, the import says how to declare it.
class JdbcStructImportTest {

    private static final DType.Struct PERSON = DType.structBuilder()
            .field(ColumnName.of("name"), DTypes.UTF8).field(ColumnName.of("age"), DTypes.I32).build();

    @Test
    void importsADeclaredStruct(@TempDir Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("t.vortex");
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT NOT NULL, p ROW(name VARCHAR, age INT) NOT NULL)");
            st.execute("INSERT INTO t VALUES (1, ROW('alice', 30)), (2, ROW('bob', 25))");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM t ORDER BY id", file,
                    JdbcImportOptions.defaults().withColumnType("P", PERSON));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator it = reader.scan(ScanOptions.all());
             Chunk chunk = it.next()) {
            assertThat(((DType.Struct) reader.dtype()).fieldTypes().get(1)).isEqualTo(PERSON);
            StructArray p = chunk.column(ColumnName.of("P"));
            VarBinArray names = (VarBinArray) p.field(0);
            IntArray ages = (IntArray) p.field(1);
            assertThat(names.getString(0)).isEqualTo("alice");
            assertThat(names.getString(1)).isEqualTo("bob");
            assertThat(ages.getInt(0)).isEqualTo(30);
            assertThat(ages.getInt(1)).isEqualTo(25);
        }
    }

    @Test
    void anUndeclaredStructSaysHowToDeclareIt(@TempDir Path tmp) throws Exception {
        // Given
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs2;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (p ROW(name VARCHAR))");

            // When / Then
            assertThatThrownBy(() -> JdbcImporter.importQuery(conn, "SELECT * FROM t", tmp.resolve("t.vortex")))
                    .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("withColumnType");
        }
    }

    @Test
    void importsAListOfStructs(@TempDir Path tmp) throws Exception {
        // Given a list of H2 ROWs, each a one-row result set only readable while its row is current
        Path file = tmp.resolve("t.vortex");
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs3;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT NOT NULL, ps ROW(name VARCHAR, age INT) ARRAY NOT NULL)");
            st.execute("INSERT INTO t VALUES (1, ARRAY[ROW('alice', 30), ROW('bob', 25)]), (2, ARRAY[ROW('eve', 40)])");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM t ORDER BY id", file,
                    JdbcImportOptions.defaults().withColumnType("PS", new DType.List(PERSON, false)));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator it = reader.scan(ScanOptions.all());
             Chunk chunk = it.next()) {
            StructArray people = (StructArray) ((ListArray) chunk.column(ColumnName.of("PS")))
                    .elements();
            assertThat(people.length()).isEqualTo(3);
            assertThat(((VarBinArray) people.field(0)).getString(2)).isEqualTo("eve");
            assertThat(((IntArray) people.field(1)).getInt(1)).isEqualTo(25);
        }
    }

    @Test
    void aNullStructRowImportsWithItsFieldsNonNullable(@TempDir Path tmp) throws Exception {
        // Given a nullable struct whose fields are not: a NULL row is the struct's, not its fields'
        Path file = tmp.resolve("t.vortex");
        DType.Struct nullablePerson = new DType.Struct(PERSON.fieldNames(), PERSON.fieldTypes(), true);
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs4;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT NOT NULL, p ROW(name VARCHAR, age INT))");
            st.execute("INSERT INTO t VALUES (1, ROW('alice', 30)), (2, NULL)");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM t ORDER BY id", file,
                    JdbcImportOptions.defaults().withColumnType("P", nullablePerson));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator it = reader.scan(ScanOptions.all());
             Chunk chunk = it.next()) {
            StructArray p = chunk.column(ColumnName.of("P"));
            assertThat(p.isValid(0)).isTrue();
            assertThat(p.isValid(1)).isFalse();
        }
    }

    @Test
    void aNullForANonNullableDeclaredFieldIsRefused(@TempDir Path tmp) throws Exception {
        // Given a NULL age, where the declared type says age is never null: it was stored as 0
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs5;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (p ROW(name VARCHAR, age INT) NOT NULL)");
            st.execute("INSERT INTO t VALUES (ROW('alice', NULL))");

            // When / Then
            assertThatThrownBy(() -> JdbcImporter.importQuery(conn, "SELECT * FROM t", tmp.resolve("t.vortex"),
                    JdbcImportOptions.defaults().withColumnType("P", PERSON)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-nullable");
        }
    }

    @Test
    void aValuePastTheDeclaredWidthIsRefused(@TempDir Path tmp) throws Exception {
        // Given 3e9 in a field declared i32: it wrapped to -1294967296
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs6;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (p ROW(name VARCHAR, age BIGINT) NOT NULL)");
            st.execute("INSERT INTO t VALUES (ROW('alice', 3000000000))");

            // When / Then
            assertThatThrownBy(() -> JdbcImporter.importQuery(conn, "SELECT * FROM t", tmp.resolve("t.vortex"),
                    JdbcImportOptions.defaults().withColumnType("P", PERSON)))
                    .isInstanceOf(ArithmeticException.class);
        }
    }

    @Test
    void aTypeDeclaredForNoColumnIsRefused(@TempDir Path tmp) throws Exception {
        // Given a lower-case label, where H2 upper-cases the unquoted column name
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:structs7;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (p ROW(name VARCHAR, age INT))");

            // When / Then
            assertThatThrownBy(() -> JdbcImporter.importQuery(conn, "SELECT * FROM t", tmp.resolve("t.vortex"),
                    JdbcImportOptions.defaults().withColumnType("p", PERSON)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("[P]");
        }
    }
}
