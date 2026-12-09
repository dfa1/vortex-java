package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.ListViewData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.Float2Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VariableWidthFieldVector;
import org.apache.arrow.vector.ViewVarCharVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.ListViewVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.RunEndEncodedVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.extension.OpaqueType;
import org.apache.arrow.vector.extension.OpaqueVector;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;

/// Arrow vectors to the writer's column carriers. Every test closes the allocator after it, which
/// throws on a leaked buffer, so a run-end expansion that forgets its scratch vector fails here.
class ColumnImporterTest {

    private BufferAllocator allocator;

    @BeforeEach
    void setUp() {
        allocator = new RootAllocator();
    }

    @AfterEach
    void tearDown() {
        allocator.close();
    }

    @Test
    void validityReadsTheBitmapPastOneByte() {
        // Given 19 rows, a null at rows 0, 8 and 18: the bitmap's first, second and last byte
        try (IntVector vector = new IntVector("x", allocator)) {
            vector.allocateNew(19);
            for (int i = 0; i < 19; i++) {
                if (i != 0 && i != 8 && i != 18) {
                    vector.set(i, i);
                }
            }
            vector.setValueCount(19);

            // When
            boolean[] result = ColumnImporter.validity(vector, 19);

            // Then
            boolean[] expected = new boolean[19];
            Arrays.fill(expected, true);
            expected[0] = false;
            expected[8] = false;
            expected[18] = false;
            assertThat(result).isEqualTo(expected);
        }
    }

    @Test
    void validityOfAVectorWithoutNullsIsAllValid() {
        // Given a vector with no nulls
        try (IntVector vector = new IntVector("x", allocator)) {
            vector.allocateNew(3);
            vector.set(0, 1);
            vector.set(1, 2);
            vector.set(2, 3);
            vector.setValueCount(3);

            // When
            boolean[] result = ColumnImporter.validity(vector, 3);

            // Then
            assertThat(result).containsExactly(true, true, true);
        }
    }

    @Test
    void wrapsANullableColumnWithItsValidity() {
        // Given
        try (IntVector vector = new IntVector("i", allocator)) {
            vector.setSafe(0, 7);
            vector.setNull(1);
            vector.setSafe(2, -3);
            vector.setValueCount(3);

            // When
            Object result = ColumnImporter.carrier(vector, new DType.Primitive(PType.I32, true), 3, null);

            // Then
            NullableData nullable = (NullableData) result;
            assertThat(nullable.validity()).isEqualTo(new boolean[]{true, false, true});
            int[] values = (int[]) nullable.values();
            assertThat(values[0]).isEqualTo(7);
            assertThat(values[2]).isEqualTo(-3);
        }
    }

    @Test
    void fillsTheNullsOfANonNullableColumnWithZero() {
        // Given: Rust's import_leaf zero-fills a non-nullable field's nulls rather than failing
        try (BigIntVector vector = new BigIntVector("l", allocator)) {
            vector.setSafe(0, 5);
            vector.setSafe(1, 99);
            vector.setNull(1);
            vector.setValueCount(2);

            // When
            Object result = ColumnImporter.carrier(vector, DTypes.I64, 2, null);

            // Then
            assertThat(result).isEqualTo(new long[]{5, 0});
        }
    }

    @Test
    void takesAnEmptyVector() {
        // Given
        try (IntVector vector = new IntVector("i", allocator)) {
            vector.setValueCount(0);

            // When
            Object result = ColumnImporter.carrier(vector, DTypes.I32, 0, null);

            // Then
            assertThat(result).isEqualTo(new int[0]);
        }
    }

    @Test
    void keepsAHalfFloatAsItsBits() {
        // Given
        try (Float2Vector vector = new Float2Vector("h", allocator)) {
            vector.setSafe(0, (short) 0x3c00);
            vector.setValueCount(1);

            // When
            Object result = ColumnImporter.carrier(vector, DTypes.F16, 1, null);

            // Then
            assertThat(result).isEqualTo(new short[]{0x3c00});
        }
    }

