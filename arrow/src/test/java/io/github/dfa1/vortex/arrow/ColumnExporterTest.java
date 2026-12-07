package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.ListViewArray;
import io.github.dfa1.vortex.reader.array.MaterializedIntArray;
import io.github.dfa1.vortex.reader.array.VarBinDictArray;
import io.github.dfa1.vortex.reader.array.VarBinViewArray;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.complex.ListVector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Malformed decoded arrays, as a crafted file can produce them: the export must throw
/// [VortexException] (the reader's security contract), never a raw JDK exception, and must not leak
/// an Arrow buffer on the way out. Every test closes the allocator after it, which throws on a leak.
class ColumnExporterTest {

    // longer than the 12 bytes a view inlines, so it needs an Arrow data buffer that can leak
    private static final byte[] LONG_VALUE = "a string longer than twelve".getBytes(StandardCharsets.UTF_8);

    private BufferAllocator allocator;
    private Arena arena;

    @BeforeEach
    void setUp() {
        allocator = new RootAllocator();
        arena = Arena.ofConfined();
    }

    @AfterEach
    void tearDown() {
        arena.close();
        allocator.close();
    }

    @Test
    void broadcastsAOneValuePrimitiveBufferToEveryRow() {
        // Given: one I32 for five rows, the shape a constant child decodes to and the decoder accepts
        Array array = new MaterializedIntArray(DTypes.I32, 5, ints(7));

        // When
        try (FieldVector result = export(array)) {

            // Then
            IntVector ints = (IntVector) result;
            for (int i = 0; i < 5; i++) {
                assertThat(ints.get(i)).isEqualTo(7);
            }
        }
    }

