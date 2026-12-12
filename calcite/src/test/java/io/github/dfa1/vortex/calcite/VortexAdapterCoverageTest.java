package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.core.model.Editions;

import io.github.dfa1.vortex.core.model.ColumnName;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;

import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.linq4j.Enumerator;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Coverage for the adapter surface across every column type: SQL type mapping
/// ([VortexTable#getRowType]), row materialization ([VortexTable] scan + enumerator),
/// [VortexSchema] lookup, and [VortexAggregates].
class VortexAdapterCoverageTest {

    // One column per logical type the adapter maps; three rows.
    private static final DType.Struct SCHEMA = DType.structBuilder()
            .field(ColumnName.of("i8"), DTypes.I8)
            .field(ColumnName.of("i16"), DTypes.I16)
            .field(ColumnName.of("i32"), DTypes.I32)
            .field(ColumnName.of("i64"), DTypes.I64)
            .field(ColumnName.of("u8"), DTypes.U8)
            .field(ColumnName.of("u16"), DTypes.U16)
            .field(ColumnName.of("u32"), DTypes.U32)
            .field(ColumnName.of("u64"), DTypes.U64)
            .field(ColumnName.of("f32"), DTypes.F32)
            .field(ColumnName.of("f64"), DTypes.F64)
            .field(ColumnName.of("s"), DTypes.UTF8)
            .field(ColumnName.of("b"), DTypes.BOOL)
            .build();

    @TempDir
    static Path tmp;
    private static Path file;

