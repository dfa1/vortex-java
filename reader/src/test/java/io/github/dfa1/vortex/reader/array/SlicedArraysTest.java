package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.github.dfa1.vortex.core.io.VortexFormat.LE_INT;
import static io.github.dfa1.vortex.core.io.VortexFormat.LE_LONG;
import static org.assertj.core.api.Assertions.assertThat;

/// [SlicedArrays#slice(Array, long, long, DType)] cuts one decoded chunk into the scan windows it spans when columns
/// chunk on different boundaries. A type with no case there made the whole scan throw, which is
/// how every TPC-H compat fixture became unreadable (decimal columns); these pin the cases added
/// for it. The byte-parts decimal form is covered end to end against vortex-jni by
/// `RustWritesJavaReadsIntegrationTest#s3_fullScan_decimalColumnMatchesJni`.
class SlicedArraysTest {

    private static final DType.Decimal DECIMAL = new DType.Decimal((byte) 10, (byte) 2, false);
    private static final DType.List LIST_OF_I64 = new DType.List(DTypes.I64, false);

    @Test
    void bufferBackedDecimal_slicesItsBufferToTheWindow() {
        // Given — unscaled 100, 200, 300, 400 at scale 2
        MemorySegment buf = longs(100, 200, 300, 400);
        var full = new LazyDecimalArray(DECIMAL, 4, buf, 8);

        // When
        var result = (DecimalArray) SlicedArrays.slice(full, 1, 2, DECIMAL);

        // Then
        assertThat(result.length()).isEqualTo(2);
        assertThat(result.getDecimal(0)).isEqualTo(new BigDecimal("2.00"));
        assertThat(result.getDecimal(1)).isEqualTo(new BigDecimal("3.00"));
    }

    @Test
    void intDict_sharesItsPoolAndSlicesItsCodesToAFlatWindow() {
        // Given — a global dict column cached whole: the window must stay a dict (its fold gathers
        // off the pool) whose codes read as a flat segment (the gather's fast path)
        IntArray pool = TestArrays.ints(10, 20, 30);
        var full = DictIntArray.of(DTypes.I32, 5, pool, TestArrays.shorts((short) 2, (short) 0, (short) 1, (short) 1, (short) 0));

        // When
        var result = (DictIntArray) SlicedArrays.slice(full, 1, 3, DTypes.I32);

        // Then
        assertThat(result.values()).isSameAs(pool);
        assertThat(result.codes().segmentIfPresent()).hasValueSatisfying(seg -> assertThat(seg.byteSize()).isEqualTo(6));
        assertThat(result.fold(0, (acc, v) -> acc * 100 + v)).isEqualTo(102020);
    }

    @Test
    void longDict_sharesItsPoolAndSlicesItsCodes() {
        // Given: every primitive dictionary, not only the i32 one, keeps its pool when sliced
        LongArray pool = new MaterializedLongArray(DTypes.I64, 2, longs(7, 9));
        var sut = DictLongArray.of(DTypes.I64, 4, pool, TestArrays.shorts((short) 0, (short) 1, (short) 1, (short) 0));

        // When
        var result = (DictLongArray) SlicedArrays.slice(sut, 1, 2, DTypes.I64);

        // Then
        assertThat(result.values()).isSameAs(pool);
        assertThat(result.getLong(0)).isEqualTo(9);
        assertThat(result.getLong(1)).isEqualTo(9);
    }

    @Test
    void sliceOfASlice_windowsTheUnderlyingArray() {
        // Given: a window of a window reads the array it windows, at the sum of the offsets
        var base = new MaterializedLongArray(DTypes.I64, 5, longs(1, 2, 3, 4, 5));
        var sut = SlicedArrays.slice(base, 1, 4, DTypes.I64);

        // When
        var result = (OffsetLongArray) SlicedArrays.slice(sut, 2, 2, DTypes.I64);

        // Then
        assertThat(result.inner()).isSameAs(base);
        assertThat(result.offset()).isEqualTo(3);
        assertThat(result.getLong(0)).isEqualTo(4);
        assertThat(result.getLong(1)).isEqualTo(5);
    }