    @Test
    void readsEveryStringLayoutAlike() {
        // Given: a value past the 12 bytes a view inlines, and a null
        String longer = "a string longer than twelve";
        List<BiFunction<String, BufferAllocator, VariableWidthFieldVector>> layouts = List.of(
                VarCharVector::new, LargeVarCharVector::new, ViewVarCharVector::new);
        for (BiFunction<String, BufferAllocator, VariableWidthFieldVector> layout : layouts) {
            try (VariableWidthFieldVector vector = layout.apply("s", allocator)) {
                vector.setSafe(0, "a".getBytes(StandardCharsets.UTF_8));
                vector.setNull(1);
                vector.setSafe(2, longer.getBytes(StandardCharsets.UTF_8));
                vector.setValueCount(3);

                // When
                Object result = ColumnImporter.carrier(vector, new DType.Utf8(true), 3, null);

                // Then
                byte[][] values = (byte[][]) ((NullableData) result).values();
                assertThat(new String(values[0], StandardCharsets.UTF_8)).isEqualTo("a");
                assertThat(values[1]).isNull();
                assertThat(new String(values[2], StandardCharsets.UTF_8)).isEqualTo(longer);
            }
        }
    }

    @Test
    void readsADecimal() {
        // Given
        try (DecimalVector vector = new DecimalVector("d", allocator, 10, 2)) {
            vector.setSafe(0, new BigDecimal("12.34"));
            vector.setValueCount(1);

            // When
            Object result = ColumnImporter.carrier(vector, new DType.Decimal((byte) 10, (byte) 2, false), 1, null);

            // Then
            assertThat(result).isEqualTo(new BigDecimal[]{new BigDecimal("12.34")});
        }
    }

