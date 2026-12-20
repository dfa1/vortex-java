package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.EncodingId;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.Objects;

/// The row validity of a dictionary: row `i` is valid when its code is and when the pool value
/// that code selects is, as Rust's `DictArray` validity takes the values' validity through the
/// codes and masks it with the codes' own.
///
/// One loop per code width, each output byte assembled in a register from a heap table of the
/// pool's validity (#926). As a per-row interface `getBoolean` on the pool and on the codes plus
/// a read-modify-write of the output bit, it was 13% of a TPC-DS `store_sales` scan (the dict
/// layout) and 31% of a BI `corporations` scan (the dict encoding).
public final class DictValidity {

    private DictValidity() {
    }

    /// The row validity of `n` rows: an LSB-first bitmap of `(n + 7) / 8` bytes, padding bits clear.
    ///
    /// @param allocator  allocator for the returned bitmap
    /// @param codes      the codes, `n` unsigned little-endian values of `codeWidth` bytes
    /// @param codeWidth  the byte width of one code: 1, 2, 4 or 8
    /// @param poolBits   the pool's validity, an LSB-first bitmap of at least `poolSize` bits
    /// @param poolSize   the number of pool values
    /// @param codesBits  the codes' own validity, an LSB-first bitmap of at least `n` bits, or `null`
    ///                   when every code is valid
    /// @param n          the number of rows
    /// @return the row validity bitmap
    /// @throws VortexException if a code selects no pool value, or a bitmap is shorter than it must be
    public static MemorySegment rowBits(SegmentAllocator allocator, MemorySegment codes, int codeWidth,
            MemorySegment poolBits, long poolSize, MemorySegment codesBits, long n) {
        if (poolBits.byteSize() < (poolSize + 7) >>> 3) {
            throw new VortexException(EncodingId.VORTEX_DICT, "pool validity of "
                    + poolBits.byteSize() + " bytes covers fewer than " + poolSize + " values");
        }
        long bytes = (n + 7) >>> 3;
        MemorySegment out = allocator.allocate(bytes);
        gather(codes, codeWidth, poolBits, poolSize, n, out);
        if (codesBits != null) {
            if (codesBits.byteSize() < bytes) {
                throw new VortexException(EncodingId.VORTEX_DICT, "codes validity of "
                        + codesBits.byteSize() + " bytes covers fewer than " + n + " rows");
            }
            for (long b = 0; b < bytes; b++) {
                out.set(ValueLayout.JAVA_BYTE, b,
                        (byte) (out.get(ValueLayout.JAVA_BYTE, b) & codesBits.get(ValueLayout.JAVA_BYTE, b)));
            }
        }
        return out;
    }

    private static void gather(MemorySegment codes, int codeWidth, MemorySegment poolBits, long poolSize, long n,
            MemorySegment out) {
        if (codeWidth != Byte.BYTES && codeWidth != Short.BYTES && codeWidth != Integer.BYTES
                && codeWidth != Long.BYTES) {
            throw new VortexException(EncodingId.VORTEX_DICT, "unsupported code width: " + codeWidth);
        }
        if (n > codes.byteSize() / codeWidth) {
            throw new VortexException(EncodingId.VORTEX_DICT, "codes of " + codes.byteSize()
                    + " bytes hold fewer than " + n + " " + codeWidth + "-byte codes");
        }
        if (poolSize > n || n > Integer.MAX_VALUE) {
            // A pool larger than the rows (shared over a small chunk) would cost more to unpack than
            // to probe bit by bit; past 2^31 rows the int-indexed fast path does not apply.
            gatherPerRow(codes, codeWidth, poolBits, poolSize, n, out);
            return;
        }
        try {
            gatherTabulated(codes, codeWidth, poolValidity(poolBits, (int) poolSize), (int) n, out);
        } catch (IndexOutOfBoundsException e) {
            // Cold path: the per-row walk throws the VortexException naming the first code
            // outside the pool.
            gatherPerRow(codes, codeWidth, poolBits, poolSize, n, out);
            throw e;
        }
    }

    /// The pool validity unpacked to one byte, 0 or 1, per pool value, so a code resolves
    /// with one array load whose bounds check C2 folds into a single compare (#926). The
    /// caller bounds `poolSize` by the row count, so untrusted input cannot size it alone.
    private static byte[] poolValidity(MemorySegment poolBits, int poolSize) {
        byte[] valid = new byte[poolSize];
        for (int k = 0; k < poolSize; k++) {
            valid[k] = (byte) ((poolBits.get(ValueLayout.JAVA_BYTE, k >>> 3) >>> (k & 7)) & 1);
        }
        return valid;
    }