    @Test
    void nullableDict_staysAMaskedDictWithItsValidityWindowed() {
        // Given: a nullable dict column; its values slice with their own dtype and stay a dict
        LongArray pool = new MaterializedLongArray(DTypes.I64, 2, longs(7, 9));
        var dict = DictLongArray.of(DTypes.I64, 4, pool, TestArrays.shorts((short) 0, (short) 1, (short) 0, (short) 1));
        var sut = new MaskedArray(dict, TestArrays.bools(true, false, true, true));
        var nullableI64 = new DType.Primitive(PType.I64, true);

        // When
        var result = (MaskedArray) SlicedArrays.slice(sut, 1, 3, nullableI64);

        // Then
        var values = (DictLongArray) result.inner();
        assertThat(values.values()).isSameAs(pool);
        assertThat(values.dtype()).isEqualTo(DTypes.I64);
        assertThat(result.length()).isEqualTo(3);
        assertThat(result.isValid(0)).isFalse();
        assertThat(result.isValid(1)).isTrue();
        assertThat(result.isValid(2)).isTrue();
        assertThat(values.getLong(1)).isEqualTo(7);
        assertThat(values.getLong(2)).isEqualTo(9);
    }

    @Test
    void sliceOfABoolSlice_windowsTheUnderlyingArray() {
        // Given
        BoolArray base = TestArrays.bools(true, false, false, true, true);
        var sut = SlicedArrays.slice(base, 1, 4, DTypes.BOOL);

        // When
        var result = (OffsetBoolArray) SlicedArrays.slice(sut, 2, 2, DTypes.BOOL);

        // Then
        assertThat(result.inner()).isSameAs(base);
        assertThat(result.offset()).isEqualTo(3);
        assertThat(result.getBoolean(0)).isTrue();
        assertThat(result.getBoolean(1)).isTrue();
    }

    @Test
    void sliceOfAStringSlice_windowsTheUnderlyingArray() {
        // Given
        MemorySegment bytes = MemorySegment.ofArray("abcde".getBytes(StandardCharsets.UTF_8));
        VarBinArray base = new VarBinOffsetArray(DTypes.UTF8, 5, bytes, ints(0, 1, 2, 3, 4, 5), PType.I32);
        var sut = SlicedArrays.slice(base, 1, 4, DTypes.UTF8);

        // When
        var result = (VarBinSlicedArray) SlicedArrays.slice(sut, 2, 2, DTypes.UTF8);

        // Then
        assertThat(result.inner()).isSameAs(base);
        assertThat(result.offset()).isEqualTo(3);
        assertThat(result.getString(0)).isEqualTo("d");
        assertThat(result.getString(1)).isEqualTo("e");
    }

    @Test
    void float16_slicesToTheWindowAndMaterializesItsBits() {
        // Given: an F16 column decoded once and cut into windows; it had no case here, so any scan
        // whose columns chunk on different boundaries threw on an F16 column
        MemorySegment buf = MemorySegment.ofArray(new short[]{
                Float.floatToFloat16(1.5f), Float.floatToFloat16(-2f), Float.floatToFloat16(0.25f)});
        var full = new MaterializedFloat16Array(DTypes.F16, 3, buf);

        // When
        var result = (Float16Array) SlicedArrays.slice(full, 1, 2, DTypes.F16);

        // Then
        assertThat(result.length()).isEqualTo(2);
        assertThat(result.getFloat(0)).isEqualTo(-2f);
        assertThat(result.getFloat(1)).isEqualTo(0.25f);
        assertThat(result.materialize(Arena.ofAuto()).toArray(ValueLayout.JAVA_SHORT))
                .containsExactly(Float.floatToFloat16(-2f), Float.floatToFloat16(0.25f));
    }

    @Test
    void extensionOverAStruct_slicesItsStorage() {
        // Given: a geometry column, its dtype the extension and its array the storage struct; the
        // struct case cast the extension dtype to a struct and threw ClassCastException
        DType.Struct storage = new DType.Struct(List.of(ColumnName.of("x")), List.of(DTypes.I64), false);
        var dtype = new DType.Extension(ExtensionId.VORTEX_ST_POINT, storage, OpaqueMetadata.EMPTY, false);
        var full = new StructArray(storage, 4, List.of(new MaterializedLongArray(DTypes.I64, 4, longs(1, 2, 3, 4))), null);

        // When
        var result = (StructArray) SlicedArrays.slice(full, 1, 2, dtype);

        // Then
        assertThat(result.length()).isEqualTo(2);
        assertThat(((LongArray) result.field(0)).getLong(0)).isEqualTo(2);
        assertThat(((LongArray) result.field(0)).getLong(1)).isEqualTo(3);
    }

