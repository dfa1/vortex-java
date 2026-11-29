package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.WriteSummary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SuppressWarnings("SqlNoDataSourceInspection")
class JdbcImporterTest {

    private Connection conn;

    @BeforeEach
    void openConnection() throws Exception {
        conn = DriverManager.getConnection("jdbc:h2:mem:test;DB_CLOSE_DELAY=-1");
    }

    @AfterEach
    void closeConnection() throws Exception {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("DROP ALL OBJECTS");
        }
        conn.close();
    }

    @Nested
    class ImportQuery {

        /// The import returns the writer's summary (#728), so a caller need not reopen the file for
        /// its size or statistics. The SQL `NULL` checks the summary carries the table's null.
        @Test
        void returnsTheSummaryOfTheWrittenFile(@TempDir Path tmp) throws Exception {
            // Given
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE scores (id BIGINT NOT NULL, score INT)");
                stmt.execute("INSERT INTO scores VALUES (1, 10), (2, NULL), (3, 30)");
            }
            Path vortex = tmp.resolve("scores.vortex");

            // When
            WriteSummary result = JdbcImporter.importTable(conn, "scores", vortex);

            // Then
            assertThat(result.fileSize()).isEqualTo(Files.size(vortex));
            assertThat(result.rowCount()).isEqualTo(3);
            assertThat(result.columns()).containsOnlyKeys(ColumnName.of("ID"), ColumnName.of("SCORE"));
            assertThat(result.columns().get(ColumnName.of("SCORE")).stats().nullCount()).isEqualTo(1L);
        }

        @Test
        void roundTripsAllSupportedTypes(@TempDir Path tmp) throws Exception {
            // Given
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE events (id BIGINT NOT NULL, name VARCHAR(100) NOT NULL, score DOUBLE NOT NULL, active BOOLEAN NOT NULL)");
                stmt.execute("INSERT INTO events VALUES (1, 'Alice', 1.5, TRUE)");
                stmt.execute("INSERT INTO events VALUES (2, 'Bob', 2.7, FALSE)");
            }
            Path vortex = tmp.resolve("events.vortex");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM events ORDER BY id", vortex);

            // Then
            try (VortexReader reader = VortexReader.open(vortex)) {
                assertThat(reader.dtype()).isInstanceOf(DType.Struct.class);
                DType.Struct schema = (DType.Struct) reader.dtype();
                assertThat(schema.fieldNames()).containsExactly(ColumnName.of("ID"), ColumnName.of("NAME"), ColumnName.of("SCORE"), ColumnName.of("ACTIVE"));
                assertThat(schema.fieldTypes().get(0)).isEqualTo(DTypes.I64);
                assertThat(schema.fieldTypes().get(1)).isEqualTo(DTypes.UTF8);
                assertThat(schema.fieldTypes().get(2)).isEqualTo(DTypes.F64);
                assertThat(schema.fieldTypes().get(3)).isEqualTo(DTypes.BOOL);

                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isTrue();
                    try (Chunk chunk = iter.next()) {
                        assertThat(chunk.rowCount()).isEqualTo(2);

                        LongArray ids = chunk.column(ColumnName.of("ID"));
                        assertThat(ids.getLong(0)).isEqualTo(1L);
                        assertThat(ids.getLong(1)).isEqualTo(2L);

                        VarBinArray names = chunk.column(ColumnName.of("NAME"));
                        assertThat(names.getString(0)).isEqualTo("Alice");
                        assertThat(names.getString(1)).isEqualTo("Bob");

                        DoubleArray scores = chunk.column(ColumnName.of("SCORE"));
                        assertThat(scores.getDouble(0)).isEqualTo(1.5);
                        assertThat(scores.getDouble(1)).isEqualTo(2.7);

                        BoolArray active = chunk.column(ColumnName.of("ACTIVE"));
                        assertThat(active.getBoolean(0)).isTrue();
                        assertThat(active.getBoolean(1)).isFalse();
                    }
                }
            }
        }

        @Test
        void roundTripsTemporalSqlTypesViaExtensions(@TempDir Path tmp) throws Exception {
            // Given — DATE, TIME, TIMESTAMP columns map to vortex.date / .time / .timestamp
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE temporal ("
                        + "id BIGINT NOT NULL, "
                        + "d DATE NOT NULL, "
                        + "t TIME NOT NULL, "
                        + "ts TIMESTAMP NOT NULL)");
                stmt.execute("INSERT INTO temporal VALUES "
                        + "(1, DATE '1996-02-12', TIME '01:01:01', TIMESTAMP '2026-06-10 12:00:00')");
                stmt.execute("INSERT INTO temporal VALUES "
                        + "(2, DATE '2026-06-10', TIME '00:00:00', TIMESTAMP '1970-01-01 00:00:00')");
            }
            Path vortex = tmp.resolve("temporal.vortex");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM temporal ORDER BY id", vortex);

            // Then — schema declares the three extension dtypes
            try (VortexReader reader = VortexReader.open(vortex,
                    io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
                DType.Struct schema = (DType.Struct) reader.dtype();
                assertThat(schema.fieldTypes().get(1))
                        .isEqualTo(io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(false));
                assertThat(schema.fieldTypes().get(2))
                        .isEqualTo(io.github.dfa1.vortex.writer.encode.TimeExtensionEncoder.INSTANCE.dtype(false));
                assertThat(schema.fieldTypes().get(3))
                        .isEqualTo(io.github.dfa1.vortex.writer.encode.TimestampExtensionEncoder.INSTANCE.dtype(false));

                // And — decoded values round-trip through the matching extension impl
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isTrue();
                    try (Chunk chunk = iter.next()) {
                        assertThat(chunk.rowCount()).isEqualTo(2);

                        assertThat(io.github.dfa1.vortex.reader.extension.DateExtensionDecoder.INSTANCE
                                .decodeAll((DType.Extension) schema.fieldTypes().get(1), chunk.column(ColumnName.of("D"))))
                                .containsExactly(
                                        java.time.LocalDate.of(1996, 2, 12),
                                        java.time.LocalDate.of(2026, 6, 10));

                        DType.Extension tsDtype = (DType.Extension) schema.fieldTypes().get(3);
                        assertThat(io.github.dfa1.vortex.reader.extension.TimestampExtensionDecoder.INSTANCE
                                .decodeAll(tsDtype, chunk.column(ColumnName.of("TS"))))
                                .containsExactly(
                                        java.sql.Timestamp.valueOf("2026-06-10 12:00:00").toInstant(),
                                        java.sql.Timestamp.valueOf("1970-01-01 00:00:00").toInstant());
                    }
                }
            }
        }

        @Test
        void roundTripsNullableExtensionColumns(@TempDir Path tmp) throws Exception {
            // Given — nullable DATE/TIME/TIMESTAMP/UUID columns with mixed NULL rows.
            // Validates the writer's ExtEncoding -> MaskedEncoding -> primitive layout
            // and that JdbcImporter preserves SQL NULL through to MaskedArray validity bits.
            UUID u1 = UUID.fromString("12345678-1234-5678-9abc-def012345678");
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE nullable_ext ("
                        + "id BIGINT NOT NULL, "
                        + "d DATE, "
                        + "t TIME, "
                        + "ts TIMESTAMP, "
                        + "u UUID)");
                stmt.execute("INSERT INTO nullable_ext VALUES "
                        + "(1, DATE '1996-02-12', TIME '01:01:01', TIMESTAMP '2026-06-10 12:00:00', '" + u1 + "')");
                stmt.execute("INSERT INTO nullable_ext VALUES (2, NULL, NULL, NULL, NULL)");
                stmt.execute("INSERT INTO nullable_ext VALUES "
                        + "(3, DATE '2026-06-10', TIME '00:00:00', TIMESTAMP '1970-01-01 00:00:00', '" + u1 + "')");
            }
            Path vortex = tmp.resolve("nullable_ext.vortex");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM nullable_ext ORDER BY id", vortex);

            // Then — schema declares nullable=true on every ext column; data round-trips
            // with row 2 marked invalid in each MaskedArray
            try (VortexReader reader = VortexReader.open(vortex,
                    io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
                DType.Struct schema = (DType.Struct) reader.dtype();
                assertThat(schema.fieldTypes().get(1).nullable()).isTrue();
                assertThat(schema.fieldTypes().get(2).nullable()).isTrue();
                assertThat(schema.fieldTypes().get(3).nullable()).isTrue();
                assertThat(schema.fieldTypes().get(4).nullable()).isTrue();

                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isTrue();
                    try (Chunk chunk = iter.next()) {
                        assertThat(chunk.rowCount()).isEqualTo(3);

                        io.github.dfa1.vortex.reader.array.Array dCol = chunk.column(ColumnName.of("D"));
                        io.github.dfa1.vortex.reader.array.Array tCol = chunk.column(ColumnName.of("T"));
                        io.github.dfa1.vortex.reader.array.Array tsCol = chunk.column(ColumnName.of("TS"));
                        io.github.dfa1.vortex.reader.array.Array uCol = chunk.column(ColumnName.of("U"));
                        assertThat(dCol).isInstanceOf(io.github.dfa1.vortex.reader.array.MaskedArray.class);
                        assertThat(tCol).isInstanceOf(io.github.dfa1.vortex.reader.array.MaskedArray.class);
                        assertThat(tsCol).isInstanceOf(io.github.dfa1.vortex.reader.array.MaskedArray.class);
                        assertThat(uCol).isInstanceOf(io.github.dfa1.vortex.reader.array.MaskedArray.class);

                        io.github.dfa1.vortex.reader.array.MaskedArray dMasked =
                                (io.github.dfa1.vortex.reader.array.MaskedArray) dCol;
                        assertThat(dMasked.isValid(0)).isTrue();
                        assertThat(dMasked.isValid(1)).isFalse();
                        assertThat(dMasked.isValid(2)).isTrue();
                        DType.Extension dDtype = (DType.Extension) schema.fieldTypes().get(1);
                        assertThat(io.github.dfa1.vortex.reader.extension.DateExtensionDecoder.INSTANCE.decode(dDtype, dMasked, 0))
                                .isEqualTo(java.time.LocalDate.of(1996, 2, 12));
                        assertThat(io.github.dfa1.vortex.reader.extension.DateExtensionDecoder.INSTANCE.decode(dDtype, dMasked, 2))
                                .isEqualTo(java.time.LocalDate.of(2026, 6, 10));

                        DType.Extension tDtype = (DType.Extension) schema.fieldTypes().get(2);
                        io.github.dfa1.vortex.reader.array.MaskedArray tMasked =
                                (io.github.dfa1.vortex.reader.array.MaskedArray) tCol;
                        assertThat(tMasked.isValid(1)).isFalse();
                        assertThat(io.github.dfa1.vortex.reader.extension.TimeExtensionDecoder.INSTANCE.decode(tDtype, tMasked, 0))
                                .isEqualTo(java.time.LocalTime.of(1, 1, 1));

                        DType.Extension tsDtype = (DType.Extension) schema.fieldTypes().get(3);
                        io.github.dfa1.vortex.reader.array.MaskedArray tsMasked =
                                (io.github.dfa1.vortex.reader.array.MaskedArray) tsCol;
                        assertThat(tsMasked.isValid(1)).isFalse();
                        assertThat(io.github.dfa1.vortex.reader.extension.TimestampExtensionDecoder.INSTANCE.instant(tsDtype, tsMasked, 0))
                                .isEqualTo(java.sql.Timestamp.valueOf("2026-06-10 12:00:00").toInstant());

                        io.github.dfa1.vortex.reader.array.MaskedArray uMasked =
                                (io.github.dfa1.vortex.reader.array.MaskedArray) uCol;
                        assertThat(uMasked.isValid(0)).isTrue();
                        assertThat(uMasked.isValid(1)).isFalse();
                        assertThat(uMasked.isValid(2)).isTrue();
                        assertThat(io.github.dfa1.vortex.reader.extension.UuidExtensionDecoder.INSTANCE.decode(uMasked, 0))
                                .isEqualTo(u1);

                        // And — decodeAll preserves nulls in the returned list at row 1
                        assertThat(io.github.dfa1.vortex.reader.extension.DateExtensionDecoder.INSTANCE.decodeAll(dDtype, dMasked))
                                .containsExactly(
                                        java.time.LocalDate.of(1996, 2, 12),
                                        null,
                                        java.time.LocalDate.of(2026, 6, 10));
                        assertThat(io.github.dfa1.vortex.reader.extension.UuidExtensionDecoder.INSTANCE.decodeAll(uMasked))
                                .containsExactly(u1, null, u1);
                    }
                }
            }
        }

        @Test
        void roundTripsUuidColumnViaExtension(@TempDir Path tmp) throws Exception {
            // Given — H2 UUID column type. Driver returns java.util.UUID from rs.getObject.
            UUID u1 = UUID.fromString("12345678-1234-5678-9abc-def012345678");
            UUID u2 = UUID.fromString("00000000-0000-0000-0000-000000000001");
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE uuids (id BIGINT NOT NULL, u UUID NOT NULL)");
                stmt.execute("INSERT INTO uuids VALUES (1, '" + u1 + "')");
                stmt.execute("INSERT INTO uuids VALUES (2, '" + u2 + "')");
            }
            Path vortex = tmp.resolve("uuids.vortex");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM uuids ORDER BY id", vortex);

            // Then — column maps to vortex.uuid extension; values round-trip exactly
            try (VortexReader reader = VortexReader.open(vortex,
                    io.github.dfa1.vortex.reader.ReadRegistry.loadAll())) {
                DType.Struct schema = (DType.Struct) reader.dtype();
                assertThat(schema.fieldTypes().get(1))
                        .isEqualTo(io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder.INSTANCE.dtype(false));

                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isTrue();
                    try (Chunk chunk = iter.next()) {
                        assertThat(chunk.rowCount()).isEqualTo(2);
                        assertThat(io.github.dfa1.vortex.reader.extension.UuidExtensionDecoder.INSTANCE
                                .decodeAll(chunk.column(ColumnName.of("U"))))
                                .containsExactly(u1, u2);
                    }
                }
            }
        }

        @Test
        void splitsIntoMultipleChunks(@TempDir Path tmp) throws Exception {
            // Given
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE nums (n BIGINT NOT NULL)");
                for (int i = 0; i < 5; i++) {
                    stmt.execute("INSERT INTO nums VALUES (" + i + ")");
                }
            }
            Path vortex = tmp.resolve("nums.vortex");
            JdbcImportOptions options = JdbcImportOptions.defaults()
                                                .withChunkSize(2)
                                                .withWriteOptions(WriteOptions.defaults());

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM nums ORDER BY n", vortex, options);

            // Then
            try (VortexReader reader = VortexReader.open(vortex)) {
                List<Long> collected = new ArrayList<>();
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    iter.forEachRemaining(chunk -> {
                        LongArray arr = chunk.column(ColumnName.of("N"));
                        for (long r = 0; r < chunk.rowCount(); r++) {
                            collected.add(arr.getLong(r));
                        }
                    });
                }
                assertThat(collected).containsExactly(0L, 1L, 2L, 3L, 4L);
            }
        }

        @Test
        void globalDictSpansMultipleChunks(@TempDir Path tmp) throws Exception {
            // Given — a low-cardinality column (3 distinct values) over 23 rows, streamed in
            // chunks of 5 (4 full pages + 1 partial). Global dict is on by default
            // (JdbcImportOptions.defaults() does not disable it, unlike the CSV importer), so
            // the writer must detect the candidate on page 1 and keep buffering it as ONE shared
            // dictionary across every subsequent page — not a fresh dict per chunk — then flush
            // it as a single vortex.dict layout at close().
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE readings (id BIGINT NOT NULL, category VARCHAR(20) NOT NULL)");
                String[] categories = {"LOW", "MEDIUM", "HIGH"};
                for (int i = 0; i < 23; i++) {
                    stmt.execute("INSERT INTO readings VALUES (" + i + ", '" + categories[i % 3] + "')");
                }
            }
            Path vortex = tmp.resolve("readings.vortex");
            JdbcImportOptions options = JdbcImportOptions.defaults().withChunkSize(5);

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM readings ORDER BY id", vortex, options);

            // Then — every row round-trips correctly across the chunk boundaries and the demoted
            // (or never-demoted) dict state at close()
            try (VortexReader reader = VortexReader.open(vortex)) {
                List<Long> ids = new ArrayList<>();
                List<String> categories = new ArrayList<>();
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    iter.forEachRemaining(chunk -> {
                        LongArray idCol = chunk.column(ColumnName.of("ID"));
                        VarBinArray categoryCol = chunk.column(ColumnName.of("CATEGORY"));
                        for (long r = 0; r < chunk.rowCount(); r++) {
                            ids.add(idCol.getLong(r));
                            categories.add(categoryCol.getString(r));
                        }
                    });
                }
                assertThat(ids).containsExactlyElementsOf(java.util.stream.LongStream.range(0, 23).boxed().toList());
                assertThat(categories).containsExactly(
                        "LOW", "MEDIUM", "HIGH", "LOW", "MEDIUM", "HIGH", "LOW", "MEDIUM", "HIGH", "LOW", "MEDIUM",
                        "HIGH", "LOW", "MEDIUM", "HIGH", "LOW", "MEDIUM", "HIGH", "LOW", "MEDIUM", "HIGH", "LOW", "MEDIUM");
            }
        }

        @Test
        void largeTableStreamsAcrossManyChunks(@TempDir Path tmp) throws Exception {
            // Given — 100,000 rows over a low-cardinality category column, streamed in
            // 10,000-row pages (10 chunks): the scale a real production JDBC import (e.g. a big
            // Postgres table) hits in practice. SYSTEM_RANGE generates the rows server-side in
            // one statement, avoiding 100K individual JDBC round-trips.
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE readings (id BIGINT NOT NULL, category VARCHAR(20) NOT NULL)");
                stmt.execute("""
                        INSERT INTO readings
                        SELECT X - 1,
                               CASE MOD(X - 1, 3) WHEN 0 THEN 'LOW' WHEN 1 THEN 'MEDIUM' ELSE 'HIGH' END
                        FROM SYSTEM_RANGE(1, 100000)
                        """);
            }
            Path vortex = tmp.resolve("readings_large.vortex");
            JdbcImportOptions options = JdbcImportOptions.defaults().withChunkSize(10_000);

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM readings ORDER BY id", vortex, options);

            // Then — every row round-trips correctly across all 10 page boundaries, and the
            // global dict for `category` survived buffering across the whole stream (rather than
            // resetting per page) without breaching its cardinality cap or memory budget.
            try (VortexReader reader = VortexReader.open(vortex)) {
                long totalRows = 0;
                int chunkCount = 0;
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    while (iter.hasNext()) {
                        try (Chunk chunk = iter.next()) {
                            chunkCount++;
                            LongArray idCol = chunk.column(ColumnName.of("ID"));
                            VarBinArray categoryCol = chunk.column(ColumnName.of("CATEGORY"));
                            for (long r = 0; r < chunk.rowCount(); r++) {
                                long id = idCol.getLong(r);
                                assertThat(id).isEqualTo(totalRows + r);
                                String expected = switch ((int) (id % 3)) {
                                    case 0 -> "LOW";
                                    case 1 -> "MEDIUM";
                                    default -> "HIGH";
                                };
                                assertThat(categoryCol.getString(r)).isEqualTo(expected);
                            }
                            totalRows += chunk.rowCount();
                        }
                    }
                }
                // The 10 pages coalesce on disk: 100,000 I64 ids are under Rust's 1 MB repartition
                // target (#470), so the writer emits a single chunk
                assertThat(chunkCount).isEqualTo(1);
                assertThat(totalRows).isEqualTo(100_000);
            }
        }

        @Test
        void emptyResultSetProducesEmptyFile(@TempDir Path tmp) throws Exception {
            // Given
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE empty_table (id BIGINT NOT NULL)");
            }
            Path vortex = tmp.resolve("empty.vortex");

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM empty_table", vortex);

            // Then
            try (VortexReader reader = VortexReader.open(vortex)) {
                assertThat(reader.dtype()).isInstanceOf(DType.Struct.class);
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isFalse();
                }
            }
        }

        @Test
        void nullValuesPreserveValidityViaMaskedArray(@TempDir Path tmp) throws Exception {
            // Given — nullable BIGINT and VARCHAR columns with mixed NULL rows. The writer
            // must emit vortex.masked wrapping the storage so isValid() distinguishes a real
            // 0 / "" value from a SQL NULL.
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE nullable_cols (n BIGINT, s VARCHAR(50))");
                stmt.execute("INSERT INTO nullable_cols VALUES (NULL, NULL)");
                stmt.execute("INSERT INTO nullable_cols VALUES (0, '')");
                stmt.execute("INSERT INTO nullable_cols VALUES (42, 'hi')");
            }
            Path vortex = tmp.resolve("nullable.vortex");
            JdbcImportOptions options = JdbcImportOptions.defaults().withWriteOptions(WriteOptions.defaults());

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM nullable_cols ORDER BY n NULLS FIRST", vortex, options);

            // Then — both columns decode as MaskedArray; row 0 is null, rows 1 and 2 are valid
            try (VortexReader reader = VortexReader.open(vortex)) {
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isTrue();
                    try (Chunk chunk = iter.next()) {
                        io.github.dfa1.vortex.reader.array.Array nCol = chunk.column(ColumnName.of("N"));
                        io.github.dfa1.vortex.reader.array.Array sCol = chunk.column(ColumnName.of("S"));
                        assertThat(nCol).isInstanceOf(io.github.dfa1.vortex.reader.array.MaskedArray.class);
                        assertThat(sCol).isInstanceOf(io.github.dfa1.vortex.reader.array.MaskedArray.class);

                        io.github.dfa1.vortex.reader.array.MaskedArray nMasked =
                                (io.github.dfa1.vortex.reader.array.MaskedArray) nCol;
                        assertThat(nMasked.isValid(0)).isFalse();
                        assertThat(nMasked.isValid(1)).isTrue();
                        assertThat(nMasked.isValid(2)).isTrue();
                        LongArray nInner = (LongArray) nMasked.inner();
                        assertThat(nInner.getLong(1)).isZero();
                        assertThat(nInner.getLong(2)).isEqualTo(42L);

                        io.github.dfa1.vortex.reader.array.MaskedArray sMasked =
                                (io.github.dfa1.vortex.reader.array.MaskedArray) sCol;
                        assertThat(sMasked.isValid(0)).isFalse();
                        assertThat(sMasked.isValid(1)).isTrue();
                        assertThat(sMasked.isValid(2)).isTrue();
                        VarBinArray sInner = (VarBinArray) sMasked.inner();
                        assertThat(sInner.getString(1)).isEmpty();
                        assertThat(sInner.getString(2)).isEqualTo("hi");
                    }
                }
            }
        }

        @Test
        void progressListenerIsInvokedPerChunk(@TempDir Path tmp) throws Exception {
            // Given
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE progress_test (n BIGINT NOT NULL)");
                for (int i = 0; i < 10; i++) {
                    stmt.execute("INSERT INTO progress_test VALUES (" + i + ")");
                }
            }
            Path vortex = tmp.resolve("progress.vortex");
            List<Long> checkpoints = new ArrayList<>();
            JdbcImportOptions options = JdbcImportOptions.defaults()
                                                .withChunkSize(3)
                                                .withProgressListener((done, _) -> checkpoints.add(done));

            // When
            JdbcImporter.importQuery(conn, "SELECT * FROM progress_test", vortex, options);

            // Then — 3 full chunks of 3 rows each trigger the listener; last partial chunk does not
            assertThat(checkpoints).containsExactly(3L, 6L, 9L);
        }
    }

    @Nested
    class ImportTable {

        @Test
        void selectsAllRowsFromTable(@TempDir Path tmp) throws Exception {
            // Given
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE products (id BIGINT NOT NULL, label VARCHAR(50) NOT NULL)");
                stmt.execute("INSERT INTO products VALUES (10, 'Widget')");
                stmt.execute("INSERT INTO products VALUES (20, 'Gadget')");
            }
            Path vortex = tmp.resolve("products.vortex");

            // When
            JdbcImporter.importTable(conn, "products", vortex);

            // Then
            try (VortexReader reader = VortexReader.open(vortex)) {
                DType.Struct schema = (DType.Struct) reader.dtype();
                assertThat(schema.fieldNames()).containsExactly(ColumnName.of("ID"), ColumnName.of("LABEL"));
                try (ScanIterator iter = reader.scan(ScanOptions.all())) {
                    assertThat(iter.hasNext()).isTrue();
                    try (Chunk chunk = iter.next()) {
                        assertThat(chunk.rowCount()).isEqualTo(2);
                    }
                }
            }
        }
    }
}