    @Test
    void rejectsADictionaryCodePastItsValuesWithoutLeaking() {
        // Given: one long value, so the gather already holds a data buffer when code 5 fails
        Array array = dict(new byte[]{0, 5}, PType.U8);

        // When / Then
        assertThatThrownBy(() -> export(array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("dictionary code 5");
    }

    @Test
    void rejectsANegativeDictionaryCodeWithoutLeaking() {
        // Given
        Array array = dict(new byte[]{-1}, PType.I8);

        // When / Then
        assertThatThrownBy(() -> export(array)).isInstanceOf(VortexException.class);
    }

    @Test
    void rejectsViewsShorterThanTheRows() {
        // Given: one 16-byte view for three rows
        Array array = new VarBinViewArray(DTypes.UTF8, 3, view(1, 0, 0), new MemorySegment[0]);

        // When / Then
        assertThatThrownBy(() -> export(array)).isInstanceOf(VortexException.class);
    }

    @Test
    void rejectsAViewIntoAMissingDataBuffer() {
        // Given: a long value in data buffer 3 of 1
        Array array = new VarBinViewArray(DTypes.UTF8, 1, view(LONG_VALUE.length, 3, 0),
                new MemorySegment[]{MemorySegment.ofArray(LONG_VALUE)});

        // When / Then
        assertThatThrownBy(() -> export(array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("data buffer 3");
    }

    @Test
    void rejectsAViewPastTheEndOfItsDataBuffer() {
        // Given: the value starts 10 bytes into a buffer that holds exactly the value
        Array array = new VarBinViewArray(DTypes.UTF8, 1, view(LONG_VALUE.length, 0, 10),
                new MemorySegment[]{MemorySegment.ofArray(LONG_VALUE)});

        // When / Then
        assertThatThrownBy(() -> export(array)).isInstanceOf(VortexException.class);
    }

    @Test
    void rejectsDecreasingListOffsets() {
        // Given: row 1 would end before it starts
        Array array = list(ints(0, 3, 2), ints(1, 2, 3));

        // When / Then
        assertThatThrownBy(() -> export(array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("decrease");
    }

    @Test
    void rejectsListOffsetsPastTheElements() {
        // Given: the last row ends at element 9 of 3
        Array array = list(ints(0, 2, 9), ints(1, 2, 3));

        // When / Then
        assertThatThrownBy(() -> export(array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("past the 3 elements");
    }

    @Test
    void gathersAListViewWithGapsBetweenItsRows() {
        // Given: a filtered list column keeps rows [0,2), [3,4) and [6,6) of seven elements: the
        // gaps are the rows the filter dropped, which an Arrow list's offsets cannot skip
        Array array = listView(ints(0, 3, 6), ints(2, 1, 0), ints(10, 11, 12, 13, 14, 15, 16));

        // When
        try (ListVector result = (ListVector) export(array)) {

            // Then
            assertThat(result.getObject(0)).isEqualTo(List.of(10, 11));
            assertThat(result.getObject(1)).isEqualTo(List.of(13));
            assertThat(result.getObject(2)).isEmpty();
            assertThat(result.getDataVector().getValueCount()).isEqualTo(3);
        }
    }

    @Test
    void rejectsAListViewWhoseRowsOverlap() {
        // Given: row 1 starts inside row 0, which a packed Arrow list can only express by copying
        Array array = listView(ints(0, 1), ints(2, 2), ints(1, 2, 3));

        // When / Then
        assertThatThrownBy(() -> export(array))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlap");
    }

    @Test
    void gathersAListViewWhoseEmptyRowSitsAnywhere() {
        // Given: row 1 is empty at offset 0, before row 0's end; it selects no element, so it
        // orders nothing, as a Rust-written list view can store an empty or null row
        Array array = listView(ints(2, 0, 5), ints(2, 0, 1), ints(10, 11, 12, 13, 14, 15));

        // When
        try (ListVector result = (ListVector) export(array)) {

            // Then
            assertThat(result.getObject(0)).isEqualTo(List.of(12, 13));
            assertThat(result.getObject(1)).isEqualTo(List.of());
            assertThat(result.getObject(2)).isEqualTo(List.of(15));
        }
    }

    @Test
    void rejectsAListViewRowOutsideItsElements() {
        // Given: row 1 runs past the 3 elements, a malformed file rather than a missing export
        Array array = listView(ints(0, 2), ints(1, 5), ints(1, 2, 3));

        // When / Then
        assertThatThrownBy(() -> export(array))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("outside its 3 elements");
    }

    private Array listView(MemorySegment offsets, MemorySegment sizes, MemorySegment elements) {
        long rows = offsets.byteSize() / 4;
        return new ListViewArray(new DType.List(DTypes.I32, false), rows,
                new MaterializedIntArray(DTypes.I32, elements.byteSize() / 4, elements),
                new MaterializedIntArray(DTypes.I32, rows, offsets),
                new MaterializedIntArray(DTypes.I32, rows, sizes));
    }

    private Array list(MemorySegment offsets, MemorySegment elements) {
        long rows = offsets.byteSize() / 4 - 1;
        return new ListArray(new DType.List(DTypes.I32, false), rows,
                new MaterializedIntArray(DTypes.I32, elements.byteSize() / 4, elements),
                new MaterializedIntArray(DTypes.I32, rows + 1, offsets));
    }

    private FieldVector export(Array array) {
        return ColumnExporter.export(ArrowExport.field("c", array.dtype()), array, allocator, arena);
    }

    private MemorySegment ints(int... values) {
        MemorySegment seg = arena.allocate(values.length * 4L);
        for (int i = 0; i < values.length; i++) {
            seg.set(VortexFormat.LE_INT, i * 4L, values[i]);
        }
        return seg;
    }

    /// A one-value dictionary of [#LONG_VALUE] with the given codes.
    private VarBinDictArray dict(byte[] codes, PType codesPtype) {
        DType dtype = DTypes.UTF8;
        MemorySegment offsets = ints(0, LONG_VALUE.length);
        return new VarBinDictArray(dtype, codes.length, MemorySegment.ofArray(LONG_VALUE), offsets, PType.I32,
                MemorySegment.ofArray(codes), codesPtype);
    }

    /// One 16-byte view of a long value: length, a zero prefix, buffer index and offset.
    private MemorySegment view(int size, int buffer, int offset) {
        MemorySegment seg = arena.allocate(16);
        seg.set(VortexFormat.LE_INT, 0, size);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(VortexFormat.LE_INT, 8, buffer);
        seg.set(VortexFormat.LE_INT, 12, offset);
        return seg;
    }
}
