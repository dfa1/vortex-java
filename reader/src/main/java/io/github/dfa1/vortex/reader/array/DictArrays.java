package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;

import java.lang.foreign.MemorySegment;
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
