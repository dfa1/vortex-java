package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanLimit;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.complex.impl.UnionListWriter;
import org.apache.arrow.vector.complex.impl.UnionMapWriter;
import org.apache.arrow.vector.complex.writer.BaseWriter;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// vortex-jni writes the types the Arrow export added last (#832) — a map, a Parquet Variant, every
/// GeoArrow geometry, with and without a CRS — and [ArrowOracle] compares vortex-java's export with
/// vortex-jni's own Arrow output, schema included: GeoArrow's child names (`vertices`, `rings`, …),
/// the CRS as GeoArrow JSON (one with a quote and a non-ASCII letter, which the JSON must escape and
/// keep), the variant's `arrow.parquet.variant` struct. A wkb column whose rows are all equal is
/// written as `vortex.constant`, an extension over binary storage the constant decoder refused.
class ArrowExportNestedExtensionsInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ArrowType F64 = new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);
    /// Three batches, so the file has several chunks and the scans prune, cut and slice them.
    private static final int BATCH = 3_000;
    private static final int BATCHES = 3;
    private static final String CRS = "{\"crs\":\"EPSG:4326 \\\"local\\\" é\"}";
    /// A point in WKB: little-endian, type 1, (1.0, 0.0).
    private static final byte[] WKB_POINT = {1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xf0, 0x3f, 0, 0, 0, 0, 0, 0, 0, 0};

    @TempDir
    static Path dir;
    private static Path file;

    static {
        NativeLoader.loadJni();
    }

    @BeforeAll
    static void writeWithJni() throws IOException {
        file = dir.resolve("nested.vortex");
        Schema schema = new Schema(List.of(
                Field.notNullable("id", new ArrowType.Int(64, true)),
                new Field("m", FieldType.nullable(new ArrowType.Map(false)), List.of(
                        new Field("entries", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                                Field.notNullable("key", ArrowType.Utf8.INSTANCE),
                                Field.nullable("value", new ArrowType.Int(64, true)))))),
                new Field("v", new FieldType(true, ArrowType.Struct.INSTANCE, null, extension("arrow.parquet.variant", null)),
                        List.of(Field.notNullable("metadata", ArrowType.Binary.INSTANCE),
                                Field.nullable("value", ArrowType.Binary.INSTANCE))),
                geometry("ls", "geoarrow.linestring", 1, CRS),
                geometry("poly", "geoarrow.polygon", 2, null),
                geometry("mp", "geoarrow.multipoint", 1, null),
                geometry("mls", "geoarrow.multilinestring", 2, null),
                geometry("mpoly", "geoarrow.multipolygon", 3, CRS),
                new Field("box", new FieldType(true, ArrowType.Struct.INSTANCE, null, extension("geoarrow.box", null)),
                        List.of(Field.notNullable("xmin", F64), Field.notNullable("ymin", F64),
                                Field.notNullable("xmax", F64), Field.notNullable("ymax", F64))),
                new Field("pt", new FieldType(true, ArrowType.Struct.INSTANCE, null, extension("geoarrow.point", CRS)),
                        List.of(Field.notNullable("x", F64), Field.notNullable("y", F64))),
                new Field("wkb", new FieldType(false, ArrowType.Binary.INSTANCE, null, extension("geoarrow.wkb", CRS)),
                        null)));
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build()) {
            for (int batch = 0; batch < BATCHES; batch++) {
                try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
                    root.allocateNew();
                    for (int i = 0; i < BATCH; i++) {
                        writeRow(root, i, (long) batch * BATCH + i);
                    }
                    for (String name : List.of("ls", "poly", "mp", "mls", "mpoly")) {
                        ((ListVector) root.getVector(name)).getWriter().setValueCount(BATCH);
                    }
                    root.setRowCount(BATCH);
                    try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                         ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                        Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, arrowSchema);
                        writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
                    }
                }
            }
        }
    }

    static Stream<Arguments> scans() {
        ColumnName id = ColumnName.of("id");
        long total = (long) BATCH * BATCHES;
        return Stream.of(
                Arguments.of("full", ScanOptions.all(), total),
                Arguments.of("filtered, every other row", ScanOptions.all().withFilter(
                        ScanFilter.and(ScanFilter.gte(id, 1_000L), ScanFilter.lt(id, 7_500L))), 6_500L),
                Arguments.of("row range across a chunk boundary",
                        ScanOptions.all().withRowRange(ScanRowRange.of(BATCH - 123, BATCH + 456)), 579L),
                Arguments.of("limited", ScanOptions.all().withLimit(ScanLimit.of(4_321)), 4_321L));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void javaExportsWhatJniExports(String name, ScanOptions options, long expectedRows) throws IOException {
        // Given: the file vortex-jni wrote in @BeforeAll
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isEqualTo(expectedRows);
    }

    /// Row `row` at index `i`: a map of 0 to 3 entries, null every 5th; a variant int8, null every
    /// 7th; each geometry of 0 to 2 parts, null every 6th; the wkb the same on every row.
    private static void writeRow(VectorSchemaRoot root, int i, long row) {
        ((BigIntVector) root.getVector("id")).setSafe(i, row);
        MapVector map = (MapVector) root.getVector("m");
        UnionMapWriter mapWriter = map.getWriter();
        mapWriter.setPosition(i);
        if (row % 5 == 0) {
            map.setNull(i);
        } else {
            mapWriter.startMap();
            for (int k = 0; k < row % 4; k++) {
                mapWriter.startEntry();
                byte[] key = ("k" + k).getBytes(StandardCharsets.UTF_8);
                try (ArrowBuf buf = ALLOCATOR.buffer(key.length)) {
                    buf.setBytes(0, key);
                    mapWriter.key().varChar().writeVarChar(0, key.length, buf);
                }
                mapWriter.value().bigInt().writeBigInt(row * 10 + k);
                mapWriter.endEntry();
            }
            mapWriter.endMap();
        }
        StructVector variant = (StructVector) root.getVector("v");
        if (row % 7 == 0) {
            variant.setNull(i);
        } else {
            variant.setIndexDefined(i);
            // Variant metadata: version 1, an empty dictionary; value: an int8 primitive
            variant.getChild("metadata", VarBinaryVector.class).setSafe(i, new byte[]{1, 0, 0});
            variant.getChild("value", VarBinaryVector.class).setSafe(i, new byte[]{0x0C, (byte) (row % 100)});
        }
        int[] depths = {1, 2, 1, 2, 3};
        String[] names = {"ls", "poly", "mp", "mls", "mpoly"};
        for (int g = 0; g < names.length; g++) {
            ListVector list = (ListVector) root.getVector(names[g]);
            UnionListWriter writer = list.getWriter();
            writer.setPosition(i);
            if (row % 6 == g) {
                list.setNull(i);
            } else {
                writeGeometry(writer, depths[g], (int) (row % 3), row);
            }
        }
        StructVector box = (StructVector) root.getVector("box");
        box.setIndexDefined(i);
        for (String corner : List.of("xmin", "ymin", "xmax", "ymax")) {
            box.getChild(corner, Float8Vector.class).setSafe(i, row + corner.length());
        }
        StructVector point = (StructVector) root.getVector("pt");
        point.setIndexDefined(i);
        point.getChild("x", Float8Vector.class).setSafe(i, row * 0.5);
        point.getChild("y", Float8Vector.class).setSafe(i, -row * 0.25);
        ((VarBinaryVector) root.getVector("wkb")).setSafe(i, WKB_POINT);
    }

    /// `parts` parts at every list level above the coordinates, each coordinate from `base`.
    private static void writeGeometry(BaseWriter.ListWriter writer, int depth, int parts, double base) {
        writer.startList();
        for (int p = 0; p < parts; p++) {
            if (depth == 1) {
                BaseWriter.StructWriter xy = writer.struct();
                xy.start();
                xy.float8("x").writeFloat8(base + p);
                xy.float8("y").writeFloat8(-base - p);
                xy.end();
            } else {
                writeGeometry(writer.list(), depth - 1, parts, base + p);
            }
        }
        writer.endList();
    }

    /// A GeoArrow list field `depth` lists deep over an `{x, y}` struct; the import does not read
    /// the child names, so they are Arrow's defaults.
    private static Field geometry(String name, String geoArrow, int depth, String crs) {
        Field inner = new Field("xy", FieldType.notNullable(ArrowType.Struct.INSTANCE),
                List.of(Field.notNullable("x", F64), Field.notNullable("y", F64)));
        for (int d = 1; d < depth; d++) {
            inner = new Field("item", FieldType.notNullable(ArrowType.List.INSTANCE), List.of(inner));
        }
        return new Field(name, new FieldType(true, ArrowType.List.INSTANCE, null, extension(geoArrow, crs)),
                List.of(inner));
    }

    private static Map<String, String> extension(String name, String metadata) {
        if (metadata == null) {
            return Map.of("ARROW:extension:name", name);
        }
        return Map.of("ARROW:extension:name", name, "ARROW:extension:metadata", metadata);
    }
}
