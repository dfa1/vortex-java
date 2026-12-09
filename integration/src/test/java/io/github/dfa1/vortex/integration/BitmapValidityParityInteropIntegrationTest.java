package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.function.IntPredicate;

/// The validity bitmap of a nullable struct or list compressed as Rust compresses it (#828):
/// Rust's bool schemes, run-end and sparse, chosen by Rust's estimates and kept only when smaller
/// than the bitmap. Each null pattern lands on one of Rust's outcomes, and vortex-java must write
/// the encoding tree vortex-jni writes for the same Arrow batch ([WriteParityOracle]). A bool
/// column's values take the same schemes.
class BitmapValidityParityInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final int ROWS = 4_000;

    /// Null patterns, each on another side of Rust's estimates.
    enum Nulls {
        /// No row null: Rust writes no validity child (#857).
        NONE(i -> false),
        /// Every 3rd row null: exception indices a `vortex.sequence` would hold, which vortex-java's
        /// old actual-bytes rule took as sparse; Rust's estimate keeps the bitmap.
        SEQUENCE(i -> i % 3 == 0),
        /// One row in 100 null, under Rust's sparse break-even of about 1 in 32: sparse.
        SPARSE(i -> i % 100 == 0),
        /// Alternating runs of 800 rows: run-end.
        RUNS(i -> (i / 800) % 2 == 1),
        /// About half the rows null, scattered by a multiplicative hash: the bitmap.
        RANDOM(i -> Long.bitCount(i * 0x9E3779B97F4A7C15L) % 2 == 0);

        private final IntPredicate isNull;

        Nulls(IntPredicate isNull) {
            this.isNull = isNull;
        }
    }

    @ParameterizedTest
    @EnumSource(Nulls.class)
    void aNullableStructAndListWriteTheValidityVortexJniWrites(Nulls nulls, @TempDir Path tmp) throws IOException {
        // Given: a nullable struct, list and map, all null on the same rows (none for NONE, #857)
        Field item = Field.nullable("item", new ArrowType.Int(32, true));
        Schema schema = new Schema(List.of(
                new Field("s", FieldType.nullable(ArrowType.Struct.INSTANCE),
                        List.of(Field.nullable("a", new ArrowType.Int(32, true)))),
                new Field("l", FieldType.nullable(ArrowType.List.INSTANCE), List.of(item)),
                new Field("m", FieldType.nullable(new ArrowType.Map(false)), List.of(
                        new Field("entries", FieldType.notNullable(ArrowType.Struct.INSTANCE), List.of(
                                Field.notNullable("key", ArrowType.Utf8.INSTANCE),
                                Field.nullable("value", new ArrowType.Int(64, true))))))));
        boolean[] isNull = new boolean[ROWS];
        for (int i = 0; i < ROWS; i++) {
            isNull[i] = nulls.isNull.test(i);
        }
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            StructVector struct = (StructVector) root.getVector("s");
            IntVector field = (IntVector) struct.getChild("a");
            ListVector list = (ListVector) root.getVector("l");
            IntVector elements = (IntVector) list.getDataVector();
            MapVector map = (MapVector) root.getVector("m");
            StructVector entries = (StructVector) map.getDataVector();
            VarCharVector keys = (VarCharVector) entries.getChild("key");
            BigIntVector values = (BigIntVector) entries.getChild("value");
            int element = 0;
            int entry = 0;
            for (int i = 0; i < ROWS; i++) {
                field.setSafe(i, i);
                if (isNull[i]) {
                    struct.setNull(i);
                    list.setNull(i);
                    map.setNull(i);
                    continue;
                }
                struct.setIndexDefined(i);
                list.startNewValue(i);
                elements.setSafe(element++, i);
                list.endValue(i, 1);
                map.startNewValue(i);
                keys.setSafe(entry, ("k" + i % 7).getBytes(StandardCharsets.UTF_8));
                values.setSafe(entry, i);
                entries.setIndexDefined(entry++);
                map.endValue(i, 1);
            }
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    @ParameterizedTest
    @EnumSource(Nulls.class)
    void aBoolColumnCompressesAsVortexJniCompressesIt(Nulls pattern, @TempDir Path tmp) throws IOException {
        // Given: a non-null bool column true where the pattern says null, so its values take
        // Rust's bool schemes too, where vortex-java kept every bool column a plain bitmap
        Schema schema = new Schema(List.of(Field.notNullable("b", ArrowType.Bool.INSTANCE)));
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            BitVector bits = (BitVector) root.getVector("b");
            for (int i = 0; i < ROWS; i++) {
                bits.setSafe(i, pattern.isNull.test(i) ? 1 : 0);
            }
            root.setRowCount(ROWS);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    @Test
    void theTicketsListOfNullableStructsWritesTheValidityVortexJniWrites(@TempDir Path tmp) throws IOException {
        // Given: #828's repro, a non-null list of nullable one-field structs, 1000 rows of r % 3
        // elements; element e a null struct when e % 4 == 0, its field null when e % 5 == 0.
        // vortex-jni keeps the struct validity a vortex.bool, vortex-java wrote
        // vortex.sparse(vortex.sequence, vortex.bool)
        Field struct = new Field("item", FieldType.nullable(ArrowType.Struct.INSTANCE),
                List.of(Field.nullable("f", new ArrowType.Int(32, true))));
        Schema schema = new Schema(List.of(new Field("l", FieldType.notNullable(ArrowType.List.INSTANCE),
                List.of(struct))));
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            ListVector list = (ListVector) root.getVector("l");
            StructVector elements = (StructVector) list.getDataVector();
            IntVector field = (IntVector) elements.getChild("f");
            int e = 0;
            for (int r = 0; r < 1_000; r++) {
                list.startNewValue(r);
                for (int k = 0; k < r % 3; k++, e++) {
                    if (e % 4 == 0) {
                        elements.setNull(e);
                    } else {
                        elements.setIndexDefined(e);
                    }
                    if (e % 5 == 0) {
                        field.setNull(e);
                    } else {
                        field.setSafe(e, e);
                    }
                }
                list.endValue(r, r % 3);
            }
            root.setRowCount(1_000);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    /// #857: Rust's Arrow import gives a nullable array without a null an all-valid validity, which
    /// it writes no child for, at every level, and an all-null one an all-invalid validity, a
    /// `vortex.constant` child at any length (a 4-row bitmap would stay one, #856). Here a nullable list of nullable structs, the lists all
    /// valid and their 4 struct elements all null.
    @Test
    void anAllValidListOfAllNullStructsWritesTheValidityVortexJniWrites(@TempDir Path tmp) throws IOException {
        // Given: [[null], [null, null], [null]] of nullable structs
        Field element = new Field("item", FieldType.nullable(ArrowType.Struct.INSTANCE),
                List.of(Field.nullable("a", new ArrowType.Int(32, true))));
        Schema schema = new Schema(List.of(new Field("l", FieldType.nullable(ArrowType.List.INSTANCE),
                List.of(element))));
        int[] sizes = {1, 2, 1};
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            ListVector list = (ListVector) root.getVector("l");
            StructVector structs = (StructVector) list.getDataVector();
            IntVector field = (IntVector) structs.getChild("a");
            int at = 0;
            for (int i = 0; i < sizes.length; i++) {
                list.startNewValue(i);
                for (int k = 0; k < sizes[i]; k++) {
                    field.setNull(at);
                    structs.setNull(at++);
                }
                list.endValue(i, sizes[i]);
            }
            structs.setValueCount(at);
            field.setValueCount(at);
            root.setRowCount(sizes.length);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    /// #856: a short chunk cut from a column with nulls elsewhere keeps its bitmap even when its rows
    /// are all valid: Rust's slice of a `Validity::Array` stays a bitmap, and a constant of it is no
    /// smaller than 16 rows of bits. 2 blocks of lists of 40 ints reach 1 MB each, so the last 10
    /// rows are a chunk of their own. An all-null such tail is a known ceiling (a constant here, a
    /// bitmap in Rust; MaskedEncodingEncoder.encodeValidity), as vortex-java cannot tell it from an
    /// all-null batch without carrying the batch's validity kind.
    @Test
    void aShortAllValidTailOfAColumnWithNullsKeepsItsBitmapAsVortexJniKeepsIt(@TempDir Path tmp)
            throws IOException {
        // Given
        int rows = 2 * 8192 + 10;
        Schema schema = new Schema(List.of(new Field("l", FieldType.nullable(ArrowType.List.INSTANCE),
                List.of(Field.nullable("item", new ArrowType.Int(32, true))))));
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            ListVector list = (ListVector) root.getVector("l");
            IntVector elements = (IntVector) list.getDataVector();
            int element = 0;
            for (int i = 0; i < rows; i++) {
                boolean isNull = i < 2 * 8192 && i % 3 == 0;
                if (isNull) {
                    list.setNull(i);
                    continue;
                }
                list.startNewValue(i);
                for (int k = 0; k < 40; k++) {
                    elements.setSafe(element++, i + k);
                }
                list.endValue(i, 40);
            }
            root.setRowCount(rows);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    /// #856: the same short all-valid tail for a leaf, its valid rows one value: Rust's
    /// compress_constant gives a bare constant when the mask is all true. An i64 column reaches 1 MB
    /// in 16 blocks and a text one of 120-byte rows in one; the last 10 rows are a chunk of their own.
    @ParameterizedTest
    @ValueSource(strings = {"i64", "utf8"})
    void aShortAllValidConstantTailOfALeafWithNullsIsABareConstantAsVortexJniWritesIt(String type, @TempDir Path tmp)
            throws IOException {
        // Given
        boolean text = type.equals("utf8");
        int head = text ? 2 * 8192 : 32 * 8192;
        int rows = head + 10;
        Field field = Field.nullable("v", text ? ArrowType.Utf8.INSTANCE : new ArrowType.Int(64, true));
        try (VectorSchemaRoot root = VectorSchemaRoot.create(new Schema(List.of(field)), ALLOCATOR)) {
            root.allocateNew();
            for (int i = 0; i < rows; i++) {
                boolean isNull = i < head && i % 3 == 0;
                if (text) {
                    VarCharVector v = (VarCharVector) root.getVector("v");
                    if (isNull) {
                        v.setNull(i);
                    } else {
                        String s = i < head ? "row " + i + " " + "x".repeat(110) : "the tail";
                        v.setSafe(i, s.getBytes(StandardCharsets.UTF_8));
                    }
                } else {
                    BigIntVector v = (BigIntVector) root.getVector("v");
                    if (isNull) {
                        v.setNull(i);
                    } else {
                        v.setSafe(i, i < head ? i * 7919L : 42L);
                    }
                }
            }
            root.setRowCount(rows);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }

    /// #857: a nullable field without a null under a struct with nulls has no validity child, at
    /// any length: Rust zips it with the non-null default where the struct hides it
    /// (`normalize_field`), and an all-valid zip stays all valid. 10 rows, below the 17 from which
    /// an all-valid bitmap would be dropped anyway.
    @Test
    void aNullFreeFieldUnderAStructWithNullsWritesNoValidityAsVortexJni(@TempDir Path tmp) throws IOException {
        // Given
        Schema schema = new Schema(List.of(new Field("s", FieldType.nullable(ArrowType.Struct.INSTANCE),
                List.of(Field.nullable("a", new ArrowType.Int(32, true))))));
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            root.allocateNew();
            StructVector struct = (StructVector) root.getVector("s");
            IntVector field = (IntVector) struct.getChild("a");
            for (int i = 0; i < 10; i++) {
                field.setSafe(i, i * 3);
                if (i % 4 == 0) {
                    struct.setNull(i);
                } else {
                    struct.setIndexDefined(i);
                }
            }
            root.setRowCount(10);

            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, List.of(root), WriteOptions.defaults());

            // Then
            WriteParityOracle.assertSameWrite(result);
        }
    }
}
