package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.IntArray;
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
}