    /// Fast path: an `int`-indexed loop per code width, eight rows per output byte, so the
    /// body has no per-row branch and the sequential code reads keep no range check. A code
    /// outside `valid` throws [ArrayIndexOutOfBoundsException], which the caller attributes.
    private static void gatherTabulated(MemorySegment codes, int codeWidth, byte[] valid, int n,
            MemorySegment out) {
        int full = n >>> 3;
        switch (codeWidth) {
            case Byte.BYTES -> {
                for (int b = 0; b < full; b++) {
                    long base = (long) b << 3;
                    int acc = 0;
                    for (int k = 0; k < 8; k++) {
                        acc |= valid[Byte.toUnsignedInt(codes.get(ValueLayout.JAVA_BYTE, base + k))] << k;
                    }
                    out.set(ValueLayout.JAVA_BYTE, b, (byte) acc);
                }
            }
            case Short.BYTES -> {
                for (int b = 0; b < full; b++) {
                    long base = (long) b << 3;
                    int acc = 0;
                    for (int k = 0; k < 8; k++) {
                        acc |= valid[Short.toUnsignedInt(codes.getAtIndex(VortexFormat.LE_SHORT, base + k))] << k;
                    }
                    out.set(ValueLayout.JAVA_BYTE, b, (byte) acc);
                }
            }
            case Integer.BYTES -> {
                // An unsigned code of 2^31 or more reads negative and fails the array access,
                // as it must: no pool table holds that many values.
                for (int b = 0; b < full; b++) {
                    long base = (long) b << 3;
                    int acc = 0;
                    for (int k = 0; k < 8; k++) {
                        acc |= valid[codes.getAtIndex(VortexFormat.LE_INT, base + k)] << k;
                    }
                    out.set(ValueLayout.JAVA_BYTE, b, (byte) acc);
                }
            }
            default -> {
                for (int b = 0; b < full; b++) {
                    long base = (long) b << 3;
                    int acc = 0;
                    for (int k = 0; k < 8; k++) {
                        long code = codes.getAtIndex(VortexFormat.LE_LONG, base + k);
                        acc |= valid[(int) Objects.checkIndex(code, valid.length)] << k;
                    }
                    out.set(ValueLayout.JAVA_BYTE, b, (byte) acc);
                }
            }
        }
        int acc = 0;
        for (int i = full << 3; i < n; i++) {
            acc |= valid[(int) Objects.checkIndex(codeAt(codes, codeWidth, i), valid.length)] << (i & 7);
        }
        if ((n & 7) != 0) {
            out.set(ValueLayout.JAVA_BYTE, full, (byte) acc);
        }
    }

    private static long codeAt(MemorySegment codes, int codeWidth, long i) {
        return switch (codeWidth) {
            case Byte.BYTES -> Byte.toUnsignedLong(codes.get(ValueLayout.JAVA_BYTE, i));
            case Short.BYTES -> Short.toUnsignedLong(codes.getAtIndex(VortexFormat.LE_SHORT, i));
            case Integer.BYTES -> Integer.toUnsignedLong(codes.getAtIndex(VortexFormat.LE_INT, i));
            default -> codes.getAtIndex(VortexFormat.LE_LONG, i);
        };
    }

    /// Probes the pool bitmap per row, checking every code: the path for a pool larger than
    /// the rows, and the cold re-walk that names an out-of-pool code.
    private static void gatherPerRow(MemorySegment codes, int codeWidth, MemorySegment poolBits, long poolSize,
            long n, MemorySegment out) {
        long acc = 0;
        switch (codeWidth) {
            case Byte.BYTES -> {
                for (long i = 0; i < n; i++) {
                    long code = Byte.toUnsignedLong(codes.get(ValueLayout.JAVA_BYTE, i));
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        out.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
            case Short.BYTES -> {
                for (long i = 0; i < n; i++) {
                    long code = Short.toUnsignedLong(codes.getAtIndex(VortexFormat.LE_SHORT, i));
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        out.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
            case Integer.BYTES -> {
                for (long i = 0; i < n; i++) {
                    long code = Integer.toUnsignedLong(codes.getAtIndex(VortexFormat.LE_INT, i));
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        out.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
            default -> {
                for (long i = 0; i < n; i++) {
                    long code = codes.getAtIndex(VortexFormat.LE_LONG, i);
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        out.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
        }
        if ((n & 7) != 0) {
            out.set(ValueLayout.JAVA_BYTE, n >>> 3, (byte) acc);
        }
    }

    /// The validity bit, 0 or 1, of pool value `code`. Untrusted-input guard: a code outside the
    /// pool fails as [VortexException], never as a raw JDK IndexOutOfBoundsException; unsigned, so
    /// a negative signed 64-bit code fails too.
    private static long poolBit(MemorySegment poolBits, long poolSize, long code) {
        if (Long.compareUnsigned(code, poolSize) >= 0) {
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "code " + code + " out of range for pool validity of length " + poolSize);
        }
        return (poolBits.get(ValueLayout.JAVA_BYTE, code >>> 3) >>> (code & 7)) & 1;
    }
}
