package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedBoolArray;
import io.github.dfa1.vortex.reader.array.MaterializedIntArray;
import io.github.dfa1.vortex.reader.array.VarBinDictArray;
import io.github.dfa1.vortex.reader.array.DictIntArray;
import io.github.dfa1.vortex.reader.array.MaterializedDoubleArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;
import io.github.dfa1.vortex.reader.array.VarBinViewArray;
import io.github.dfa1.vortex.reader.array.VarBinSlicedArray;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BaseIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.LargeVarBinaryVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The export to a caller's target field (#842), on in-memory arrays. Every test closes the
/// allocator after it, which throws on a leaked Arrow buffer, so the failure paths are checked for
/// leaks too.
class TargetExporterTest {

    private BufferAllocator allocator;
    private Arena arena;
    private DictionaryProvider.MapDictionaryProvider dictionaries;

    @BeforeEach
    void setUp() {
        allocator = new RootAllocator();
        arena = Arena.ofConfined();
        dictionaries = new DictionaryProvider.MapDictionaryProvider();
    }

    @AfterEach
    void tearDown() {
        dictionaries.close();
        arena.close();
        allocator.close();
    }

    @Test
    void stringsToUtf8RebaseTheOffsetsOfASlice() {
        // Given: rows 1..3 of "xx", "a", "bb", "ccc": offsets start at 2, not 0, as a sliced column's do
        Array array = new VarBinOffsetArray(DTypes.UTF8, 3, bytes("xxabbccc"), ints(2, 3, 5, 8), PType.I32);

        // When
        try (FieldVector result = export(field(ArrowType.Utf8.INSTANCE), DTypes.UTF8, array)) {

            // Then
            assertThat(strings(result)).containsExactly("a", "bb", "ccc");
            assertThat(result).isInstanceOf(VarCharVector.class);
        }
    }

    @Test
    void stringsToLargeUtf8KeepTheirNulls() {
        // Given: the middle row null
        Array strings = new VarBinOffsetArray(DTypes.UTF8, 3, bytes("abc"), ints(0, 1, 2, 3), PType.I32);
        Array array = new MaskedArray(strings, validity(true, false, true));

        // When
        try (FieldVector result = export(field(ArrowType.LargeUtf8.INSTANCE), DTypes.UTF8.asNullable(), array)) {

            // Then
            assertThat(result).isInstanceOf(LargeVarCharVector.class);
            assertThat(strings(result)).containsExactly("a", null, "c");
        }
    }

    @Test
    void aDictionaryOfStringsToLargeBinaryGathersItsValues() {
        // Given: codes 1, 0, 1 into "x", "yy"
        Array array = new VarBinDictArray(DTypes.UTF8, 3, bytes("xyy"), ints(0, 1, 3), PType.I32,
                MemorySegment.ofArray(new byte[]{1, 0, 1}), PType.U8);

        // When
        try (FieldVector result = export(field(ArrowType.LargeBinary.INSTANCE), DTypes.UTF8, array)) {

            // Then
            assertThat(result).isInstanceOf(LargeVarBinaryVector.class);
            assertThat(strings(result)).containsExactly("yy", "x", "yy");
        }
    }

    @Test
    void viewsToUtf8CopyInlineAndLongValues() {
        // Given: Rust's own string form, one inline value and one in a data buffer
        MemorySegment views = arena.allocate(32);
        views.set(VortexFormat.LE_INT, 0, 2);
        MemorySegment.copy(bytes("hi"), 0, views, 4, 2);
        byte[] longValue = "a value longer than twelve".getBytes(StandardCharsets.UTF_8);
        views.set(VortexFormat.LE_INT, 16, longValue.length);
        views.set(VortexFormat.LE_INT, 24, 0);
        views.set(VortexFormat.LE_INT, 28, 0);
        Array array = new VarBinViewArray(DTypes.UTF8, 2, views, new MemorySegment[]{MemorySegment.ofArray(longValue)});

        // When
        try (FieldVector result = export(field(ArrowType.Utf8.INSTANCE), DTypes.UTF8, array)) {

            // Then
            assertThat(strings(result)).containsExactly("hi", "a value longer than twelve");
        }
    }