    @BeforeAll
    static void write() throws Exception {
        // a legacy file: its zone sums answer SUM without a scan
        file = LegacyFiles.file("adapter-alltypes.vortex", target -> {
            try (var ch = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var w = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults().withEdition(Editions.CORE_2025_10_0))) {
                w.writeChunk(Map.ofEntries(
                        Map.entry(ColumnName.of("i8"), new byte[]{1, 2, 3}),
                        Map.entry(ColumnName.of("i16"), new short[]{10, 20, 30}),
                        Map.entry(ColumnName.of("i32"), new int[]{100, 200, 300}),
                        Map.entry(ColumnName.of("i64"), new long[]{1000L, 2000L, 3000L}),
                        Map.entry(ColumnName.of("u8"), new byte[]{4, 5, 6}),
                        Map.entry(ColumnName.of("u16"), new short[]{40, 50, 60}),
                        Map.entry(ColumnName.of("u32"), new int[]{400, 500, 600}),
                        Map.entry(ColumnName.of("u64"), new long[]{4000L, 5000L, 6000L}),
                        Map.entry(ColumnName.of("f32"), new float[]{1.5f, 2.5f, 3.5f}),
                        Map.entry(ColumnName.of("f64"), new double[]{1.25, 2.25, 3.25}),
                        Map.entry(ColumnName.of("s"), new String[]{"a", "b", "c"}),
                        Map.entry(ColumnName.of("b"), new boolean[]{true, false, true})));
            }
        });
    }

    private static ReadRegistry registry() {
        return ReadRegistry.builder().registerDefaults().build();
    }

    @Test
    void getRowType_mapsEveryColumnToItsSqlType() {
        // Given / When
        RelDataType rowType = new VortexTable(file).getRowType(new JavaTypeFactoryImpl());

        // Then — one SqlTypeName per logical type. Unsigned integers map to the next wider signed
        // SQL type so the declared type holds their full range (#216); U64 is the exception (no
        // wider SQL integer) and maps to DECIMAL(20, 0).
        Map<String, SqlTypeName> expected = Map.ofEntries(
                Map.entry("i8", SqlTypeName.TINYINT), Map.entry("u8", SqlTypeName.SMALLINT),
                Map.entry("i16", SqlTypeName.SMALLINT), Map.entry("u16", SqlTypeName.INTEGER),
                Map.entry("i32", SqlTypeName.INTEGER), Map.entry("u32", SqlTypeName.BIGINT),
                Map.entry("i64", SqlTypeName.BIGINT), Map.entry("u64", SqlTypeName.DECIMAL),
                Map.entry("f32", SqlTypeName.REAL), Map.entry("f64", SqlTypeName.DOUBLE),
                Map.entry("s", SqlTypeName.VARCHAR), Map.entry("b", SqlTypeName.BOOLEAN));
        assertThat(rowType.getFieldList()).hasSize(12);
        expected.forEach((col, sql) ->
                assertThat(rowType.getField(col, false, false).getType().getSqlTypeName()).isEqualTo(sql));
    }

    @Test
    void scan_materializesEveryColumnToItsJavaType() {
        // Given
        VortexTable table = new VortexTable(file);

        // When — full scan (no filter, all columns)
        List<Object[]> rows = new ArrayList<>();
        try (Enumerator<Object[]> en = table.scan(null, List.of(), null).enumerator()) {
            while (en.moveNext()) {
                rows.add(en.current());
            }
        }

        // Then — first row carries the right boxed types and values
        assertThat(rows).hasSize(3);
        Object[] r0 = rows.getFirst();
        // column order matches the schema
        // each narrow integer boxes as its SQL type's class, which Calcite's generated code casts to
        assertThat(r0[0]).isEqualTo((byte) 1);   // i8  -> Byte, as TINYINT needs
        assertThat(r0[1]).isEqualTo((short) 10); // i16 -> Short, as SMALLINT needs
        assertThat(r0[2]).isEqualTo(100);        // i32 -> Integer
        assertThat(r0[3]).isEqualTo(1000L);      // i64 -> Long
        assertThat(r0[4]).isEqualTo((short) 4);  // u8  -> Short (zero-extended into SMALLINT)
        assertThat(r0[5]).isEqualTo(40);         // u16 -> Integer (zero-extended into INTEGER)
        assertThat(r0[7]).isEqualTo(new java.math.BigDecimal(4000)); // u64 -> BigDecimal
        assertThat(r0[8]).isEqualTo(1.5f);       // f32 -> Float, as its REAL type needs
        assertThat(r0[9]).isEqualTo(1.25);       // f64 -> Double
        assertThat(r0[10]).isEqualTo("a");       // s   -> String
        assertThat(r0[11]).isEqualTo(true);      // b   -> Boolean
    }

    @Test
    void table_totalRowsAndStats() {
        // Given / When / Then
        VortexTable table = new VortexTable(file);
        assertThat(table.totalRows()).isEqualTo(3);
        VortexTable.ColumnStats columnStats = table.statsAndRows(ColumnName.of("i64"));
        assertThat(columnStats.stats()).isNotNull();
        assertThat(columnStats.totalRows()).isEqualTo(3);
    }

    @Test
    void getStatistic_reportsTheRowCount() {
        // Given
        VortexTable table = new VortexTable(file);

        // When
        Double result = table.getStatistic().getRowCount();

        // Then — Calcite's default (no statistic) is a null row count, which makes it guess the
        // table size when ordering joins
        assertThat(result).isEqualTo(3.0);
    }

    @Test
    void schemaAndRowCount_areReadFromTheFooterOnce(@TempDir Path dir) throws Exception {
        // Given a table whose footer was read, then the file goes away
        Path copy = java.nio.file.Files.copy(file, dir.resolve("copy.vortex"));
        VortexTable table = new VortexTable(copy);
        table.getRowType(new JavaTypeFactoryImpl());
        java.nio.file.Files.delete(copy);

        // When — planning calls that used to reopen the file each time
        long result = table.totalRows();

        // Then
        assertThat(result).isEqualTo(3);
        assertThat(table.getRowType(new JavaTypeFactoryImpl()).getFieldCount()).isEqualTo(12);
    }

    @Test
    void enumerator_resetUnsupportedAndCloseReleasesOpenChunk() {
        // Given a scan positioned inside the first chunk
        Enumerator<Object[]> en = new VortexTable(file).scan(null, List.of(), null).enumerator();
        assertThat(en.moveNext()).isTrue();

        // When / Then — reset is unsupported, and close must release the still-open chunk cleanly
        assertThatThrownBy(en::reset).isInstanceOf(UnsupportedOperationException.class);
        en.close();
    }

    @Nested
    class MissingFile {

        // A path that does not exist makes VortexReader.open throw IOException, which every entry
        // point wraps as UncheckedIOException — these are the file-open failure branches.
        private final VortexTable table = new VortexTable(tmp.resolve("does-not-exist.vortex"));

        @Test
        void getRowType_wrapsOpenFailure() {
            // When / Then
            assertThatThrownBy(() -> table.getRowType(new JavaTypeFactoryImpl()))
                    .isInstanceOf(java.io.UncheckedIOException.class);
        }

        @Test
        void statsAndRows_wrapsOpenFailure() {
            // When / Then
            assertThatThrownBy(() -> table.statsAndRows(ColumnName.of("i64")))
                    .isInstanceOf(java.io.UncheckedIOException.class);
        }

        @Test
        void totalRows_wrapsOpenFailure() {
            // When / Then
            assertThatThrownBy(table::totalRows).isInstanceOf(java.io.UncheckedIOException.class);
        }

        @Test
        void scan_wrapsOpenFailure() {
            // When / Then — the enumerator constructor opens the reader and wraps the failure
            assertThatThrownBy(() -> table.scan(null, List.of(), null).enumerator())
                    .isInstanceOf(java.io.UncheckedIOException.class);
        }
    }

    @Nested
    class Schema {

        @Test
        void table_returnsRegisteredTable() {
            // Given
            VortexSchema schema = new VortexSchema(Map.of("t", file));

            // When / Then
            assertThat(schema.table("t")).isNotNull();
        }

        @Test
        void table_unknownName_throws() {
            // Given
            VortexSchema schema = new VortexSchema(Map.of("t", file));

            // When / Then
            assertThatThrownBy(() -> schema.table("nope"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("nope");
        }
    }

    @Nested
    class Aggregates {

        @Test
        void integerColumn_sumIsExactLong() throws Exception {
            // Given / When
            try (VortexReader reader = VortexReader.open(file, registry())) {
                VortexAggregates.Summary s = VortexAggregates.of(reader, ColumnName.of("i64"));

                // Then — sum stays a Long (not promoted to Double), avg derived, min/max from stats
                assertThat(s.sum()).isInstanceOf(Long.class).isEqualTo(6000L);
                assertThat(s.count()).isEqualTo(3);
                assertThat(s.avg()).isEqualTo(2000.0);
                assertThat(((Number) s.min()).longValue()).isEqualTo(1000L);
                assertThat(((Number) s.max()).longValue()).isEqualTo(3000L);
                assertThat(s.minMaxSource()).isEqualTo(VortexAggregates.Source.ZONE_STATS_PUSHDOWN);
                // SUM now folds the per-zone zone-map sum the Java writer emits — no data decoded.
                assertThat(s.sumSource()).isEqualTo(VortexAggregates.Source.ZONE_STATS_PUSHDOWN);
            }
        }

        @Test
        void floatColumn_sumIsDouble() throws Exception {
            // Given / When
            try (VortexReader reader = VortexReader.open(file, registry())) {
                VortexAggregates.Summary s = VortexAggregates.of(reader, ColumnName.of("f64"));

                // Then
                assertThat(s.sum()).isInstanceOf(Double.class);
                assertThat(s.sum().doubleValue()).isEqualTo(6.75);
                assertThat(s.avg()).isEqualTo(2.25);
            }
        }

        @Test
        void narrowIntColumn_sumsViaIntArrayIntoLong() throws Exception {
            // Given / When — i32 decodes to IntArray, summed into a long (exact)
            try (VortexReader reader = VortexReader.open(file, registry())) {
                VortexAggregates.Summary s = VortexAggregates.of(reader, ColumnName.of("i32"));

                // Then
                assertThat(s.sum()).isInstanceOf(Long.class).isEqualTo(600L); // 100+200+300
            }
        }

        @Test
        void floatColumn_sumsViaFloatArrayIntoDouble() throws Exception {
            // Given / When — f32 decodes to FloatArray, accumulated into a double
            try (VortexReader reader = VortexReader.open(file, registry())) {
                VortexAggregates.Summary s = VortexAggregates.of(reader, ColumnName.of("f32"));

                // Then
                assertThat(s.sum()).isInstanceOf(Double.class);
                assertThat(s.sum().doubleValue()).isEqualTo(7.5); // 1.5+2.5+3.5
            }
        }

        @Test
        void nonNumericColumn_throws() throws Exception {
            // Given / When / Then — a UTF8 column has no numeric array branch
            try (VortexReader reader = VortexReader.open(file, registry())) {
                assertThatThrownBy(() -> VortexAggregates.of(reader, ColumnName.of("s")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("not a numeric column");
            }
        }

        @Test
        void noZoneMap_sumFallsBackToFullScan(@TempDir Path noStats) throws Exception {
            // Given — a file written with zone maps off, so no per-zone SUM exists to fold
            Path bare = noStats.resolve("nostats.vortex");
            WriteOptions noZoneMaps = WriteOptions.cascading(0).withZoneMaps(false).withGlobalDict(true).withoutEditions();
            try (var ch = FileChannel.open(bare, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var w = VortexWriter.create(ch, SCHEMA, noZoneMaps)) {
                w.writeChunk(Map.ofEntries(
                        Map.entry(ColumnName.of("i8"), new byte[]{1, 2, 3}),
                        Map.entry(ColumnName.of("i16"), new short[]{10, 20, 30}),
                        Map.entry(ColumnName.of("i32"), new int[]{100, 200, 300}),
                        Map.entry(ColumnName.of("i64"), new long[]{1000L, 2000L, 3000L}),
                        Map.entry(ColumnName.of("u8"), new byte[]{4, 5, 6}),
                        Map.entry(ColumnName.of("u16"), new short[]{40, 50, 60}),
                        Map.entry(ColumnName.of("u32"), new int[]{400, 500, 600}),
                        Map.entry(ColumnName.of("u64"), new long[]{4000L, 5000L, 6000L}),
                        Map.entry(ColumnName.of("f32"), new float[]{1.5f, 2.5f, 3.5f}),
                        Map.entry(ColumnName.of("f64"), new double[]{1.25, 2.25, 3.25}),
                        Map.entry(ColumnName.of("s"), new String[]{"a", "b", "c"}),
                        Map.entry(ColumnName.of("b"), new boolean[]{true, false, true})));
            }

            // When
            try (VortexReader reader = VortexReader.open(bare, registry())) {
                VortexAggregates.Summary s = VortexAggregates.of(reader, ColumnName.of("i64"));

                // Then — sum still exact, but sourced from a streaming scan, not the (absent) zone map
                assertThat(s.sum()).isInstanceOf(Long.class).isEqualTo(6000L);
                assertThat(s.sumSource()).isEqualTo(VortexAggregates.Source.FULL_SCAN);
            }
        }
    }
}
