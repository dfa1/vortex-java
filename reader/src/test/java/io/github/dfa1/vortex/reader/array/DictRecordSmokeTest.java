package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DictRecordSmokeTest {

    private static final DType I64 = DTypes.I64;
    private static final DType I32 = DTypes.I32;
    private static final DType F64 = DTypes.F64;
    private static final DType F32 = DTypes.F32;
    private static final DType F16 = DTypes.F16;
    private static final DType U8 = DTypes.U8;
    private static final DType U16 = DTypes.U16;
    private static final DType U32 = DTypes.U32;
    private static final DType U64 = DTypes.U64;

    @Nested
    class Validation {

        @Test
        void wrongCodesTypeRejected() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a values pool but codes typed as DoubleArray (a bug — codes must be narrow int)
                LongArray values = longArray(arena, 10L, 20L);
                DoubleArray badCodes = doubleArray(arena, 0.0, 1.0);

                // When/Then
                assertThatThrownBy(() -> DictLongArray.of(I64, 2, values, badCodes))
                        .isInstanceOf(VortexException.class)
                        .hasMessageContaining("codes");
            }
        }

        @Test
        void emptyAccepted() {
            // Given an empty codes ByteArray and an empty values pool.
            // We accept length == 0 — empty dict is a valid arrangement (no rows).
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena);
                ByteArray codes = byteArray(arena);

                DictLongArray sut = DictLongArray.of(I64, 0, values, codes);

                assertThat(sut.length()).isZero();
            }
        }

        @Test
        void lengthMismatchRejected() {
            // Given codes length 3 but caller claims length 5 — that would index past
            // the codes buffer and is a bug, so we fail fast at construction.
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 10L, 20L);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 0);

                assertThatThrownBy(() -> DictLongArray.of(I64, 5, values, codes))
                        .isInstanceOf(VortexException.class)
                        .hasMessageContaining("length");
            }
        }
    }

    @Nested
    class DictLong {

        @Test
        void u8CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a 3-value pool and U8 codes selecting them out of order
                LongArray values = longArray(arena, 100L, 200L, 300L);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 2, (byte) 1, (byte) 2);
                DictLongArray sut = DictLongArray.of(I64, 4, values, codes);

                // When/Then
                assertThat(sut.getLong(0)).isEqualTo(100L);
                assertThat(sut.getLong(1)).isEqualTo(300L);
                assertThat(sut.getLong(2)).isEqualTo(200L);
                assertThat(sut.getLong(3)).isEqualTo(300L);
            }
        }

        @Test
        void u16CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 7L, 8L, 9L);
                // ShortArray with U16 dtype — unsigned widening means code 0..N-1 reads cleanly.
                ShortArray codes = shortArray(arena, U16, (short) 2, (short) 1, (short) 0);
                DictLongArray sut = DictLongArray.of(I64, 3, values, codes);

                assertThat(sut.getLong(0)).isEqualTo(9L);
                assertThat(sut.getLong(1)).isEqualTo(8L);
                assertThat(sut.getLong(2)).isEqualTo(7L);
            }
        }

        @Test
        void u32CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 11L, 22L);
                IntArray codes = intArray(arena, U32, 1, 0, 1);
                DictLongArray sut = DictLongArray.of(I64, 3, values, codes);

                assertThat(sut.getLong(0)).isEqualTo(22L);
                assertThat(sut.getLong(2)).isEqualTo(22L);
            }
        }

        @Test
        void u64CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 5L, 6L);
                LongArray codes = longArray(arena, U64, 1L, 0L);
                DictLongArray sut = DictLongArray.of(I64, 2, values, codes);

                assertThat(sut.getLong(0)).isEqualTo(6L);
                assertThat(sut.getLong(1)).isEqualTo(5L);
            }
        }

        @Test
        void forEachLongMaterializesInOrder() {
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 100L, 200L);
                ByteArray codes = byteArray(arena, (byte) 1, (byte) 0, (byte) 1);
                DictLongArray sut = DictLongArray.of(I64, 3, values, codes);

                var seen = new ArrayList<Long>();
                sut.forEachLong(seen::add);

                assertThat(seen).containsExactly(200L, 100L, 200L);
            }
        }

        @Test
        void foldSumsThroughCodes() {
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 1L, 2L);
                // codes = [0, 1, 1, 0] -> values = [1, 2, 2, 1] -> sum 6
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 1, (byte) 0);
                DictLongArray sut = DictLongArray.of(I64, 4, values, codes);

                long total = sut.fold(0L, Long::sum);

                assertThat(total).isEqualTo(6L);
            }
        }

        @Test
        void allCodeTypes_getForEachFoldMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                // Given — same selection [2,0,1] expressed as U8/U16/U32/U64 codes
                LongArray values = longArray(arena, 100L, 200L, 300L);
                long[] expected = {300L, 100L, 200L};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictLongArray sut = DictLongArray.of(I64, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    // getter
                    for (int i = 0; i < 3; i++) {
                        assertThat(sut.getLong(i)).as(label).isEqualTo(expected[i]);
                    }
                    // forEach
                    var seen = new ArrayList<Long>();
                    sut.forEachLong(seen::add);
                    assertThat(seen).as(label).containsExactly(300L, 100L, 200L);
                    // fold
                    assertThat(sut.fold(0L, Long::sum)).as(label).isEqualTo(600L);
                    // materialize
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.getAtIndex(VortexFormat.LE_LONG, i)).as(label).isEqualTo(expected[i]);
                    }
                }
            }
        }

        @Test
        void bulkOps_invalidCodesType_throw() {
            // Given — a record built directly (bypassing of()) with a non-int codes array
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 1L);
                DictLongArray sut = new DictLongArray(I64, 1, values, floatArray(arena, 0f));

                // When / Then — every bulk path hits the defensive default arm
                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class).hasMessageContaining("invalid codes");
                assertThatThrownBy(() -> sut.forEachLong(v -> { }))
                        .isInstanceOf(VortexException.class);
                assertThatThrownBy(() -> sut.fold(0L, Long::sum))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class DictInt {

        @Test
        void u8CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                IntArray values = intArray(arena, I32, 10, 20, 30);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 2);
                DictIntArray sut = DictIntArray.of(I32, 2, values, codes);

                assertThat(sut.getInt(0)).isEqualTo(10);
                assertThat(sut.getInt(1)).isEqualTo(30);
            }
        }

        @Test
        void forEachIntMaterializesInOrder() {
            try (Arena arena = Arena.ofConfined()) {
                IntArray values = intArray(arena, I32, 10, 20);
                ByteArray codes = byteArray(arena, (byte) 1, (byte) 0, (byte) 1);
                DictIntArray sut = DictIntArray.of(I32, 3, values, codes);

                var seen = new ArrayList<Integer>();
                sut.forEachInt(seen::add);

                assertThat(seen).containsExactly(20, 10, 20);
            }
        }

        @Test
        void foldThroughCodes() {
            try (Arena arena = Arena.ofConfined()) {
                IntArray values = intArray(arena, I32, 1, 5);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 1);
                DictIntArray sut = DictIntArray.of(I32, 3, values, codes);

                int total = sut.fold(0, Integer::sum);

                assertThat(total).isEqualTo(11);
            }
        }

        @Test
        void allCodeTypes_getForEachFoldMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                IntArray values = intArray(arena, I32, 100, 200, 300);
                int[] expected = {300, 100, 200};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictIntArray sut = DictIntArray.of(I32, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    for (int i = 0; i < 3; i++) {
                        assertThat(sut.getInt(i)).as(label).isEqualTo(expected[i]);
                    }
                    var seen = new ArrayList<Integer>();
                    sut.forEachInt(seen::add);
                    assertThat(seen).as(label).containsExactly(300, 100, 200);
                    assertThat(sut.fold(0, Integer::sum)).as(label).isEqualTo(600);
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.getAtIndex(VortexFormat.LE_INT, i)).as(label).isEqualTo(expected[i]);
                    }
                }
            }
        }

        @Test
        void bulkOps_invalidCodesType_throw() {
            try (Arena arena = Arena.ofConfined()) {
                IntArray values = intArray(arena, I32, 1);
                DictIntArray sut = new DictIntArray(I32, 1, values, floatArray(arena, 0f));

                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class).hasMessageContaining("invalid codes");
                assertThatThrownBy(() -> sut.forEachInt(v -> { }))
                        .isInstanceOf(VortexException.class);
                assertThatThrownBy(() -> sut.fold(0, Integer::sum))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class DictDouble {

        @Test
        void u8CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                DoubleArray values = doubleArray(arena, 1.5, 2.5, 3.5);
                ByteArray codes = byteArray(arena, (byte) 2, (byte) 0);
                DictDoubleArray sut = DictDoubleArray.of(F64, 2, values, codes);

                assertThat(sut.getDouble(0)).isEqualTo(3.5);
                assertThat(sut.getDouble(1)).isEqualTo(1.5);
            }
        }

        @Test
        void forEachDoubleMaterializesInOrder() {
            try (Arena arena = Arena.ofConfined()) {
                DoubleArray values = doubleArray(arena, 1.5, 2.5);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 0);
                DictDoubleArray sut = DictDoubleArray.of(F64, 3, values, codes);

                var seen = new ArrayList<Double>();
                sut.forEachDouble(seen::add);

                assertThat(seen).containsExactly(1.5, 2.5, 1.5);
            }
        }

        @Test
        void foldThroughCodes() {
            try (Arena arena = Arena.ofConfined()) {
                DoubleArray values = doubleArray(arena, 1.0, 2.0);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 1);
                DictDoubleArray sut = DictDoubleArray.of(F64, 3, values, codes);

                double total = sut.fold(0.0, Double::sum);

                assertThat(total).isEqualTo(5.0);
            }
        }

        @Test
        void allCodeTypes_getForEachFoldMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                DoubleArray values = doubleArray(arena, 1.5, 2.5, 3.5);
                double[] expected = {3.5, 1.5, 2.5};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictDoubleArray sut = DictDoubleArray.of(F64, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    for (int i = 0; i < 3; i++) {
                        assertThat(sut.getDouble(i)).as(label).isEqualTo(expected[i]);
                    }
                    var seen = new ArrayList<Double>();
                    sut.forEachDouble(seen::add);
                    assertThat(seen).as(label).containsExactly(3.5, 1.5, 2.5);
                    assertThat(sut.fold(0.0, Double::sum)).as(label).isEqualTo(7.5);
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.getAtIndex(VortexFormat.LE_DOUBLE, i)).as(label).isEqualTo(expected[i]);
                    }
                }
            }
        }

        @Test
        void bulkOps_invalidCodesType_throw() {
            try (Arena arena = Arena.ofConfined()) {
                DoubleArray values = doubleArray(arena, 1.0);
                DictDoubleArray sut = new DictDoubleArray(F64, 1, values, floatArray(arena, 0f));

                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class).hasMessageContaining("invalid codes");
                assertThatThrownBy(() -> sut.forEachDouble(v -> { }))
                        .isInstanceOf(VortexException.class);
                assertThatThrownBy(() -> sut.fold(0.0, Double::sum))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class DictFloat16 {

        // 1.5, 2.5 and a NaN with a payload: the payload only survives if the gather copies bits
        private static final short[] POOL = {(short) 0x3E00, (short) 0x4100, (short) 0x7C01};

        @Test
        void allCodeTypes_getAndMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                Float16Array values = float16Array(arena, POOL);
                short[] expectedBits = {POOL[2], POOL[0], POOL[1]};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictFloat16Array sut = DictFloat16Array.of(F16, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    assertThat(sut.getFloat(1)).as(label).isEqualTo(1.5f);
                    assertThat(sut.getFloat(2)).as(label).isEqualTo(2.5f);
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.getAtIndex(VortexFormat.LE_SHORT, i)).as(label).isEqualTo(expectedBits[i]);
                    }
                }
            }
        }

        @Test
        void limited_keepsThePoolAndCutsTheCodes() {
            try (Arena arena = Arena.ofConfined()) {
                Float16Array values = float16Array(arena, POOL);
                DictFloat16Array sut = DictFloat16Array.of(F16, 3, values, byteArray(arena, (byte) 1, (byte) 0, (byte) 1));

                Array result = sut.limited(2);

                assertThat(result.length()).isEqualTo(2L);
                assertThat(((Float16Array) result).getFloat(0)).isEqualTo(2.5f);
                assertThat(((Float16Array) result).getFloat(1)).isEqualTo(1.5f);
                assertThat(sut.limited(3)).isSameAs(sut);
            }
        }

        @Test
        void invalidCodes_throw() {
            try (Arena arena = Arena.ofConfined()) {
                Float16Array values = float16Array(arena, POOL);

                assertThatThrownBy(() -> DictFloat16Array.of(F16, 2, values, byteArray(arena, (byte) 0)))
                        .isInstanceOf(VortexException.class).hasMessageContaining("length");
                assertThatThrownBy(() -> new DictFloat16Array(F16, 1, values, doubleArray(arena, 0.0)).materialize(arena))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class DictFloat {

        @Test
        void u8CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                FloatArray values = floatArray(arena, 1.5f, 2.5f, 3.5f);
                ByteArray codes = byteArray(arena, (byte) 2, (byte) 0);
                DictFloatArray sut = DictFloatArray.of(F32, 2, values, codes);

                assertThat(sut.getFloat(0)).isEqualTo(3.5f);
                assertThat(sut.getFloat(1)).isEqualTo(1.5f);
            }
        }

        @Test
        void foldThroughCodes() {
            try (Arena arena = Arena.ofConfined()) {
                FloatArray values = floatArray(arena, 1.5f, 0.5f);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 0);
                DictFloatArray sut = DictFloatArray.of(F32, 3, values, codes);

                double total = sut.fold(0.0, Double::sum);

                assertThat(total).isEqualTo(3.5);
            }
        }

        @Test
        void allCodeTypes_getFoldMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                FloatArray values = floatArray(arena, 1.5f, 2.5f, 3.5f);
                float[] expected = {3.5f, 1.5f, 2.5f};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictFloatArray sut = DictFloatArray.of(F32, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    for (int i = 0; i < 3; i++) {
                        assertThat(sut.getFloat(i)).as(label).isEqualTo(expected[i]);
                    }
                    assertThat(sut.fold(0.0, Double::sum)).as(label).isEqualTo(7.5);
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.getAtIndex(VortexFormat.LE_FLOAT, i)).as(label).isEqualTo(expected[i]);
                    }
                }
            }
        }

        @Test
        void bulkOps_invalidCodesType_throw() {
            try (Arena arena = Arena.ofConfined()) {
                FloatArray values = floatArray(arena, 1.0f);
                DictFloatArray sut = new DictFloatArray(F32, 1, values, doubleArray(arena, 0.0));

                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class).hasMessageContaining("invalid codes");
                assertThatThrownBy(() -> sut.fold(0.0, Double::sum))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class DictByte {

        @Test
        void u8CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a byte pool and U8 codes selecting out of order
                ByteArray values = byteArray(arena, (byte) 10, (byte) 20, (byte) 30);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 2);
                DictByteArray sut = DictByteArray.of(U8, 2, values, codes);

                // When/Then
                assertThat(sut.getByte(0)).isEqualTo((byte) 10);
                assertThat(sut.getByte(1)).isEqualTo((byte) 30);
            }
        }

        @Test
        void u8DtypeGetIntWidensUnsigned() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a U8 pool holding 132 (0x84 — negative as a signed byte). This is the
                // real-world shape from the Raincloud corpus (uci-wine magnesium): dict-encoded
                // U8 values above 127 must widen unsigned through the ByteArray.getInt default.
                ByteArray values = byteArray(arena, (byte) 132, (byte) 7);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1);
                DictByteArray sut = DictByteArray.of(U8, 2, values, codes);

                // When
                int result = sut.getInt(0);

                // Then — unsigned 132, not -124; the raw storage byte stays signed
                assertThat(result).isEqualTo(132);
                assertThat(sut.getByte(0)).isEqualTo((byte) -124);
            }
        }

        @Test
        void forEachByteMaterializesInOrder() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                ByteArray values = byteArray(arena, (byte) 10, (byte) 20);
                ByteArray codes = byteArray(arena, (byte) 1, (byte) 0, (byte) 1);
                DictByteArray sut = DictByteArray.of(U8, 3, values, codes);

                // When
                var result = new ArrayList<Byte>();
                sut.forEachByte(result::add);

                // Then
                assertThat(result).containsExactly((byte) 20, (byte) 10, (byte) 20);
            }
        }

        @Test
        void foldThroughCodes() {
            try (Arena arena = Arena.ofConfined()) {
                // Given codes = [0, 1, 1] -> values = [1, 5, 5] -> sum 11
                ByteArray values = byteArray(arena, (byte) 1, (byte) 5);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 1);
                DictByteArray sut = DictByteArray.of(U8, 3, values, codes);

                // When
                long result = sut.fold(0L, Long::sum);

                // Then
                assertThat(result).isEqualTo(11L);
            }
        }

        @Test
        void allCodeTypes_getForEachFoldMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                // Given — same selection [2,0,1] expressed as U8/U16/U32/U64 codes
                ByteArray values = byteArray(arena, (byte) 100, (byte) 101, (byte) 102);
                byte[] expected = {102, 100, 101};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictByteArray sut = DictByteArray.of(U8, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    // getter
                    for (int i = 0; i < 3; i++) {
                        assertThat(sut.getByte(i)).as(label).isEqualTo(expected[i]);
                    }
                    // forEach
                    var seen = new ArrayList<Byte>();
                    sut.forEachByte(seen::add);
                    assertThat(seen).as(label).containsExactly((byte) 102, (byte) 100, (byte) 101);
                    // fold
                    assertThat(sut.fold(0L, Long::sum)).as(label).isEqualTo(303L);
                    // materialize
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.get(ValueLayout.JAVA_BYTE, i)).as(label).isEqualTo(expected[i]);
                    }
                }
            }
        }

        @Test
        void bulkOps_invalidCodesType_throw() {
            // Given — a record built directly (bypassing of()) with a non-int codes array
            try (Arena arena = Arena.ofConfined()) {
                ByteArray values = byteArray(arena, (byte) 1);
                DictByteArray sut = new DictByteArray(U8, 1, values, floatArray(arena, 0f));

                // When / Then — every bulk path hits the defensive default arm
                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class).hasMessageContaining("invalid codes");
                assertThatThrownBy(() -> sut.forEachByte(v -> { }))
                        .isInstanceOf(VortexException.class);
                assertThatThrownBy(() -> sut.fold(0L, Long::sum))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class DictShort {

        @Test
        void u8CodesDispatch() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                ShortArray values = shortArray(arena, U16, (short) 100, (short) 200, (short) 300);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 2);
                DictShortArray sut = DictShortArray.of(U16, 2, values, codes);

                // When/Then
                assertThat(sut.getShort(0)).isEqualTo((short) 100);
                assertThat(sut.getShort(1)).isEqualTo((short) 300);
            }
        }

        @Test
        void u16DtypeGetIntWidensUnsigned() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a U16 pool holding 40000 (negative as a signed short) — the U16
                // sibling of the uci-wine U8 corner: values above 32767 must widen unsigned.
                ShortArray values = shortArray(arena, U16, (short) 40000, (short) 7);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1);
                DictShortArray sut = DictShortArray.of(U16, 2, values, codes);

                // When
                int result = sut.getInt(0);

                // Then
                assertThat(result).isEqualTo(40000);
            }
        }

        @Test
        void forEachShortMaterializesInOrder() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                ShortArray values = shortArray(arena, U16, (short) 10, (short) 20);
                ByteArray codes = byteArray(arena, (byte) 1, (byte) 0, (byte) 1);
                DictShortArray sut = DictShortArray.of(U16, 3, values, codes);

                // When
                var result = new ArrayList<Short>();
                sut.forEachShort(result::add);

                // Then
                assertThat(result).containsExactly((short) 20, (short) 10, (short) 20);
            }
        }

        @Test
        void foldThroughCodes() {
            try (Arena arena = Arena.ofConfined()) {
                // Given codes = [0, 1, 1] -> values = [1, 5, 5] -> sum 11
                ShortArray values = shortArray(arena, U16, (short) 1, (short) 5);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 1);
                DictShortArray sut = DictShortArray.of(U16, 3, values, codes);

                // When
                long result = sut.fold(0L, Long::sum);

                // Then
                assertThat(result).isEqualTo(11L);
            }
        }

        @Test
        void allCodeTypes_getForEachFoldMaterialize() {
            try (Arena arena = Arena.ofConfined()) {
                // Given — same selection [2,0,1] expressed as U8/U16/U32/U64 codes
                ShortArray values = shortArray(arena, U16, (short) 100, (short) 200, (short) 300);
                short[] expected = {300, 100, 200};
                List<Array> codeVariants = List.of(
                        byteArray(arena, (byte) 2, (byte) 0, (byte) 1),
                        shortArray(arena, U16, (short) 2, (short) 0, (short) 1),
                        intArray(arena, U32, 2, 0, 1),
                        longArray(arena, U64, 2L, 0L, 1L));

                for (Array codes : codeVariants) {
                    DictShortArray sut = DictShortArray.of(U16, 3, values, codes);
                    String label = codes.getClass().getSimpleName();

                    // getter
                    for (int i = 0; i < 3; i++) {
                        assertThat(sut.getShort(i)).as(label).isEqualTo(expected[i]);
                    }
                    // forEach
                    var seen = new ArrayList<Short>();
                    sut.forEachShort(seen::add);
                    assertThat(seen).as(label).containsExactly((short) 300, (short) 100, (short) 200);
                    // fold
                    assertThat(sut.fold(0L, Long::sum)).as(label).isEqualTo(600L);
                    // materialize
                    MemorySegment m = sut.materialize(arena);
                    for (int i = 0; i < 3; i++) {
                        assertThat(m.getAtIndex(VortexFormat.LE_SHORT, i)).as(label).isEqualTo(expected[i]);
                    }
                }
            }
        }

        @Test
        void bulkOps_invalidCodesType_throw() {
            // Given — a record built directly (bypassing of()) with a non-int codes array
            try (Arena arena = Arena.ofConfined()) {
                ShortArray values = shortArray(arena, U16, (short) 1);
                DictShortArray sut = new DictShortArray(U16, 1, values, floatArray(arena, 0f));

                // When / Then — every bulk path hits the defensive default arm
                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class).hasMessageContaining("invalid codes");
                assertThatThrownBy(() -> sut.forEachShort(v -> { }))
                        .isInstanceOf(VortexException.class);
                assertThatThrownBy(() -> sut.fold(0L, Long::sum))
                        .isInstanceOf(VortexException.class);
            }
        }
    }

    @Nested
    class MaskedValues {

        @Test
        void dictLongAcceptsNullableValuesViaWrapper() {
            // Given a dict with null cells expressed via a MaskedArray *around* the DictLongArray —
            // the validity mask sits at the row level, not inside the dict. This mirrors how the
            // layout decoder hands back a MaskedArray of (DictLongArray, validity).
            try (Arena arena = Arena.ofConfined()) {
                LongArray values = longArray(arena, 42L, 99L);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 1, (byte) 0);
                DictLongArray dict = DictLongArray.of(I64, 3, values, codes);
                BoolArray validity = boolArray(arena, true, false, true);

                MaskedArray sut = new MaskedArray(dict, validity);

                // When/Then — the dict inner still resolves correctly; mask is separate.
                assertThat(((LongArray) sut.inner()).getLong(0)).isEqualTo(42L);
                assertThat(((LongArray) sut.inner()).getLong(2)).isEqualTo(42L);
                assertThat(sut.validity().getBoolean(1)).isFalse();
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /// The flat-segment gathers must equal the per-row path they bypass: same values, same row
    /// order. The fold operator is order-sensitive (`acc * 2 + v`) so a reordered gather fails.
    @Nested
    class FlatGather {

        @Test
        void doubleFold_u16Codes_matchesPerRow() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                DoubleArray values = doubleArray(arena, 0.5, 1.5, 2.5);
                ShortArray codes = shortArray(arena, U16, (short) 2, (short) 0, (short) 1, (short) 2);
                DictDoubleArray sut = DictDoubleArray.of(F64, 4, values, codes);

                // When
                double result = sut.fold(1.0, (acc, v) -> acc * 2 + v);

                // Then
                assertThat(result).isEqualTo(perRowDoubleFold(sut));
            }
        }

        @Test
        void doubleFold_u8Codes_matchesPerRow() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                DoubleArray values = doubleArray(arena, 0.5, 1.5, 2.5);
                ByteArray codes = byteArray(arena, (byte) 1, (byte) 2, (byte) 0);
                DictDoubleArray sut = DictDoubleArray.of(F64, 3, values, codes);

                // When
                double result = sut.fold(1.0, (acc, v) -> acc * 2 + v);

                // Then
                assertThat(result).isEqualTo(perRowDoubleFold(sut));
            }
        }

        @Test
        void doubleFold_poolWithoutSegment_takesThePerRowPath() {
            try (Arena arena = Arena.ofConfined()) {
                // Given — an offset view has no segment of its own, so the fast path must step aside
                DoubleArray values = new OffsetDoubleArray(F64, 3, doubleArray(arena, 9.0, 0.5, 1.5, 2.5), 1);
                ShortArray codes = shortArray(arena, U16, (short) 2, (short) 0, (short) 1);
                DictDoubleArray sut = DictDoubleArray.of(F64, 3, values, codes);

                // When
                double result = sut.fold(1.0, (acc, v) -> acc * 2 + v);

                // Then — ((1 * 2 + 2.5) * 2 + 0.5) * 2 + 1.5
                assertThat(result).isEqualTo(20.5);
            }
        }

        @Test
        void intFold_u16Codes_matchesPerRow() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                IntArray values = intArray(arena, I32, 10, 20, 30);
                ShortArray codes = shortArray(arena, U16, (short) 2, (short) 2, (short) 0, (short) 1);
                DictIntArray sut = DictIntArray.of(I32, 4, values, codes);

                // When
                int result = sut.fold(0, (acc, v) -> acc * 100 + v);

                // Then
                assertThat(result).isEqualTo(30301020);
            }
        }

        @Test
        void intMaterialize_u16Codes_matchesPerRow() {
            try (Arena arena = Arena.ofConfined()) {
                // Given
                IntArray values = intArray(arena, I32, 10, 20, 30);
                ShortArray codes = shortArray(arena, U16, (short) 2, (short) 2, (short) 0, (short) 1);
                DictIntArray sut = DictIntArray.of(I32, 4, values, codes);

                // When
                MemorySegment result = sut.materialize(arena);

                // Then
                assertThat(result.toArray(VortexFormat.LE_INT)).containsExactly(30, 30, 10, 20);
            }
        }

        private static double perRowDoubleFold(DoubleArray array) {
            double acc = 1.0;
            for (long i = 0; i < array.length(); i++) {
                acc = acc * 2 + array.getDouble(i);
            }
            return acc;
        }
    }

    @Nested
    class Gather {

        @Test
        void lazyPoolGathersAsItsValues() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a lazy pool (a sequence 100, 110, 120) and u16 codes
                LongArray values = new LazySequenceLongArray(I64, 3, 100, 10);
                ShortArray codes = shortArray(arena, U16, (short) 2, (short) 0, (short) 1, (short) 2);
                DictLongArray sut = DictLongArray.of(I64, 4, values, codes);

                // When
                MemorySegment result = sut.materialize(arena);

                // Then
                assertThat(result.toArray(VortexFormat.LE_LONG)).isEqualTo(new long[]{120, 100, 110, 120});
            }
        }

        @Test
        void doublesGatherByEveryCodeWidth() {
            try (Arena arena = Arena.ofConfined()) {
                // Given one pool, with u8, u16 and u32 codes
                DoubleArray values = doubleArray(arena, -0.0, 1.5, Double.NaN);
                List<Array> codes = List.of(
                        byteArray(arena, (byte) 1, (byte) 2, (byte) 0),
                        shortArray(arena, U16, (short) 1, (short) 2, (short) 0),
                        intArray(arena, U32, 1, 2, 0));

                for (Array c : codes) {
                    // When
                    MemorySegment result = DictDoubleArray.of(F64, 3, values, c).materialize(arena);

                    // Then — raw bits, so NaN and -0.0 survive as they are
                    assertThat(result.toArray(VortexFormat.LE_LONG)).isEqualTo(new long[]{
                            Double.doubleToRawLongBits(1.5), Double.doubleToRawLongBits(Double.NaN),
                            Double.doubleToRawLongBits(-0.0)});
                }
            }
        }

        @Test
        void floatsGatherFromAFlatPool() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a float pool and u8 codes
                FloatArray values = floatArray(arena, 2.5f, -1f);
                ByteArray codes = byteArray(arena, (byte) 1, (byte) 1, (byte) 0);

                // When
                MemorySegment result = DictFloatArray.of(F32, 3, values, codes).materialize(arena);

                // Then
                assertThat(result.toArray(VortexFormat.LE_FLOAT)).containsExactly(-1f, -1f, 2.5f);
            }
        }

        @Test
        void codeOutsideThePoolIsAVortexException() {
            try (Arena arena = Arena.ofConfined()) {
                // Given a code past the pool, which the decoder would have rejected
                LongArray values = longArray(arena, 10L, 20L);
                ByteArray codes = byteArray(arena, (byte) 0, (byte) 7);
                DictLongArray sut = DictLongArray.of(I64, 2, values, codes);

                // When/Then
                assertThatThrownBy(() -> sut.materialize(arena))
                        .isInstanceOf(VortexException.class)
                        .hasMessageContaining("outside the pool");
            }
        }
    }


    private static LongArray longArray(Arena arena, long... values) {
        return longArray(arena, I64, values);
    }

    private static LongArray longArray(Arena arena, DType dtype, long... values) {
        MemorySegment seg = arena.allocate(Math.max(values.length * 8L, 1L), 8);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(ValueLayout.JAVA_LONG, i, values[i]);
        }
        return new MaterializedLongArray(dtype, values.length, seg.asReadOnly());
    }

    private static IntArray intArray(Arena arena, DType dtype, int... values) {
        MemorySegment seg = arena.allocate(values.length * 4L, 4);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(ValueLayout.JAVA_INT, i, values[i]);
        }
        return new MaterializedIntArray(dtype, values.length, seg.asReadOnly());
    }

    private static DoubleArray doubleArray(Arena arena, double... values) {
        MemorySegment seg = arena.allocate(values.length * 8L, 8);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(ValueLayout.JAVA_DOUBLE, i, values[i]);
        }
        return new MaterializedDoubleArray(F64, values.length, seg.asReadOnly());
    }

    private static FloatArray floatArray(Arena arena, float... values) {
        MemorySegment seg = arena.allocate(values.length * 4L, 4);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(ValueLayout.JAVA_FLOAT, i, values[i]);
        }
        return new MaterializedFloatArray(F32, values.length, seg.asReadOnly());
    }

    private static Float16Array float16Array(Arena arena, short... bits) {
        MemorySegment seg = arena.allocate(bits.length * 2L, 2);
        for (int i = 0; i < bits.length; i++) {
            seg.setAtIndex(VortexFormat.LE_SHORT, i, bits[i]);
        }
        return new MaterializedFloat16Array(F16, bits.length, seg.asReadOnly());
    }

    private static ShortArray shortArray(Arena arena, DType dtype, short... values) {
        MemorySegment seg = arena.allocate(values.length * 2L, 2);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(ValueLayout.JAVA_SHORT, i, values[i]);
        }
        return new MaterializedShortArray(dtype, values.length, seg.asReadOnly());
    }

    private static ByteArray byteArray(Arena arena, byte... values) {
        MemorySegment seg = arena.allocate(Math.max(values.length, 1));
        for (int i = 0; i < values.length; i++) {
            seg.set(ValueLayout.JAVA_BYTE, i, values[i]);
        }
        return new MaterializedByteArray(U8, values.length, seg.asReadOnly());
    }

    private static BoolArray boolArray(Arena arena, boolean... values) {
        int nBytes = (values.length + 7) / 8;
        MemorySegment seg = arena.allocate(Math.max(nBytes, 1));
        for (int i = 0; i < values.length; i++) {
            if (values[i]) {
                int byteIdx = i >>> 3;
                int bitIdx = i & 7;
                byte cur = seg.get(ValueLayout.JAVA_BYTE, byteIdx);
                seg.set(ValueLayout.JAVA_BYTE, byteIdx, (byte) (cur | (1 << bitIdx)));
            }
        }
        return new MaterializedBoolArray(DTypes.BOOL, values.length, seg.asReadOnly());
    }
}
