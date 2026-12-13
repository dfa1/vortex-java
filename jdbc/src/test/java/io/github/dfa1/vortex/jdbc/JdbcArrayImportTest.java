package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// An `ARRAY` column imports as a Vortex list (#898): its element type from the column's type name
/// (`INTEGER ARRAY`, or H2's `CHARACTER VARYING ARRAY`), a `NULL` array as a null row and a `NULL`
/// element as a null element. It was refused as an unsupported SQL type.
class JdbcArrayImportTest {

    @Test
    void importsArraysAsLists(@TempDir Path tmp) throws Exception {
        // Given an int array and a string array, with an empty, a null and a null-element row
        Path file = tmp.resolve("t.vortex");
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:arrays;DB_CLOSE_DELAY=-1");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT NOT NULL, xs INTEGER ARRAY, names VARCHAR ARRAY)");
            st.execute("INSERT INTO t VALUES (1, ARRAY[10, 20], ARRAY['a']), (2, ARRAY[30, NULL], ARRAY[]),"
                    + " (3, NULL, NULL)");

            // When, in chunks of two rows so a chunk's offsets start over
            JdbcImporter.importQuery(conn, "SELECT * FROM t ORDER BY id", file, JdbcImportOptions.defaults().withChunkSize(2));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file)) {
            DType.Struct schema = (DType.Struct) reader.dtype();
            assertThat(schema.fieldTypes().get(1)).isEqualTo(new DType.List(DTypes.I32.asNullable(), true));
            assertThat(schema.fieldTypes().get(2)).isEqualTo(new DType.List(DTypes.UTF8.asNullable(), true));
            List<List<Object>> xs = new ArrayList<>();
            List<List<Object>> names = new ArrayList<>();
            try (ScanIterator it = reader.scan(ScanOptions.all())) {
                while (it.hasNext()) {
                    try (Chunk chunk = it.next()) {
                        xs.addAll(rows(chunk.column(ColumnName.of("XS"))));
                        names.addAll(rows(chunk.column(ColumnName.of("NAMES"))));
                    }
                }
            }
            assertThat(xs).containsExactly(List.of(10, 20), Arrays.asList(30, null), null);
            assertThat(names).containsExactly(List.of("a"), List.of(), null);
        }
    }

    /// Each row of a nullable list column, `null` for a null row and a null element.
    private static List<List<Object>> rows(Array column) {
        MaskedArray masked = (MaskedArray) column;
        ListArray list = (ListArray) masked.inner();
        List<List<Object>> rows = new ArrayList<>();
        for (int r = 0; r < list.length(); r++) {
            if (!masked.isValid(r)) {
                rows.add(null);
                continue;
            }
            List<Object> row = new ArrayList<>();
            for (long e = offset(list.offsets(), r); e < offset(list.offsets(), r + 1); e++) {
                row.add(element(list.elements(), e));
            }
            rows.add(row);
        }
        return rows;
    }

    private static long offset(Array offsets, long i) {
        return switch (offsets) {
            case IntArray a -> a.getInt(i);
            case LongArray a -> a.getLong(i);
            default -> throw new IllegalStateException("offsets: " + offsets.getClass());
        };
    }

    private static Object element(Array elements, long i) {
        if (elements instanceof MaskedArray masked) {
            return masked.isValid(i) ? element(masked.inner(), i) : null;
        }
        return switch (elements) {
            case IntArray a -> a.getInt(i);
            case VarBinArray a -> a.getString(i);
            default -> throw new IllegalStateException("elements: " + elements.getClass());
        };
    }
}
