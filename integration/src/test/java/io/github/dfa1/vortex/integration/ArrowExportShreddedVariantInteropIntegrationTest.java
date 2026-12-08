package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// A shredded variant exported to Arrow as vortex-jni exports it (#843): Rust unshreds it, folding
/// each row's `typed_value` back into its Parquet Variant `value` binary (arrow-rs's
/// `unshred_variant`), so the column reads as the plain `arrow.parquet.variant` struct of
/// `metadata` and `value`. The comparison is byte for byte, through [ArrowOracle], so the encoding
/// choices (short strings, object field order, offset widths) must be arrow-rs's.
///
/// Each file is written by vortex-jni from an Arrow `arrow.parquet.variant` column with a
/// `typed_value`, which Rust's writer moves into the variant's shredded child.
class ArrowExportShreddedVariantInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 2_000;
    /// Variant metadata with an empty dictionary: version 1, sorted, no keys.
    private static final byte[] EMPTY_METADATA = {0x11, 0x00, 0x00};
    /// Variant metadata with the dictionary `a`, `b`, `c`: version 1, sorted, one-byte offsets.
    private static final byte[] ABC_METADATA = {0x11, 0x03, 0x00, 0x01, 0x02, 0x03, 'a', 'b', 'c'};

    static {
        NativeLoader.loadJni();
    }

    static Stream<Arguments> scans() {
        return Stream.of(
                Arguments.of("full", ScanOptions.all()),
                Arguments.of("filtered", ScanOptions.all().withFilter(ScanFilter.gte(ColumnName.of("id"), 700L))),
                Arguments.of("row range", ScanOptions.all().withRowRange(ScanRowRange.of(333, 1_777))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void aShreddedIntegerUnshredsAsVortexJniExportsIt(String name, ScanOptions options, @TempDir Path tmp)
            throws IOException {
        // Given: even rows shredded as an int32, odd rows a residual short string, every 9th row null
        Path file = tmp.resolve("int.vortex");
        Field typed = Field.nullable("typed_value", new ArrowType.Int(32, true));
        write(file, List.of(typed), (struct, i) -> {
            ((VarBinaryVector) struct.getChild("metadata")).setSafe(i, EMPTY_METADATA);
            if (i % 2 == 0) {
                ((IntVector) struct.getChild("typed_value")).setSafe(i, i * 1_000);
            } else {
                ((VarBinaryVector) struct.getChild("value")).setSafe(i, shortString("s" + i));
            }
        });

        // When / Then
        assertThat(ArrowOracle.assertSameRead(file, options)).isPositive();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void aShreddedObjectMergesItsResidualFieldsAsVortexJniExportsIt(String name, ScanOptions options,
                                                                    @TempDir Path tmp) throws IOException {
        // Given: objects with `a` shredded as int64, `b` as a string that falls back to a residual
        // value on some rows, and an unshredded `c` in the residual object on others
        Path file = tmp.resolve("object.vortex");
        Field a = new Field("a", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                Field.nullable("typed_value", new ArrowType.Int(64, true))));
        Field b = new Field("b", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                Field.nullable("value", ArrowType.Binary.INSTANCE),
                Field.nullable("typed_value", ArrowType.Utf8.INSTANCE)));
        Field typed = new Field("typed_value", FieldType.nullable(ArrowType.Struct.INSTANCE), List.of(a, b));
        write(file, List.of(typed), (struct, i) -> {
            ((VarBinaryVector) struct.getChild("metadata")).setSafe(i, ABC_METADATA);
            StructVector object = (StructVector) struct.getChild("typed_value");
            if (i % 5 == 4) {
                // not an object at all: the whole row is a residual int8
                ((VarBinaryVector) struct.getChild("value")).setSafe(i, new byte[]{0x0c, (byte) i});
                return;
            }
            object.setIndexDefined(i);
            StructVector fieldA = (StructVector) object.getChild("a");
            fieldA.setIndexDefined(i);
            if (i % 3 != 0) {
                ((BigIntVector) fieldA.getChild("typed_value")).setSafe(i, i * 7L);
            }
            StructVector fieldB = (StructVector) object.getChild("b");
            fieldB.setIndexDefined(i);
            if (i % 8 == 1) {
                ((VarBinaryVector) fieldB.getChild("value")).setSafe(i, new byte[]{0x0c, 42});
            } else if (i % 8 == 5) {
                // a residual object with two-byte offsets where one would do: arrow-rs rebuilds a
                // field's value, so the export must come out with one-byte offsets, {"c": int8 i}
                ((VarBinaryVector) fieldB.getChild("value")).setSafe(i,
                        new byte[]{0x06, 0x01, 0x02, 0x00, 0x00, 0x02, 0x00, 0x0c, (byte) i});
            } else {
                ((VarCharVector) fieldB.getChild("typed_value")).setSafe(i,
                        ("b-" + "x".repeat(i % 70)).getBytes(StandardCharsets.UTF_8));
            }
            if (i % 2 == 0) {
                // partial shredding: `c` lives in the residual object, {"c": int8 i}
                ((VarBinaryVector) struct.getChild("value")).setSafe(i,
                        new byte[]{0x02, 0x01, 0x02, 0x00, 0x02, 0x0c, (byte) i});
            }
        });

        // When / Then
        assertThat(ArrowOracle.assertSameRead(file, options)).isPositive();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void aShreddedListRebuildsItsElementsAsVortexJniExportsIt(String name, ScanOptions options, @TempDir Path tmp)
            throws IOException {
        // Given: lists of int32 elements, some elements a residual short string instead
        Path file = tmp.resolve("list.vortex");
        Field element = new Field("element", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                Field.nullable("value", ArrowType.Binary.INSTANCE),
                Field.nullable("typed_value", new ArrowType.Int(32, true))));
        Field typed = new Field("typed_value", FieldType.nullable(ArrowType.List.INSTANCE), List.of(element));
        write(file, List.of(typed), (struct, i) -> {
            ((VarBinaryVector) struct.getChild("metadata")).setSafe(i, EMPTY_METADATA);
            ListVector list = (ListVector) struct.getChild("typed_value");
            StructVector elements = (StructVector) list.getDataVector();
            int start = list.startNewValue(i);
            // every 50th row past 255 elements and 255 data bytes: the large flag, two-byte offsets
            int count = i % 50 == 0 ? 300 : i % 4;
            for (int e = 0; e < count; e++) {
                elements.setIndexDefined(start + e);
                if (e == 2) {
                    ((VarBinaryVector) elements.getChild("value")).setSafe(start + e, shortString("e" + i));
                } else {
                    ((IntVector) elements.getChild("typed_value")).setSafe(start + e, i + e);
                }
            }
            list.endValue(i, count);
        });

        // When / Then
        assertThat(ArrowOracle.assertSameRead(file, options)).isPositive();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void aShreddedObjectOfEveryPrimitiveKeepsArrowRsFieldOrder(String name, ScanOptions options, @TempDir Path tmp)
            throws IOException {
        // Given: fields declared out of name order, so the values' insertion order and the
        // header's order by name differ; each field missing on some rows
        Path file = tmp.resolve("primitives.vortex");
        byte[] metadata = metadata("bin", "bool", "f32", "f64", "i16", "i8");
        List<Field> fields = List.of(
                shell("i8", new ArrowType.Int(8, true)),
                shell("bool", ArrowType.Bool.INSTANCE),
                shell("f64", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                shell("bin", ArrowType.Binary.INSTANCE),
                shell("i16", new ArrowType.Int(16, true)),
                shell("f32", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)));
        Field typed = new Field("typed_value", FieldType.nullable(ArrowType.Struct.INSTANCE), fields);
        write(file, List.of(typed), (struct, i) -> {
            ((VarBinaryVector) struct.getChild("metadata")).setSafe(i, metadata);
            StructVector object = (StructVector) struct.getChild("typed_value");
            object.setIndexDefined(i);
            for (Field field : fields) {
                StructVector shell = (StructVector) object.getChild(field.getName());
                shell.setIndexDefined(i);
                if ((i + field.getName().length()) % 6 == 0) {
                    continue; // missing on this row
                }
                switch (shell.getChild("typed_value")) {
                    case TinyIntVector v -> v.setSafe(i, (byte) i);
                    case BitVector v -> v.setSafe(i, i % 3 == 0 ? 1 : 0);
                    case Float8Vector v -> v.setSafe(i, i / 3.0);
                    case VarBinaryVector v -> v.setSafe(i, new byte[]{(byte) i, 1, 2});
                    case SmallIntVector v -> v.setSafe(i, (short) (i * 31));
                    case Float4Vector v -> v.setSafe(i, i / 7.0f);
                    default -> throw new IllegalStateException(field.toString());
                }
            }
        });

        // When / Then
        assertThat(ArrowOracle.assertSameRead(file, options)).isPositive();
    }

    @Test
    void aShreddedIntegerReadsTheSameEveryWay(@TempDir Path tmp) throws IOException {
        // Given: a fully shredded column, no residual value anywhere
        Path file = tmp.resolve("full.vortex");
        Field typed = Field.nullable("typed_value", new ArrowType.Int(32, true));
        write(file, List.of(typed), (struct, i) -> {
            ((VarBinaryVector) struct.getChild("metadata")).setSafe(i, EMPTY_METADATA);
            ((IntVector) struct.getChild("typed_value")).setSafe(i, -i);
        });

        // When
        long result = ArrowOracle.assertSameRead(file, ScanOptions.all());

        // Then
        assertThat(result).isEqualTo(ROWS);
    }

    /// Fills one row of the variant struct; the struct row is already marked valid.
    @FunctionalInterface
    private interface Row {
        void fill(StructVector struct, int i);
    }

    /// Writes `id` and a nullable variant `v` of `metadata`, `value` and the given shredded fields,
    /// every 9th row null.
    private static void write(Path file, List<Field> shredded, Row row) throws IOException {
        List<Field> children = new java.util.ArrayList<>();
        children.add(Field.notNullable("metadata", ArrowType.Binary.INSTANCE));
        children.add(Field.nullable("value", ArrowType.Binary.INSTANCE));
        children.addAll(shredded);
        FieldType variant = new FieldType(true, ArrowType.Struct.INSTANCE, null,
                Map.of("ARROW:extension:name", "arrow.parquet.variant", "ARROW:extension:metadata", ""));
        Schema schema = new Schema(List.of(Field.notNullable("id", new ArrowType.Int(64, true)),
                new Field("v", variant, children)));
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toUri().toString(), schema, ALLOCATOR)
                .build();
             VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            BigIntVector id = (BigIntVector) root.getVector("id");
            StructVector struct = (StructVector) root.getVector("v");
            for (int i = 0; i < ROWS; i++) {
                id.setSafe(i, i);
                // a null row still needs valid metadata under it
                ((VarBinaryVector) struct.getChild("metadata")).setSafe(i, EMPTY_METADATA);
                if (i % 9 == 8) {
                    struct.setNull(i);
                    continue;
                }
                struct.setIndexDefined(i);
                row.fill(struct, i);
            }
            root.setRowCount(ROWS);
            try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                 ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, arrowSchema);
                writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
            }
        }
    }

    /// An object field shell holding only a `typed_value` of `type`.
    private static Field shell(String name, ArrowType type) {
        return new Field(name, FieldType.notNullable(ArrowType.Struct.INSTANCE),
                List.of(Field.nullable("typed_value", type)));
    }

    /// Variant metadata of the given keys, in that order, sorted flag set, one-byte offsets.
    private static byte[] metadata(String... keys) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0x11);
        out.write(keys.length);
        int offset = 0;
        out.write(offset);
        for (String key : keys) {
            offset += key.length();
            out.write(offset);
        }
        for (String key : keys) {
            out.writeBytes(key.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    /// A Parquet Variant short string: header `length << 2 | 1`, then the bytes.
    private static byte[] shortString(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[bytes.length + 1];
        out[0] = (byte) (bytes.length << 2 | 1);
        System.arraycopy(bytes, 0, out, 1, bytes.length);
        return out;
    }
}