    @Test
    void variant_slicesItsStorageToTheWindow() {
        // Given: a variant column decoded once and cut into windows had no case here and threw
        DType.Struct storage = new DType.Struct(List.of(ColumnName.of("value")), List.of(DTypes.I64), false);
        var full = new VariantArray(new DType.Variant(false), 4,
                new StructArray(storage, 4, List.of(new MaterializedLongArray(DTypes.I64, 4, longs(1, 2, 3, 4)))), null);

        // When
        var result = (VariantArray) SlicedArrays.slice(full, 1, 2, full.dtype());

        // Then
        LongArray values = (LongArray) ((StructArray) result.coreStorage()).field(0);
        assertThat(result.length()).isEqualTo(2);
        assertThat(values.getLong(0)).isEqualTo(2);
        assertThat(values.getLong(1)).isEqualTo(3);
    }

    @Test
    void constantDecimal_keepsItsValueAtTheWindowLength() {
        // Given
        var full = new LazyConstantDecimalArray(DECIMAL, 10, new BigDecimal("7.50"), 8);

        // When
        var result = (DecimalArray) SlicedArrays.slice(full, 4, 3, DECIMAL);

        // Then
        assertThat(result.length()).isEqualTo(3);
        assertThat(result.getDecimal(2)).isEqualTo(new BigDecimal("7.50"));
    }

    @Test
    void listView_slicesOffsetsAndSizesButSharesElements() {
        // Given — rows [1,2] [3,4] [5,6] as offsets/sizes into one elements array
        ListViewArray full = listView();

        // When — the window covering rows 1..2
        var result = (ListViewArray) SlicedArrays.slice(full, 1, 2, LIST_OF_I64);

        // Then — offsets stay absolute into the unchanged elements, so row 0 of the window is [3,4]
        assertThat(result.length()).isEqualTo(2);
        assertThat(result.elements()).isSameAs(full.elements());
        assertThat(((IntArray) result.offsets()).getInt(0)).isEqualTo(2);
        assertThat(((IntArray) result.offsets()).getInt(1)).isEqualTo(4);
        assertThat(((IntArray) result.sizes()).getInt(0)).isEqualTo(2);
    }

    @Test
    void map_slicesItsEntries() {
        // Given — a map whose physical entries are the list view above
        var mapType = new DType.Map(DTypes.I64, DTypes.I64, false, false);
        var full = new MapArray(mapType, 3, listView());

        // When
        var result = (MapArray) SlicedArrays.slice(full, 1, 2, mapType);

        // Then
        assertThat(result.length()).isEqualTo(2);
        assertThat(result.entries().length()).isEqualTo(2);
        assertThat(((IntArray) ((ListViewArray) result.entries()).offsets()).getInt(0)).isEqualTo(2);
    }

    @Test
    void union_slicesTypeIdsAndEveryVariantToTheWindow() {
        // Given — a sparse union: type ids and both variants row-aligned, rows pick b, a, b, a
        var unionType = new DType.Union(List.of(ColumnName.of("a"), ColumnName.of("b")),
                List.of(DTypes.I64, DTypes.I64), List.of(0, 1), false);
        var u8 = new DType.Primitive(PType.U8, false);
        var full = new UnionArray(unionType, 4,
                new MaterializedByteArray(u8, 4, MemorySegment.ofArray(new byte[]{1, 0, 1, 0})),
                List.of(new MaterializedLongArray(DTypes.I64, 4, longs(10, 11, 12, 13)),
                        new MaterializedLongArray(DTypes.I64, 4, longs(20, 21, 22, 23))));

        // When
        var result = (UnionArray) SlicedArrays.slice(full, 1, 2, unionType);

        // Then — window rows 1..2 are a=11 then b=22
        assertThat(result.length()).isEqualTo(2);
        assertThat(((LongArray) result.variant(result.variantIndex(0))).getLong(0)).isEqualTo(11);
        assertThat(((LongArray) result.variant(result.variantIndex(1))).getLong(1)).isEqualTo(22);
    }

    private static ListViewArray listView() {
        var elements = new MaterializedLongArray(DTypes.I64, 6, longs(1, 2, 3, 4, 5, 6));
        var offsets = new MaterializedIntArray(new DType.Primitive(PType.I32, false), 3, ints(0, 2, 4));
        var sizes = new MaterializedIntArray(new DType.Primitive(PType.I32, false), 3, ints(2, 2, 2));
        return new ListViewArray(LIST_OF_I64, 3, elements, offsets, sizes);
    }

    private static MemorySegment longs(long... values) {
        MemorySegment seg = MemorySegment.ofArray(new long[values.length]);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(LE_LONG, i, values[i]);
        }
        return seg;
    }

    private static MemorySegment ints(int... values) {
        MemorySegment seg = MemorySegment.ofArray(new int[values.length]);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(LE_INT, i, values[i]);
        }
        return seg;
    }
}
