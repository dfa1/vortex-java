package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedBoolArray;
import io.github.dfa1.vortex.reader.array.MaterializedIntArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;
import io.github.dfa1.vortex.reader.array.VariantArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The unshredding of a shredded variant for the Arrow export (#843), on in-memory arrays. The
/// byte-for-byte agreement with vortex-jni is `ArrowExportShreddedVariantInteropIntegrationTest`'s;
/// these pin the encodings arrow-rs picks and the malformed inputs a crafted file can hold.
class VariantUnshredderTest {

    /// Variant metadata with an empty dictionary.
    private static final byte[] EMPTY_METADATA = {0x11, 0x00, 0x00};
    /// Variant metadata with the one key `f`.
    private static final byte[] F_METADATA = {0x11, 0x01, 0x00, 0x01, 'f'};
    private static final DType.Struct STORAGE = DType.structBuilder()
            .field(ColumnName.of("metadata"), DTypes.BINARY)
            .field(ColumnName.of("value"), DTypes.BINARY.asNullable())
            .build();

    private Arena arena;

    @BeforeEach
    void setUp() {
        arena = Arena.ofConfined();
    }

    @AfterEach
    void tearDown() {
        arena.close();
    }

    @Test
    void aTypedIntegerBecomesAnInt32AndAMissingRowVariantNull() {
        // Given: row 0 typed 7, row 1 neither typed nor residual
        Array typed = new MaskedArray(new MaterializedIntArray(DTypes.I32, 2, ints(7, 0)), bits(true, false));
        VariantArray variant = variant(2, residuals(null, null), typed);

        // When
        VarBinArray result = values(variant, 2);

        // Then: header 5 << 2, little-endian 7; then Variant::Null
        assertThat(result.getBytes(0)).containsExactly(0x14, 7, 0, 0, 0);
        assertThat(result.getBytes(1)).containsExactly(0x00);
    }

    @Test
    void aRowsResidualIsCopiedAsItIs() {
        // Given: a residual object with two-byte offsets, which only a field's or element's value
        // would rebuild
        byte[] object = {0x06, 0x00, 0x00, 0x00};
        Array typed = new MaskedArray(new MaterializedIntArray(DTypes.I32, 1, ints(0)), bits(false));
        VariantArray variant = variant(1, residuals(object), typed);

        // When
        VarBinArray result = values(variant, 1);

        // Then
        assertThat(result.getBytes(0)).containsExactly(object);
    }

    @Test
    void rejectsARowWithBothATypedAndAResidualValue() {
        // Given: an int typed value and a residual for the same row, which only an object allows
        Array typed = new MaterializedIntArray(DTypes.I32, 1, ints(1));
        VariantArray variant = variant(1, residuals(new byte[]{0x00}), typed);

        // When / Then
        assertThatThrownBy(() -> values(variant, 1))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("both value and typed_value");
    }

    @Test
    void rejectsATypedValueArrowRsDoesNotUnshred() {
        // Given: an unsigned typed value, which arrow-rs's unshred_variant refuses too
        Array typed = new MaterializedIntArray(DTypes.U32, 1, ints(1));
        VariantArray variant = variant(1, residuals((byte[]) null), typed);

        // When / Then
        assertThatThrownBy(() -> values(variant, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("typed value is");
    }

    @Test
    void rejectsTruncatedMetadata() {
        // Given: metadata announcing three keys and holding none
        Array typed = new MaterializedIntArray(DTypes.I32, 1, ints(1));
        Array metadata = new VarBinOffsetArray(DTypes.BINARY, 1, MemorySegment.ofArray(new byte[]{0x11, 0x03}),
                ints(0, 2), PType.I32);
        StructArray storage = new StructArray(STORAGE, 1, List.of(metadata, residuals((byte[]) null)));
        VariantArray variant = new VariantArray(DTypes.VARIANT, 1, storage, typed);

        // When / Then
        assertThatThrownBy(() -> VariantUnshredder.unshred(variant, storage, null, 1, arena))
                .isInstanceOf(VortexException.class);
    }

    static Stream<Arguments> malformedRowValues() {
        return Stream.of(
                Arguments.of("empty", new byte[0]),
                Arguments.of("long string past 2 GiB", new byte[]{0x40, 0, 0, 0, (byte) 0x80}),
                Arguments.of("short string claiming 10 bytes", new byte[]{0x29, 'a', 'b'}),
                Arguments.of("large array of 2^31 - 1 elements", new byte[]{0x13, -1, -1, -1, 0x7F}),
                Arguments.of("large object of 2^32 - 1 fields", new byte[]{0x42, -1, -1, -1, -1}),
                Arguments.of("unknown primitive type", new byte[]{(byte) (30 << 2)}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedRowValues")
    void rejectsAMalformedRowValue(String name, byte[] value) {
        // Given: a row whose typed value is missing, so its residual is copied after its size is checked
        Array typed = new MaskedArray(new MaterializedIntArray(DTypes.I32, 1, ints(0)), bits(false));
        VariantArray variant = variant(1, residuals(value), typed);

        // When / Then
        assertThatThrownBy(() -> values(variant, 1)).isInstanceOf(VortexException.class);
    }

    static Stream<Arguments> malformedFieldValues() {
        byte[] deep = {0x00};
        for (int level = 0; level < 200; level++) {
            // a one-element array with four-byte offsets around the level below
            byte[] wrapped = new byte[deep.length + 10];
            wrapped[0] = 0x0F;
            wrapped[1] = 0x01;
            wrapped[6] = (byte) deep.length;
            wrapped[7] = (byte) (deep.length >>> 8);
            System.arraycopy(deep, 0, wrapped, 10, deep.length);
            deep = wrapped;
        }
        return Stream.of(
                Arguments.of("nested 200 levels deep", deep),
                Arguments.of("array element past its array", new byte[]{0x03, 0x01, 0x00, 0x40, 0x00}),
                Arguments.of("object field id past the dictionary", new byte[]{0x02, 0x01, 0x09, 0x00, 0x01, 0x00}),
                Arguments.of("object field running past it", new byte[]{0x02, 0x01, 0x00, 0x00, 0x02, 0x29, 'a'}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedFieldValues")
    void rejectsAMalformedFieldValue(String name, byte[] value) {
        // Given: an object field `f` falling back to its residual, which arrow-rs rebuilds
        VariantArray field = new VariantArray(DTypes.VARIANT, 1,
                new StructArray(STORAGE, 1, List.of(metadata(1, F_METADATA), residuals(value))), null);
        DType.Struct objectType = DType.structBuilder().field(ColumnName.of("f"), DTypes.VARIANT).build();
        Array typed = new StructArray(objectType, 1, List.of(field));
        VariantArray variant = new VariantArray(DTypes.VARIANT, 1,
                new StructArray(STORAGE, 1, List.of(metadata(1, F_METADATA), residuals((byte[]) null))), typed);

        // When / Then
        assertThatThrownBy(() -> values(variant, 1)).isInstanceOf(VortexException.class);
    }

    static Stream<Arguments> malformedMetadata() {
        return Stream.of(
                Arguments.of("2^31 - 1 keys", new byte[]{(byte) 0xC1, -1, -1, -1, 0x7F}),
                Arguments.of("2^32 - 1 keys", new byte[]{(byte) 0xC1, -1, -1, -1, -1}),
                Arguments.of("version 2", new byte[]{0x12, 0x00, 0x00}),
                Arguments.of("a key that is not UTF-8", new byte[]{0x01, 0x01, 0x00, 0x01, (byte) 0xFF}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedMetadata")
    void rejectsMalformedMetadata(String name, byte[] bytes) {
        // Given
        Array typed = new MaterializedIntArray(DTypes.I32, 1, ints(1));
        StructArray storage = new StructArray(STORAGE, 1, List.of(metadata(1, bytes), residuals((byte[]) null)));
        VariantArray variant = new VariantArray(DTypes.VARIANT, 1, storage, typed);

        // When / Then
        assertThatThrownBy(() -> VariantUnshredder.unshred(variant, storage, null, 1, arena))
                .isInstanceOf(VortexException.class);
    }

    @Test
    void aFieldsResidualIsRebuiltWithTheSmallestOffsets() {
        // Given: field `f` holds the residual {"f": int8 5} with two-byte offsets
        byte[] residual = {0x06, 0x01, 0x00, 0x00, 0x00, 0x02, 0x00, 0x0c, 0x05};
        VariantArray field = new VariantArray(DTypes.VARIANT, 1,
                new StructArray(STORAGE, 1, List.of(metadata(1, F_METADATA), residuals(residual))), null);
        DType.Struct objectType = DType.structBuilder().field(ColumnName.of("f"), DTypes.VARIANT).build();
        VariantArray variant = new VariantArray(DTypes.VARIANT, 1,
                new StructArray(STORAGE, 1, List.of(metadata(1, F_METADATA), residuals((byte[]) null))),
                new StructArray(objectType, 1, List.of(field)));

        // When
        VarBinArray result = values(variant, 1);

        // Then: {"f": {"f": int8 5}}, both objects with one-byte offsets
        assertThat(result.getBytes(0)).containsExactly(0x02, 0x01, 0x00, 0x00, 0x07,
                0x02, 0x01, 0x00, 0x00, 0x02, 0x0c, 0x05);
    }

    private Array metadata(int n, byte[] bytes) {
        MemorySegment all = arena.allocate(Math.max(1, (long) bytes.length * n));
        int[] offsets = new int[n + 1];
        for (int i = 0; i < n; i++) {
            MemorySegment.copy(MemorySegment.ofArray(bytes), 0, all, (long) i * bytes.length, bytes.length);
            offsets[i + 1] = (i + 1) * bytes.length;
        }
        return new VarBinOffsetArray(DTypes.BINARY, n, all, ints(offsets), PType.I32);
    }

    private VarBinArray values(VariantArray variant, int n) {
        StructArray storage = (StructArray) variant.coreStorage();
        return (VarBinArray) VariantUnshredder.unshred(variant, storage, null, n, arena).field(1);
    }

    private VariantArray variant(int n, Array residuals, Array typed) {
        MemorySegment metadataBytes = arena.allocate((long) EMPTY_METADATA.length * n);
        int[] offsets = new int[n + 1];
        for (int i = 0; i < n; i++) {
            MemorySegment.copy(MemorySegment.ofArray(EMPTY_METADATA), 0, metadataBytes,
                    (long) i * EMPTY_METADATA.length, EMPTY_METADATA.length);
            offsets[i + 1] = (i + 1) * EMPTY_METADATA.length;
        }
        Array metadata = new VarBinOffsetArray(DTypes.BINARY, n, metadataBytes, ints(offsets), PType.I32);
        StructArray storage = new StructArray(STORAGE, n, List.of(metadata, residuals));
        return new VariantArray(DTypes.VARIANT, n, storage, typed);
    }

    /// The residual `value` column: `null` entries are null rows.
    private Array residuals(byte[]... rows) {
        int total = 0;
        for (byte[] row : rows) {
            total += row == null ? 0 : row.length;
        }
        MemorySegment bytes = arena.allocate(Math.max(1, total));
        int[] offsets = new int[rows.length + 1];
        boolean[] valid = new boolean[rows.length];
        int at = 0;
        for (int i = 0; i < rows.length; i++) {
            if (rows[i] != null) {
                MemorySegment.copy(MemorySegment.ofArray(rows[i]), 0, bytes, at, rows[i].length);
                at += rows[i].length;
                valid[i] = true;
            }
            offsets[i + 1] = at;
        }
        return new MaskedArray(new VarBinOffsetArray(DTypes.BINARY, rows.length, bytes, ints(offsets), PType.I32),
                bits(valid));
    }

    private static MaterializedBoolArray bits(boolean... valid) {
        byte[] out = new byte[(valid.length + 7) / 8];
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                out[i >>> 3] |= (byte) (1 << (i & 7));
            }
        }
        return new MaterializedBoolArray(DTypes.BOOL, valid.length, MemorySegment.ofArray(out));
    }

    private MemorySegment ints(int... values) {
        MemorySegment seg = arena.allocate(values.length * 4L);
        for (int i = 0; i < values.length; i++) {
            seg.set(VortexFormat.LE_INT, i * 4L, values[i]);
        }
        return seg;
    }
}
