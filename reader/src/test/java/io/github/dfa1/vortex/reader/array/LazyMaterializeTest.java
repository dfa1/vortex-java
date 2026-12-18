package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static io.github.dfa1.vortex.core.model.DTypes.BOOL;
import static io.github.dfa1.vortex.core.model.DTypes.F32;
import static io.github.dfa1.vortex.core.model.DTypes.F64;
import static io.github.dfa1.vortex.core.model.DTypes.I16;
import static io.github.dfa1.vortex.core.model.DTypes.I32;
import static io.github.dfa1.vortex.core.model.DTypes.I64;
import static io.github.dfa1.vortex.core.model.DTypes.I8;
import static io.github.dfa1.vortex.reader.array.TestArrays.bools;
import static io.github.dfa1.vortex.reader.array.TestArrays.ints;
import static org.assertj.core.api.Assertions.assertThat;

/// Every lazy and chunked array materializes in bulk, not through its interface's per-row default
/// (#921): the default walks `forEachX` with a callback per row, which made a sequence column decode
/// 4.9× and an RLE double column 4.6× slower than vortex-jni. The bulk paths must write what the
/// per-row getters read.
class LazyMaterializeTest {

    private static final Arena ARENA = Arena.ofAuto();

    @Test
    void everyLazyAndChunkedArrayDeclaresMaterialize() throws IOException, URISyntaxException {
        // Given — every Lazy* and Chunked*Array class compiled into the package, found next to
        // Array.class wherever the build put it, whatever the working directory
        List<String> names;
        try (Stream<Path> files = Files.list(Path.of(Array.class.getResource("Array.class").toURI()).getParent())) {
            names = files.map(f -> f.getFileName().toString())
                    .filter(n -> (n.startsWith("Lazy") || n.startsWith("Chunked")) && n.endsWith("Array.class"))
                    .map(n -> n.substring(0, n.length() - ".class".length()))
                    .toList();
        }

        // When
        List<String> result = new ArrayList<>();
        for (String name : names) {
            Class<?> type = classOf(name);
            // a VarBinArray's default hands back its bytes segment, with no walk
            if (Array.class.isAssignableFrom(type) && !VarBinArray.class.isAssignableFrom(type)
                    && !declaresMaterialize(type)) {
                result.add(name);
            }
        }

        // Then — a new one inheriting the per-row default fails here instead of in a profile
        assertThat(names).isNotEmpty();
        assertThat(result).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("arrays")
    void materializeWritesWhatTheGettersRead(String name, Array sut) {
        // Given — an allocator over memory that is not zeroed, as an arena slice reused across chunks
        // can be, so a path writing only some bytes or bits shows up
        SegmentAllocator dirty = SegmentAllocator.slicingAllocator(ARENA.allocate(1 << 16, 8).fill((byte) -1));

        // When
        MemorySegment result = sut.materialize(dirty);

        // Then
        assertThat(result.toArray(ValueLayout.JAVA_BYTE)).isEqualTo(expected(sut));
    }

    static Stream<Arguments> arrays() {
        List<Array> arrays = new ArrayList<>();
        for (long n : new long[]{0, 1, 9, 17, 64}) {
            arrays.add(new LazySequenceByteArray(I8, n, 120, 3));
            arrays.add(new LazySequenceShortArray(I16, n, -5, 1000));
            arrays.add(new LazySequenceIntArray(I32, n, 7, -3));
            arrays.add(new LazySequenceLongArray(I64, n, Long.MAX_VALUE - 2, 1));
            arrays.add(new LazySequenceFloatArray(F32, n, 0.5f, 0.25f));
            arrays.add(new LazySequenceDoubleArray(F64, n, -1.5, 0.1));
            arrays.add(new LazyConstantByteArray(I8, n, (byte) -3));
            arrays.add(new LazyConstantShortArray(I16, n, (short) 300));
            arrays.add(new LazyConstantIntArray(I32, n, 70_000));
            arrays.add(new LazyConstantLongArray(I64, n, -1L));
            arrays.add(new LazyConstantFloatArray(F32, n, Float.NaN));
            arrays.add(new LazyConstantDoubleArray(F64, n, -0.0));
            arrays.add(new LazyConstantBoolArray(BOOL, n, true));
            arrays.add(new LazyConstantBoolArray(BOOL, n, false));
        }
        MemorySegment encoded = randomBytes(64, 1);
        arrays.add(new LazyForByteArray(I8, 64, encoded, (byte) 100));
        arrays.add(new LazyForShortArray(I16, 32, encoded, (short) -7));
        arrays.add(new LazyZigZagByteArray(I8, 64, encoded));
        arrays.add(new LazyZigZagShortArray(I16, 32, encoded));
        for (boolean wide : new boolean[]{false, true}) {
            arrays.addAll(rle(wide));
        }
        arrays.add(new LazyRunEndBoolArray(BOOL, 17, bools(true, false, true, true), ints(3, 10, 12, 21), 2));
        arrays.add(new LazyRunEndBoolArray(BOOL, 21, bools(false, true), ints(1, 21), 0));
        arrays.add(new LazyByteBoolArray(BOOL, 19, randomBytes(19, 2)));
        // chunks at unaligned and aligned bit offsets, one holding set bits past its length
        MemorySegment strayBits = ARENA.allocate(1).fill((byte) -1);
        arrays.add(ChunkedBoolArray.of(BOOL, 3 + 13 + 8 + 9 + 3, List.of(bools(true, false, true),
                new LazyConstantBoolArray(BOOL, 13, true), bools(true, true, false, true, false, false, true, true),
                new LazyRunEndBoolArray(BOOL, 9, bools(true, false), ints(4, 9), 0),
                new MaterializedBoolArray(BOOL, 3, strayBits))));
        return arrays.stream().map(a -> Arguments.of(a.getClass().getSimpleName() + "[" + a.length() + "]", a));
    }

    /// RLE arrays of three chunks: one of three distinct values (with index entries past them, which
    /// clamp to the last), one constant and one empty, read from row 5 to 7 rows before the end.
    private static List<Array> rle(boolean wide) {
        int chunks = 3;
        int offset = 5;
        long length = chunks * 1024L - offset - 7;
        long[] offsets = {0, 3, 4};
        long valuesLen = 4;
        MemorySegment indices = ARENA.allocate(chunks * 1024L * (wide ? 2 : 1), 2);
        Random random = new Random(921);
        for (int r = 0; r < chunks * 1024; r++) {
            int index = random.nextInt(5);
            if (wide) {
                indices.setAtIndex(VortexFormat.LE_SHORT, r, (short) index);
            } else {
                indices.set(ValueLayout.JAVA_BYTE, r, (byte) index);
            }
        }
        MemorySegment values = ARENA.allocate(4 * 8L, 8);
        for (int v = 0; v < valuesLen; v++) {
            values.setAtIndex(VortexFormat.LE_LONG, v, 0x0102030405060708L * (v + 1) * (v % 2 == 0 ? 1 : -1));
        }
        return List.of(
                new LazyRleByteArray(I8, length, values, indices, wide, offsets, 0, valuesLen, chunks, offset, false),
                new LazyRleShortArray(I16, length, values, indices, wide, offsets, 0, valuesLen, chunks, offset, false),
                new LazyRleIntArray(I32, length, values, indices, wide, offsets, 0, valuesLen, chunks, offset),
                new LazyRleLongArray(I64, length, values, indices, wide, offsets, 0, valuesLen, chunks, offset),
                new LazyRleDoubleArray(F64, length, values, indices, wide, offsets, 0, valuesLen, chunks, offset),
                new LazyRleBoolArray(BOOL, length, bools(true, false, true, true), indices, wide, offsets, 0,
                        valuesLen, chunks, offset));
    }

    /// What `array`'s getters read, laid out as `materialize` promises: little-endian values, or an
    /// LSB-first bitmap with no bit set past the last row.
    private static byte[] expected(Array array) {
        long n = array.length();
        MemorySegment out = ARENA.allocate(Math.max(1, n * 8), 8);
        long bytes = switch (array) {
            case ByteArray a -> {
                for (long i = 0; i < n; i++) {
                    out.set(ValueLayout.JAVA_BYTE, i, a.getByte(i));
                }
                yield n;
            }
            case ShortArray a -> {
                for (long i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_SHORT, i, a.getShort(i));
                }
                yield n * 2;
            }
            case IntArray a -> {
                for (long i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_INT, i, a.getInt(i));
                }
                yield n * 4;
            }
            case LongArray a -> {
                for (long i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_LONG, i, a.getLong(i));
                }
                yield n * 8;
            }
            case FloatArray a -> {
                for (long i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_FLOAT, i, a.getFloat(i));
                }
                yield n * 4;
            }
            case DoubleArray a -> {
                for (long i = 0; i < n; i++) {
                    out.setAtIndex(VortexFormat.LE_DOUBLE, i, a.getDouble(i));
                }
                yield n * 8;
            }
            case BoolArray a -> {
                for (long i = 0; i < n; i++) {
                    if (a.getBoolean(i)) {
                        byte old = out.get(ValueLayout.JAVA_BYTE, i >>> 3);
                        out.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) (old | (1 << (i & 7))));
                    }
                }
                yield (n + 7) / 8;
            }
            default -> throw new IllegalArgumentException(array.getClass().getName());
        };
        return out.asSlice(0, bytes).toArray(ValueLayout.JAVA_BYTE);
    }

    private static MemorySegment randomBytes(int n, long seed) {
        Random random = new Random(seed);
        MemorySegment out = ARENA.allocate(n, 2);
        for (int i = 0; i < n; i++) {
            out.set(ValueLayout.JAVA_BYTE, i, (byte) random.nextInt());
        }
        return out;
    }

    private static Class<?> classOf(String name) {
        try {
            return Class.forName(LazyMaterializeTest.class.getPackageName() + "." + name);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean declaresMaterialize(Class<?> type) {
        try {
            type.getDeclaredMethod("materialize", SegmentAllocator.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }
}