    @Test
    void rejectsAViewIntoAMissingDataBufferWithoutLeaking() {
        // Given: a 20-byte value in data buffer 5 of none; the allocator check in tearDown catches a leak
        MemorySegment views = arena.allocate(16);
        views.set(VortexFormat.LE_INT, 0, 20);
        views.set(VortexFormat.LE_INT, 8, 5);
        Array array = new VarBinViewArray(DTypes.UTF8, 1, views, new MemorySegment[0]);

        // When / Then
        assertThatThrownBy(() -> export(field(ArrowType.Utf8.INSTANCE), DTypes.UTF8, array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("data buffer 5");
    }

    @Test
    void binaryToUtf8RejectsInvalidUtf8InAValidRow() {
        // Given: 0xFF is never UTF-8
        Array array = new VarBinOffsetArray(DTypes.BINARY, 1, MemorySegment.ofArray(new byte[]{(byte) 0xFF}),
                ints(0, 1), PType.I32);

        // When / Then
        assertThatThrownBy(() -> export(field(ArrowType.Utf8.INSTANCE), DTypes.BINARY, array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("non UTF-8");
    }

    @Test
    void binaryToUtf8IgnoresTheBytesOfANullRow() {
        // Given: invalid UTF-8 only under a null, as Rust's validate_live_values_utf8 skips it
        Array bytes = new VarBinOffsetArray(DTypes.BINARY, 2, MemorySegment.ofArray(new byte[]{(byte) 0xFF, 'a'}),
                ints(0, 1, 2), PType.I32);
        Array array = new MaskedArray(bytes, validity(false, true));

        // When
        try (FieldVector result = export(field(ArrowType.Utf8.INSTANCE), DTypes.BINARY.asNullable(), array)) {

            // Then
            assertThat(strings(result)).containsExactly(null, "a");
        }
    }

    @Test
    void rejectsDecreasingStringOffsets() {
        // Given: row 1 ends before it starts
        Array array = new VarBinOffsetArray(DTypes.UTF8, 2, bytes("abc"), ints(0, 3, 2), PType.I32);

        // When / Then
        assertThatThrownBy(() -> export(field(ArrowType.Utf8.INSTANCE), DTypes.UTF8, array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("decrease");
    }

    @ParameterizedTest
    @ValueSource(strings = {"LargeList", "ListView", "LargeListView"})
    void aListOfStringsToEveryListLayout(String layout) {
        // Given: [["a"], [], ["b", "c"]], its strings to Utf8
        Array elements = new VarBinOffsetArray(DTypes.UTF8, 3, bytes("abc"), ints(0, 1, 2, 3), PType.I32);
        DType.List dtype = new DType.List(DTypes.UTF8, false);
        Array array = new ListArray(dtype, 3, elements, new MaterializedIntArray(DTypes.I32, 4, ints(0, 1, 1, 3)));
        ArrowType type = switch (layout) {
            case "LargeList" -> ArrowType.LargeList.INSTANCE;
            case "ListView" -> ArrowType.ListView.INSTANCE;
            default -> ArrowType.LargeListView.INSTANCE;
        };
        Field target = new Field("c", FieldType.notNullable(type),
                List.of(new Field("item", FieldType.notNullable(ArrowType.Utf8.INSTANCE), null)));

        // When
        try (FieldVector result = export(target, dtype, array)) {

            // Then
            assertThat(result.getField().getType()).isEqualTo(type);
            assertThat(result.getObject(0).toString()).isEqualTo("[\"a\"]");
            assertThat(result.getObject(1).toString()).isEqualTo("[]");
            assertThat(result.getObject(2).toString()).isEqualTo("[\"b\",\"c\"]");
        }
    }

    @Test
    void aDictionaryHandsOverItsCodesAndValues() {
        // Given: codes 1, 0, 1 into "x", "yy", the codes as wide as the Int8 index
        Array array = new VarBinDictArray(DTypes.UTF8, 3, bytes("xyy"), ints(0, 1, 3), PType.I32,
                MemorySegment.ofArray(new byte[]{1, 0, 1}), PType.I8);

        // When
        try (FieldVector result = export(dictionaryField(new ArrowType.Int(8, true)), DTypes.UTF8, array)) {

            // Then: Vortex's codes and values, not a hash of the rows (which would give 0, 1, 0)
            assertThat(indices(result)).containsExactly(1L, 0L, 1L);
            assertThat(strings(dictionaries.lookup(7L).getVector())).containsExactly("x", "yy");
        }
    }

    @Test
    void aSlicedDictionaryHandsOverTheCodesOfItsRows() {
        // Given: rows 1..3 of codes 0, 1, 0, 1 into "x", "yy", as the scan cuts a chunk from a
        // longer dictionary column; missing the slice would hash it (0, 1, 0) or read rows 0..2
        VarBinDictArray dict = new VarBinDictArray(DTypes.UTF8, 4, bytes("xyy"), ints(0, 1, 3), PType.I32,
                MemorySegment.ofArray(new byte[]{0, 1, 0, 1}), PType.U8);
        Array array = new VarBinSlicedArray(DTypes.UTF8, 3, dict, 1);

        // When
        try (FieldVector result = export(dictionaryField(new ArrowType.Int(8, true)), DTypes.UTF8, array)) {

            // Then
            assertThat(indices(result)).containsExactly(1L, 0L, 1L);
            assertThat(strings(dictionaries.lookup(7L).getVector())).containsExactly("x", "yy");
        }
    }

    @Test
    void aSlicedDictionaryToUtf8GathersTheValuesOfItsRows() {
        // Given: rows 1..3 of codes 0, 1, 0, 1 into "x", "yy"
        VarBinDictArray dict = new VarBinDictArray(DTypes.UTF8, 4, bytes("xyy"), ints(0, 1, 3), PType.I32,
                MemorySegment.ofArray(new byte[]{0, 1, 0, 1}), PType.U8);
        Array array = new VarBinSlicedArray(DTypes.UTF8, 3, dict, 1);

        // When
        try (FieldVector result = export(field(ArrowType.Utf8.INSTANCE), DTypes.UTF8, array)) {

            // Then
            assertThat(strings(result)).containsExactly("yy", "x", "yy");
        }
    }

    @Test
    void aDictionaryWithConstantCodesBroadcastsThemAsTheDefaultExportDoes() {
        // Given: three rows of code 1 stored as one code, as a constant codes child decodes
        MaterializedIntArray values = new MaterializedIntArray(DTypes.I32, 2, ints(10, 20));
        Array codes = new MaterializedIntArray(DTypes.U32, 3, ints(1));
        Array array = DictIntArray.of(DTypes.I32, 3, values, codes);
        Field target = new Field("c", new FieldType(true, new ArrowType.Int(32, true),
                new DictionaryEncoding(7L, false, new ArrowType.Int(32, true))), null);

        // When
        try (FieldVector result = export(target, DTypes.I32, array)) {

            // Then
            assertThat(indices(result)).containsExactly(1L, 1L, 1L);
            assertThat(dictionaries.lookup(7L).getVector().getObject(1)).isEqualTo(20);
        }
    }

    @Test
    void hashesEveryNanBitPatternAsItsOwnValue() {
        // Given: two NaNs with different bits, which Double.equals calls equal and Arrow's
        // DictionaryEncoder does not
        MemorySegment doubles = arena.allocate(16);
        doubles.set(VortexFormat.LE_LONG, 0, 0x7ff8000000000000L);
        doubles.set(VortexFormat.LE_LONG, 8, 0x7ff8000000000001L);
        Array array = new MaterializedDoubleArray(DTypes.F64, 2, doubles);
        Field target = new Field("c", new FieldType(true, new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE),
                new DictionaryEncoding(7L, false, new ArrowType.Int(32, true))), null);

        // When
        try (FieldVector result = export(target, DTypes.F64, array)) {

            // Then
            assertThat(indices(result)).containsExactly(0L, 1L);
        }
    }

    @Test
    void rejectsTwoFieldsSharingADictionaryId() {
        // Given: one dictionary per column, so a shared id would overwrite the first column's
        Schema target = new Schema(List.of(dictionaryField(new ArrowType.Int(32, true)),
                new Field("d", dictionaryField(new ArrowType.Int(32, true)).getFieldType(), null)));

        // When / Then
        assertThatThrownBy(() -> ArrowExport.requireDistinctDictionaries(target))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("share dictionary id 7");
    }

    @Test
    void aDictionaryWhoseCodesDoNotFitTheIndexIsHashed() {
        // Given: code 200 of 201 values, past an Int8 index's 127; only two of them are used
        StringBuilder pool = new StringBuilder();
        int[] offsets = new int[202];
        for (int i = 0; i < 201; i++) {
            pool.append((char) ('A' + i % 26));
            offsets[i + 1] = i + 1;
        }
        Array array = new VarBinDictArray(DTypes.UTF8, 2, bytes(pool.toString()), ints(offsets), PType.I32,
                MemorySegment.ofArray(new byte[]{(byte) 200, 0}), PType.U8);

        // When
        try (FieldVector result = export(dictionaryField(new ArrowType.Int(8, true)), DTypes.UTF8, array)) {

            // Then: the two used values, in first-seen order, as Rust's checked cast falls back to
            assertThat(indices(result)).containsExactly(0L, 1L);
            assertThat(strings(dictionaries.lookup(7L).getVector())).containsExactly("S", "A");
        }
    }

    @Test
    void aColumnThatIsNoDictionaryIsHashedKeepingItsNulls() {
        // Given: "b", null, "a", "b"
        Array strings = new VarBinOffsetArray(DTypes.UTF8, 4, bytes("bxab"), ints(0, 1, 2, 3, 4), PType.I32);
        Array array = new MaskedArray(strings, validity(true, false, true, true));

        // When
        try (FieldVector result = export(dictionaryField(new ArrowType.Int(32, true)), DTypes.UTF8.asNullable(),
                array)) {

            // Then
            assertThat(indices(result)).containsExactly(0L, null, 1L, 0L);
            assertThat(strings(dictionaries.lookup(7L).getVector())).containsExactly("b", "a");
        }
    }

    @Test
    void aNewDictionaryReplacesAndClosesTheOneBefore() {
        // Given: a first batch's dictionary under the same id
        Array first = new VarBinOffsetArray(DTypes.UTF8, 1, bytes("a"), ints(0, 1), PType.I32);
        Array second = new VarBinOffsetArray(DTypes.UTF8, 1, bytes("b"), ints(0, 1), PType.I32);
        export(dictionaryField(new ArrowType.Int(32, true)), DTypes.UTF8, first).close();
        Dictionary before = dictionaries.lookup(7L);

        // When
        try (FieldVector result = export(dictionaryField(new ArrowType.Int(32, true)), DTypes.UTF8, second)) {

            // Then: the allocator's leak check in tearDown proves the first is closed
            assertThat(indices(result)).containsExactly(0L);
            assertThat(dictionaries.lookup(7L)).isNotSameAs(before);
            assertThat(strings(dictionaries.lookup(7L).getVector())).containsExactly("b");
            assertThat(before.getVector().getValueCount()).isZero();
        }
    }

    @Test
    void rejectsAPrimitiveCast() {
        // Given: an I32 column to Int64, a cast Rust exports and vortex-java does not yet
        Array array = new MaterializedIntArray(DTypes.I32, 1, ints(1));

        // When / Then
        assertThatThrownBy(() -> export(field(new ArrowType.Int(64, true)), DTypes.I32, array))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no Arrow export of");
    }

    @Test
    void rejectsATypeThatDoesNotDescribeTheColumn() {
        // Given: strings to Int32
        Array array = new VarBinOffsetArray(DTypes.UTF8, 1, bytes("a"), ints(0, 1), PType.I32);

        // When / Then
        assertThatThrownBy(() -> export(field(new ArrowType.Int(32, true)), DTypes.UTF8, array))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsADictionaryBelowTheTopLevel() {
        // Given: a list whose elements ask for a dictionary
        DType.List dtype = new DType.List(DTypes.UTF8, false);
        Field target = new Field("c", FieldType.notNullable(ArrowType.List.INSTANCE),
                List.of(dictionaryField(new ArrowType.Int(32, true))));
        Array elements = new VarBinOffsetArray(DTypes.UTF8, 1, bytes("a"), ints(0, 1), PType.I32);
        Array array = new ListArray(dtype, 1, elements, new MaterializedIntArray(DTypes.I32, 2, ints(0, 1)));

        // When / Then
        assertThatThrownBy(() -> export(target, dtype, array))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("below the top level");
    }

    private FieldVector export(Field target, DType dtype, Array array) {
        return TargetExporter.export(target, dtype, array, allocator, arena, dictionaries);
    }

    private static Field field(ArrowType type) {
        return new Field("c", FieldType.nullable(type), null);
    }

    private static Field dictionaryField(ArrowType.Int index) {
        return new Field("c", new FieldType(true, ArrowType.Utf8.INSTANCE, new DictionaryEncoding(7L, false, index)),
                null);
    }

    private static List<String> strings(FieldVector vector) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < vector.getValueCount(); i++) {
            Object value = vector.getObject(i);
            if (value instanceof byte[] b) {
                out.add(new String(b, StandardCharsets.UTF_8));
            } else {
                out.add(value == null ? null : value.toString());
            }
        }
        return out;
    }

    private static List<Long> indices(FieldVector vector) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < vector.getValueCount(); i++) {
            out.add(vector.isNull(i) ? null : ((BaseIntVector) vector).getValueAsLong(i));
        }
        return out;
    }

    private BoolArray validity(boolean... valid) {
        byte[] bits = new byte[(valid.length + 7) / 8];
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                bits[i >>> 3] |= (byte) (1 << (i & 7));
            }
        }
        return new MaterializedBoolArray(DTypes.BOOL, valid.length, MemorySegment.ofArray(bits));
    }

    private MemorySegment bytes(String s) {
        return MemorySegment.ofArray(s.getBytes(StandardCharsets.UTF_8));
    }

    private MemorySegment ints(int... values) {
        MemorySegment seg = arena.allocate(values.length * 4L);
        for (int i = 0; i < values.length; i++) {
            seg.set(VortexFormat.LE_INT, i * 4L, values[i]);
        }
        return seg;
    }
}