    @Test
    void readsAUuidAsSixteenBytes() {
        // Given
        UUID uuid = new UUID(0x0102030405060708L, 0x090a0b0c0d0e0f10L);
        try (UuidVector vector = new UuidVector("u", allocator)) {
            vector.setSafe(0, uuid);
            vector.setValueCount(1);
            DType dtype = ArrowImport.dtype(new Field("u", FieldType.notNullable(vector.getField().getType()), null), null);

            // When
            Object result = ColumnImporter.carrier(vector, dtype, 1, null);

            // Then
            FixedSizeListData data = (FixedSizeListData) result;
            assertThat(data.outerLen()).isEqualTo(1);
            assertThat((byte[]) data.elements()).isEqualTo(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16});
        }
    }

    @Test
    void readsAListWithItsOffsets() {
        // Given: [1, 2], [], [3]
        try (ListVector vector = ListVector.empty("l", allocator)) {
            vector.addOrGetVector(FieldType.notNullable(new ArrowType.Int(32, true)));
            IntVector items = (IntVector) vector.getDataVector();
            vector.startNewValue(0);
            items.setSafe(0, 1);
            items.setSafe(1, 2);
            vector.endValue(0, 2);
            vector.startNewValue(1);
            vector.endValue(1, 0);
            vector.startNewValue(2);
            items.setSafe(2, 3);
            vector.endValue(2, 1);
            items.setValueCount(3);
            vector.setValueCount(3);

            // When
            Object result = ColumnImporter.carrier(vector, new DType.List(DTypes.I32, false), 3, null);

            // Then
            ListData list = (ListData) result;
            assertThat(list.offsets()).isEqualTo(new long[]{0, 2, 2, 3});
            assertThat(list.elements()).isEqualTo(new int[]{1, 2, 3});
        }
    }

    @Test
    void readsAMapAsAListViewOfEntries() {
        // Given: {a: 1}, {}
        try (MapVector vector = MapVector.empty("m", allocator, false)) {
            vector.addOrGetVector(FieldType.notNullable(ArrowType.Struct.INSTANCE));
            StructVector entries = (StructVector) vector.getDataVector();
            VarCharVector keys = entries.addOrGet("key", FieldType.notNullable(ArrowType.Utf8.INSTANCE), VarCharVector.class);
            BigIntVector values = entries.addOrGet("value", FieldType.notNullable(new ArrowType.Int(64, true)),
                    BigIntVector.class);
            vector.startNewValue(0);
            keys.setSafe(0, "a".getBytes(StandardCharsets.UTF_8));
            values.setSafe(0, 1);
            entries.setIndexDefined(0);
            vector.endValue(0, 1);
            vector.startNewValue(1);
            vector.endValue(1, 0);
            vector.setValueCount(2);
            DType dtype = new DType.Map(DTypes.UTF8, DTypes.I64, false, false);

            // When
            Object result = ColumnImporter.carrier(vector, dtype, 2, null);

            // Then
            ListViewData view = (ListViewData) result;
            assertThat(view.offsets()).isEqualTo(new int[]{0, 1});
            assertThat(view.sizes()).isEqualTo(new int[]{1, 0});
            StructData kv = (StructData) view.elements();
            assertThat(kv.fieldArrays().get(1)).isEqualTo(new long[]{1});
        }
    }

    @Test
    void expandsARunEndEncodedVector() {
        // Given: runs ending at 2 and 5 over values 10, 20
        Field field = new Field("r", FieldType.notNullable(new ArrowType.RunEndEncoded()), List.of(
                Field.notNullable("run_ends", new ArrowType.Int(32, true)),
                Field.notNullable("values", new ArrowType.Int(64, true))));
        try (RunEndEncodedVector vector = (RunEndEncodedVector) field.createVector(allocator)) {
            vector.allocateNew();
            IntVector ends = (IntVector) vector.getRunEndsVector();
            BigIntVector values = (BigIntVector) vector.getValuesVector();
            ends.setSafe(0, 2);
            ends.setSafe(1, 5);
            ends.setValueCount(2);
            values.setSafe(0, 10);
            values.setSafe(1, 20);
            values.setValueCount(2);
            vector.setValueCount(5);

            // When
            Object result = ColumnImporter.carrier(vector, DTypes.I64, 5, null);

            // Then
            assertThat(result).isEqualTo(new long[]{10, 10, 20, 20, 20});
        }
    }

    @Test
    void keepsTheRowsOfANonNullableStructWithNulls() {
        // Given: Rust's level_validity gives a non-nullable container no validity and keeps its rows
        try (StructVector vector = StructVector.empty("s", allocator)) {
            IntVector x = vector.addOrGet("x", FieldType.notNullable(new ArrowType.Int(32, true)), IntVector.class);
            x.setSafe(0, 4);
            x.setValueCount(1);
            vector.setNull(0);
            vector.setValueCount(1);
            DType dtype = ArrowImport.dtype(new Field("s", FieldType.notNullable(ArrowType.Struct.INSTANCE),
                    List.of(Field.notNullable("x", new ArrowType.Int(32, true)))), null);

            // When
            Object result = ColumnImporter.carrier(vector, dtype, 1, null);

            // Then
            assertThat(((StructData) result).fieldArrays().getFirst()).isEqualTo(new int[]{4});
        }
    }

    @Test
    void keepsAListViewAListView() {
        // Given: views [0, 2) and [1, 3), overlapping, as only a list view can hold them
        try (ListViewVector vector = ListViewVector.empty("l", allocator)) {
            vector.addOrGetVector(FieldType.notNullable(new ArrowType.Int(32, true)));
            vector.allocateNew();
            IntVector items = (IntVector) vector.getDataVector();
            for (int k = 0; k < 3; k++) {
                items.setSafe(k, k * 10);
            }
            items.setValueCount(3);
            vector.setOffset(0, 0);
            vector.setSize(0, 2);
            vector.setOffset(1, 1);
            vector.setSize(1, 2);
            vector.setValidity(0, 1);
            vector.setValidity(1, 1);
            vector.setValueCount(2);

            // When
            Object result = ColumnImporter.carrier(vector, new DType.List(DTypes.I32, false), 2, null);

            // Then
            ListViewData view = (ListViewData) result;
            assertThat(view.offsets()).isEqualTo(new int[]{0, 1});
            assertThat(view.sizes()).isEqualTo(new int[]{2, 2});
            assertThat(view.elements()).isEqualTo(new int[]{0, 10, 20});
        }
    }

    @Test
    void unwrapsAnArrowExtensionVectorToItsStorage() {
        // Given: an extension type the import does not know imports as its storage
        OpaqueType type = new OpaqueType(ArrowType.Utf8.INSTANCE, "acme.thing", "acme");
        Field field = Field.nullable("o", type);
        try (VarCharVector storage = new VarCharVector("o", allocator);
             OpaqueVector vector = new OpaqueVector(field, allocator, storage)) {
            storage.setSafe(0, "x".getBytes(StandardCharsets.UTF_8));
            storage.setValueCount(1);
            DType dtype = ArrowImport.dtype(field, null);

            // When
            Object result = ColumnImporter.carrier(vector, dtype, 1, null);

            // Then
            assertThat(dtype).isEqualTo(new DType.Utf8(true));
            assertThat(((byte[][]) ((NullableData) result).values())[0]).isEqualTo("x".getBytes(StandardCharsets.UTF_8));
        }
    }
}
