package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Export to a caller's target schema (#842) against vortex-jni. vortex-jni 0.96 has no target
/// export, so each target is read from a file vortex-jni wrote and compared, value by value, with
/// vortex-jni's own default Arrow output: the layout changes, the values must not. The file is
/// [ArrowImportInteropIntegrationTest]'s fixture, whose low-cardinality strings vortex-jni writes as
/// dictionaries, so the dictionary target sees real Vortex dictionaries.
class ArrowTargetExportInteropIntegrationTest {

    @TempDir
    static Path tmp;

    private static Path file;

    @BeforeAll
    static void writeWithJni() throws IOException {
        file = tmp.resolve("jni.vortex");
        List<VectorSchemaRoot> batches = ArrowImportInteropIntegrationTest.batches(ArrowImportInteropIntegrationTest.SCHEMA);
        try {
            WriteParityOracle.writeWithJni(file, batches);
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    @Test
    void stringsBinariesAndListsExportToTheTargetLayouts() throws IOException {
        // Given: every column to an offset or large layout instead of views and plain lists
        Schema target = new Schema(List.of(
                Field.nullable("utf8", ArrowType.LargeUtf8.INSTANCE),
                Field.nullable("large_utf8", ArrowType.Utf8.INSTANCE),
                Field.nullable("utf8_view", ArrowType.Utf8.INSTANCE),
                Field.nullable("bin", ArrowType.LargeBinary.INSTANCE),
                list("list", ArrowType.LargeList.INSTANCE, Field.nullable("item", new ArrowType.Int(32, true))),
                list("list_view", ArrowType.LargeListView.INSTANCE, Field.nullable("item", new ArrowType.Int(32, true))),
                list("large_list", ArrowType.ListView.INSTANCE, Field.nullable("item", ArrowType.Utf8.INSTANCE)),
                new Field("struct", FieldType.nullable(ArrowType.Struct.INSTANCE), List.of(
                        Field.nullable("a", new ArrowType.Int(32, true)),
                        Field.nullable("b", ArrowType.LargeUtf8.INSTANCE))),
                new Field("map", FieldType.nullable(new ArrowType.Map(false)), List.of(
                        new Field("entries", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                                Field.notNullable("key", ArrowType.LargeUtf8.INSTANCE),
                                Field.nullable("value", new ArrowType.Int(64, true))))))));
        ScanOptions options = ScanOptions.columns(columns(target));

        // When
        long result = ArrowOracle.assertSameReadAs(file, options, target);

        // Then
        assertThat(result).isEqualTo(6_000);
    }

    @Test
    void dictionaryTargetsMatchVortexJniOnAFilteredScan() throws IOException {
        // Given: strings to Int8 and UInt16 indices, a bitpacked int column hashed into Int32 ones;
        // filtered, so the scan reads the dictionaries a zone at a time
        Schema target = new Schema(List.of(
                dictionary("utf8", ArrowType.Utf8.INSTANCE, 1L, new ArrowType.Int(8, true)),
                dictionary("large_utf8", ArrowType.LargeUtf8.INSTANCE, 2L, new ArrowType.Int(16, false)),
                dictionary("i32", new ArrowType.Int(32, true), 3L, new ArrowType.Int(32, true))));
        ScanOptions options = ScanOptions.columns(columns(target))
                .withFilter(ScanFilter.gte(ColumnName.of("id"), 2_500L * 1_000_003L));
        // the fixture stores id * 1_000_003, so this keeps rows 2500..5999; the filter column is not
        // projected, so both sides project the same three

        // When
        long result = ArrowOracle.assertSameReadAs(file, options, target);

        // Then
        assertThat(result).isEqualTo(3_500);
    }

    @Test
    void stringAndDictionaryTargetsMatchVortexJniOnARowRange() throws IOException {
        // Given: a row range across the two batches vortex-jni wrote, so chunks are cut mid-way
        Schema target = new Schema(List.of(
                Field.nullable("utf8_view", ArrowType.LargeUtf8.INSTANCE),
                dictionary("utf8", ArrowType.Utf8.INSTANCE, 1L, new ArrowType.Int(32, true))));
        ScanOptions options = ScanOptions.columns(columns(target)).withRowRange(ScanRowRange.of(1_234, 4_321));

        // When
        long result = ArrowOracle.assertSameReadAs(file, options, target);

        // Then
        assertThat(result).isEqualTo(3_087);
    }

    @Test
    void anExtensionExportsItsStorageUnderAFieldNamingItsVortexId() throws IOException {
        // Given: date32, a vortex.date in days (wire tag 4, "BA==" in base64), as its Int32 storage
        Schema target = new Schema(List.of(new Field("date32", new FieldType(true, new ArrowType.Int(32, true), null,
                Map.of("ARROW:extension:name", "vortex.date",
                        "ARROW:extension:metadata", "BA==",
                        "vortex:extension:metadata:encoding", "base64")), null)));

        // When
        long result = ArrowOracle.assertSameReadAs(file, ScanOptions.columns(columns(target)), target);

        // Then: the days, as vortex-jni's Date(DAY) holds them
        assertThat(result).isEqualTo(6_000);
    }

    @Test
    void anExtensionDoesNotExportToATypeThatDoesNotDescribeIt() throws IOException {
        // Given: date32 to a plain Int32, which imports as I32, not as vortex.date; Rust refuses it
        Schema target = new Schema(List.of(Field.nullable("date32", new ArrowType.Int(32, true))));

        try (VortexReader reader = VortexReader.open(file);
             BufferAllocator allocator = new RootAllocator();
             ArrowReader arrow = ArrowExport.reader(reader, ScanOptions.columns(columns(target)), target, allocator)) {

            // When / Then
            assertThatThrownBy(arrow::loadNextBatch)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("does not describe it");
        }
    }

    private static Field list(String name, ArrowType type, Field item) {
        return new Field(name, FieldType.nullable(type), List.of(item));
    }

    private static Field dictionary(String name, ArrowType values, long id, ArrowType.Int index) {
        return new Field(name, new FieldType(true, values, new DictionaryEncoding(id, false, index)), null);
    }

    private static ColumnName[] columns(Schema target) {
        return target.getFields().stream().map(f -> ColumnName.of(f.getName())).toArray(ColumnName[]::new);
    }
}
