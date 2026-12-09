package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.Optional;
import java.util.function.UnaryOperator;

/// Package-private helpers shared by the `DictXxxArray` records.
///
/// Centralizes the codes-type validation (so the record `of` factories agree on what counts as a
/// valid codes array), the scalar `readCode` dispatch, and rebuilding a dictionary over new codes
/// (so slicing and row selection keep its pool).
final class DictArrays {

    private DictArrays() {
    }

    /// Validates that `codes` is one of the four supported narrow-int
    /// array types and that its length matches `expectedLength`.
    static void validateCodes(Array codes, long expectedLength) {
        if (!(codes instanceof ByteArray || codes instanceof ShortArray
                || codes instanceof IntArray || codes instanceof LongArray)) {
            throw new VortexException("Dict codes: unsupported codes array type: "
                    + codes.getClass().getSimpleName());
        }
        if (codes.length() != expectedLength) {
            throw new VortexException("Dict codes: length " + codes.length()
                    + " does not match expected " + expectedLength);
        }
    }

    /// The array's segment when it holds all `n` elements of `width` bytes, so a gather can read it
    /// directly instead of through a virtual `getX` whose call site sees every pool type there is.
    ///
    /// @param array the pool or codes array
    /// @param n     the elements it must hold
    /// @param width the element width in bytes
    /// @return the segment, or `null` for a lazy array or a broadcast buffer shorter than `n`
    static MemorySegment flat(Array array, long n, int width) {
        return array.segmentIfPresent().filter(s -> s.byteSize() >= n * width).orElse(null);
    }

    /// Gathers `n` pool values of `width` bytes (4 or 8) into `dst`, one per code, as raw bits, when
    /// the pool and the codes (u8, u16 or u32) are flat once canonicalized: a uniform loop over two
    /// segments instead of a virtual `getX` on the pool and the codes per row. A lazy pool is
    /// materialized first, once, as a dictionary is small next to its rows.
    ///
    /// The decoder checks every code against the pool (`DictEncodingDecoder`), so the gather stays
    /// in bounds; a code that is not is malformed input, reported as a [VortexException].
    ///
    /// @param values the dictionary pool
    /// @param codes  one code per row
    /// @param n      the rows to gather
    /// @param width  the element width in bytes, 4 or 8
    /// @param dst    the output, at least `n * width` bytes
    /// @param arena  allocator for a canonicalized pool or codes
    /// @return whether the gather ran; `false` leaves `dst` untouched for the caller's own loop
    static boolean gather(Array values, Array codes, long n, int width, MemorySegment dst, SegmentAllocator arena) {
        MemorySegment pool = flat(CanonicalArrays.of(values, arena), values.length(), width);
        if (pool == null) {
            return false;
        }
        Array flatCodes = CanonicalArrays.of(codes, arena);
        int codeWidth = switch (flatCodes) {
            case ByteArray _ -> 1;
            case ShortArray _ -> 2;
            case IntArray _ -> 4;
            default -> 0;
        };
        MemorySegment c = codeWidth == 0 ? null : flat(flatCodes, n, codeWidth);
        if (c == null) {
            return false;
        }
        try {
            if (width == Long.BYTES) {
                gather8(pool, c, codeWidth, n, dst);
            } else {
                gather4(pool, c, codeWidth, n, dst);
            }
        } catch (IndexOutOfBoundsException e) {
            throw new VortexException("Dict codes: a code is outside the pool of " + values.length() + " values", e);
        }
        return true;
    }

    // one loop per code width: a width switch per row would keep C2 from unrolling the gather
    private static void gather8(MemorySegment pool, MemorySegment c, int codeWidth, long n, MemorySegment dst) {
        switch (codeWidth) {
            case 1 -> {
                for (long i = 0; i < n; i++) {
                    long code = Byte.toUnsignedLong(c.get(ValueLayout.JAVA_BYTE, i));
                    dst.setAtIndex(VortexFormat.LE_LONG, i, pool.getAtIndex(VortexFormat.LE_LONG, code));
                }
            }
            case 2 -> {
                for (long i = 0; i < n; i++) {
                    long code = Short.toUnsignedLong(c.getAtIndex(VortexFormat.LE_SHORT, i));
                    dst.setAtIndex(VortexFormat.LE_LONG, i, pool.getAtIndex(VortexFormat.LE_LONG, code));
                }
            }
            default -> {
                for (long i = 0; i < n; i++) {
                    long code = Integer.toUnsignedLong(c.getAtIndex(VortexFormat.LE_INT, i));
                    dst.setAtIndex(VortexFormat.LE_LONG, i, pool.getAtIndex(VortexFormat.LE_LONG, code));
                }
            }
        }
    }

    private static void gather4(MemorySegment pool, MemorySegment c, int codeWidth, long n, MemorySegment dst) {
        switch (codeWidth) {
            case 1 -> {
                for (long i = 0; i < n; i++) {
                    long code = Byte.toUnsignedLong(c.get(ValueLayout.JAVA_BYTE, i));
                    dst.setAtIndex(VortexFormat.LE_INT, i, pool.getAtIndex(VortexFormat.LE_INT, code));
                }
            }
            case 2 -> {
                for (long i = 0; i < n; i++) {
                    long code = Short.toUnsignedLong(c.getAtIndex(VortexFormat.LE_SHORT, i));
                    dst.setAtIndex(VortexFormat.LE_INT, i, pool.getAtIndex(VortexFormat.LE_INT, code));
                }
            }
            default -> {
                for (long i = 0; i < n; i++) {
                    long code = Integer.toUnsignedLong(c.getAtIndex(VortexFormat.LE_INT, i));
                    dst.setAtIndex(VortexFormat.LE_INT, i, pool.getAtIndex(VortexFormat.LE_INT, code));
                }
            }
        }
    }

    /// Reads the code at row `i` from `codes`. One switch on the
    /// codes' Array type — JIT inline-caches on the stable concrete type.
    static long readCode(Array codes, long i) {
        return switch (codes) {
            case ByteArray ba -> Byte.toUnsignedLong(ba.getByte(i));
            case ShortArray sa -> Short.toUnsignedLong(sa.getShort(i));
            case IntArray ia -> Integer.toUnsignedLong(ia.getInt(i));
            case LongArray la -> la.getLong(i);
            default -> throw new VortexException("Dict codes: invalid codes type: "
                    + codes.getClass().getSimpleName());
        };
    }

    /// `array`, when it is a primitive dictionary, rebuilt at `length` rows over its own pool and
    /// its codes mapped through `codes`: a slice or a selection of a dictionary stays one, so the
    /// compute kernels' dictionary lanes still apply to it.
    ///
    /// @param array  the array to rebuild
    /// @param length the rows of the result
    /// @param codes  the operation applied to the codes
    /// @return the rebuilt dictionary, or empty when `array` is not a primitive dictionary
    static Optional<Array> mapCodes(Array array, long length, UnaryOperator<Array> codes) {
        Array result = switch (array) {
            case DictLongArray d -> DictLongArray.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            case DictIntArray d -> DictIntArray.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            case DictShortArray d -> DictShortArray.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            case DictByteArray d -> DictByteArray.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            case DictDoubleArray d -> DictDoubleArray.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            case DictFloatArray d -> DictFloatArray.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            case DictFloat16Array d -> DictFloat16Array.of(d.dtype(), length, d.values(), codes.apply(d.codes()));
            default -> null;
        };
        return Optional.ofNullable(result);
    }
}
