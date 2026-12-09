package io.github.dfa1.vortex.reader.layout;

import static io.github.dfa1.vortex.core.io.VortexFormat.LE_INT;
import static io.github.dfa1.vortex.core.io.VortexFormat.LE_LONG;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.LayoutId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.CanonicalArrays;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.DecimalArray;
import io.github.dfa1.vortex.reader.array.LazyDecimalArray;
import io.github.dfa1.vortex.reader.array.DictByteArray;
import io.github.dfa1.vortex.reader.array.DictDoubleArray;
import io.github.dfa1.vortex.reader.array.DictFloat16Array;
import io.github.dfa1.vortex.reader.array.DictFloatArray;
import io.github.dfa1.vortex.reader.array.DictIntArray;
import io.github.dfa1.vortex.reader.array.DictLongArray;
import io.github.dfa1.vortex.reader.array.DictShortArray;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.Float16Array;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedBoolArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinConstantArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/// Built-in decoder for the `vortex.dict` layout — a low-cardinality column stored as dictionary
/// values plus per-row codes. Both supported pool shapes decode lazily: a VarBin-shaped pool
/// (Utf8, Binary, or a VarBin-backed extension dtype) resolves through `VarBinDictArray`, a
/// primitive pool through the matching `DictXxxArray`. Nothing is expanded per row.
final class DictLayoutDecoder implements LayoutDecoder {

    @Override
    public LayoutId layoutId() {
        return LayoutId.DICT;
    }

    @Override
    public Array decode(LayoutDecodeContext ctx, Layout dictLayout, DType dtype) {
        SegmentAllocator arena = ctx.arena();
        PType codesPType = dictLayout.dictCodesDType(dtype).ptype();

        // child[0] = values layout; child[1] = codes layout
        if (dictLayout.children().size() < 2) {
            // Untrusted input: a malformed dict layout may carry any child count.
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "expected 2 children (values, codes), got " + dictLayout.children().size());
        }
        Layout valuesLayout = dictLayout.children().get(0);
        Layout codesLayout = dictLayout.children().get(1);
        long n = codesLayout.rowCount();

        Array values = ctx.decodeChild(valuesLayout, dtype);
        Array codes = ctx.decodeChild(codesLayout, new DType.Primitive(codesPType, false));

        // VarBin (string) dict: ofDict returns the lazy VarBinDictArray record (no eager
        // expansion into per-row offsets/bytes). Unwrap a masked (nullable) codes/values child so
        // the dict carrier sees the raw payload; the row-level validity is re-applied by wrapping
        // the result below. This mirrors the primitive path (buildLazyDictPrimitive) and is the
        // shape a nullable global-dict Utf8 column produces (masked codes + non-nullable pool).
        BoolArray poolValidity = values instanceof MaskedArray mv ? mv.validity() : null;
        Array valuesData = values instanceof MaskedArray mv ? mv.inner() : values;
        BoolArray codesValidity = codes instanceof MaskedArray mc ? mc.validity() : null;
        Array codesData = codes instanceof MaskedArray mc ? mc.inner() : codes;
        boolean decimal = dtype instanceof DType.Decimal && valuesData instanceof DecimalArray;
        if (valuesData instanceof VarBinArray || decimal) {
            // Zip-bomb guard: read the codes as a segment so we can validate the buffer
            // before building the dict carrier. For direct-mapped encodings (e.g.
            // vortex.primitive), the codes buffer is mmap-bounded and can be much smaller
            // than the claimed rowCount. Full-decode encodings (e.g. bitpacked) already
            // wrote n * elemBytes to the arena during decodeChild above, so their buffer
            // matches n.
            // Canonical first: a segment-backed codes array comes back unchanged (the same buffer the
            // guard below must see), a lazy one is decoded once for both the guard and the gather.
            Array flatCodes = CanonicalArrays.of(codesData, arena);
            MemorySegment codesSeg = flatCodes.materialize(arena);
            long bufferCodes = codesSeg.byteSize() / codesPType.byteSize();
            if (bufferCodes < n) {
                throw new VortexException(EncodingId.VORTEX_DICT,
                        "dict codes: layout row_count=" + n + " exceeds buffer capacity=" + bufferCodes);
            }
            Array dict;
            if (valuesData instanceof DecimalArray pool) {
                // Rust 0.95 dict-encodes decimals too. Every code is checked against the pool
                // here: the gather copies by code, with no carrier left to catch one on access.
                long poolExtent = checkedPoolExtent(codesSeg, codesPType, n, pool.length());
                dict = LazyDecimalArray.ofDict(dtype, n, pool, poolExtent, flatCodes, arena);
            } else {
                dict = buildLazyDictVarBin(dtype, n, (VarBinArray) valuesData, codesSeg, codesPType, arena);
            }
            if (poolValidity == null && codesValidity == null) {
                return dict;
            }
            if (poolValidity == null) {
                return new MaskedArray(dict, codesValidity);
            }
            return new MaskedArray(dict, gatherRowValidity(flatCodes, codesValidity, poolValidity, n, arena));
        }
        if (dtype instanceof DType.Primitive pDtype) {
            // Zip-bomb guard (lazy path): the codes Array has already been decoded above;
            // its length() reflects the claimed rowCount but its backing buffer may be
            // mmap-bounded. Validate by inspecting the underlying segment without forcing
            // materialization of non-segment-backed codes (lazy variants).
            validateDictCodesCapacity(codes, codesPType, n);
            return buildLazyDictPrimitive(pDtype, n, values, codes, arena);
        }
        // Neither VarBin- nor primitive-shaped: no lazy dict carrier exists for this pool — e.g.
        // a dict-encoded FixedSizeList-backed extension such as vortex.uuid. Untrusted input can
        // also reach here with an arbitrary child encoding, so reject rather than blindly casting
        // (a raw ClassCastException would break the security contract).
        throw new VortexException(EncodingId.VORTEX_DICT, "unsupported dict values shape: "
                + valuesData.getClass().getSimpleName() + " for dtype "
                + dtype.getClass().getSimpleName());
    }

    /// Builds the lazy carrier for a VarBin-shaped dictionary — Utf8, Binary, or any
    /// VarBin-backed extension dtype (#341). No row is ever expanded: rows resolve through
    /// their code on access.
    ///
    /// Only [VarBinOffsetArray] is directly indexable by code, so any other pool shape has to
    /// be walked entry by entry to become one. That walk is bounded by the codes, not by the
    /// pool's own `length()`: shapes that carry no per-entry storage report whatever length
    /// the file declares (a `vortex.constant` pool a few hundred bytes long can claim 2^40
    /// entries), and normalizing that claim would allocate until the reader dies. The codes
    /// buffer is the one bound the file must physically back, and it has already been checked
    /// to hold `n` entries by the caller.
    ///
    /// @param dtype      logical dtype of the column
    /// @param n          logical row count
    /// @param values     the decoded values pool, mask already unwrapped
    /// @param codesSeg   per-row codes into `values`
    /// @param codesPType physical type of the codes
    /// @param arena      allocator for a normalized pool, when one is needed
    /// @return a lazy `VarBinDictArray`, or a `VarBinConstantArray` when the pool holds a
    ///         single broadcast value
    private static Array buildLazyDictVarBin(DType dtype, long n, VarBinArray values,
            MemorySegment codesSeg, PType codesPType, SegmentAllocator arena) {
        if (values instanceof VarBinOffsetArray flat) {
            // The common Utf8/Binary dict: already bytes-plus-offsets, so nothing is walked or
            // copied and an out-of-pool code is caught by the carrier on access.
            return VarBinArray.ofDict(dtype, n, flat.bytesSegment(), flat.offsetsSegment(),
                    flat.offsetsPtype(), codesSeg, codesPType);
        }
        if (values instanceof VarBinConstantArray constant) {
            // A `vortex.constant` pool holds one distinct value broadcast across its entries,
            // so every in-range code resolves to the same bytes and the dict collapses to that
            // constant — O(1), no pool walk, no allocation whatever length the pool claims. No
            // carrier is left to catch a code past the pool on access, so every code is checked.
            checkedPoolExtent(codesSeg, codesPType, n, values.length());
            return new VarBinConstantArray(dtype, n, constant.bytes());
        }
        // Remaining shapes (FSST, StringView, chunked, run-end, sparse, sliced pools) are walked.
        // A pool no longer than the codes is walked whole, which the codes bound as well as reading
        // every code would; a longer one only up to the highest entry a code reaches. A code past
        // the walked pool is caught by the carrier on access, as for a flat pool.
        long poolExtent = values.length() <= n
                ? values.length()
                : checkedPoolExtent(codesSeg, codesPType, n, values.length());
        VarBinOffsetArray pool = VarBinArray.toOffsetMode(values.limited(poolExtent), arena);
        return VarBinArray.ofDict(dtype, n, pool.bytesSegment(), pool.offsetsSegment(),
                pool.offsetsPtype(), codesSeg, codesPType);
    }

    /// Values-side bounds guard: validates every per-row code against the values pool and
    /// returns how many pool entries the codes can actually reach.
    ///
    /// The codes-side guard in [#decode(LayoutDecodeContext, Layout, DType)] has no values-side
    /// analogue, because a pool's `length()` is a claim rather than a measurement for the shapes
    /// with no per-entry storage. Reading the codes bounds the pool by something the file must
    /// physically contain. Runs only for a constant pool or one longer than the codes, so the
    /// common dict path pays nothing; the ptype dispatch is hoisted out of the loop (AGENTS.md
    /// hot-loop rule) and the range test is a single check on the reduced min/max rather than one
    /// per row.
    ///
    /// @param codesSeg   per-row codes, already checked to hold at least `n` entries
    /// @param codesPType physical type of the codes
    /// @param n          logical row count
    /// @param poolLength number of entries the values pool claims to hold
    /// @return `maxCode + 1`, in `[0, poolLength]`; `0` when there are no rows
    /// @throws VortexException if any code is negative or outside the pool
    private static long checkedPoolExtent(MemorySegment codesSeg, PType codesPType, long n,
            long poolLength) {
        long max = -1;
        long min = 0;
        switch (codesPType) {
            // An unsigned code past Long.MAX_VALUE reads back negative, which the min test rejects: it
            // is out of range for any pool a file can actually hold anyway.
            case U8, U16, U32, U64 -> {
                if (n > 0) {
                    long largest = SimdOperationsSupport.preferred().maxUnsigned(codesSeg, n, codesPType);
                    max = Math.max(largest, 0L);
                    min = Math.min(largest, 0L);
                }
            }
            case I32 -> {
                for (long i = 0; i < n; i++) {
                    long code = codesSeg.getAtIndex(LE_INT, i);
                    max = Math.max(max, code);
                    min = Math.min(min, code);
                }
            }
            case I64 -> {
                for (long i = 0; i < n; i++) {
                    long code = codesSeg.getAtIndex(LE_LONG, i);
                    max = Math.max(max, code);
                    min = Math.min(min, code);
                }
            }
            default -> throw new VortexException(EncodingId.VORTEX_DICT,
                    "layout: unsupported codes ptype: " + codesPType);
        }
        if (min < 0 || max >= poolLength) {
            throw new VortexException(EncodingId.VORTEX_DICT, "layout: dict code "
                    + (min < 0 ? min : max) + " out of range for a values pool of "
                    + poolLength + " entries");
        }
        return max + 1;
    }

    /// Lazy-path zip-bomb guard. Inspects `codes`'s primary segment when available
    /// (segment-backed encodings can be mmap-bounded and undersized); skips validation
    /// for non-segment variants whose own decoder has already enforced length.
    ///
    /// @param codes      the decoded codes array
    /// @param codesPType code ptype reported by the dict layout metadata
    /// @param n          claimed dict row count
    private static void validateDictCodesCapacity(Array codes, PType codesPType, long n) {
        Optional<MemorySegment> maybeSeg = codes.segmentIfPresent();
        if (maybeSeg.isEmpty()) {
            return;
        }
        long bufferCodes = maybeSeg.get().byteSize() / codesPType.byteSize();
        if (bufferCodes < n) {
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "dict codes: layout row_count=" + n + " exceeds buffer capacity=" + bufferCodes);
        }
    }

    /// Builds the matching `DictXxxArray` for a primitive dictionary.
    ///
    /// Row validity mirrors the Rust reference (#210): a dict row is null when its CODE
    /// is null (codes child arrives as a [MaskedArray]) or when the code points at an
    /// invalid pool slot (nullable values pool arrives as a [MaskedArray]). Both masks
    /// must be propagated to per-row validity — dropping either silently un-nulls rows.
    ///
    /// @param dtype  primitive logical type of dict values
    /// @param n      total logical row count
    /// @param values dictionary values
    /// @param codes  per-row codes into `values`
    /// @param arena  allocator for the gathered row-validity bitmap
    /// @return a lazy `DictXxxArray` matching the value ptype, wrapped in a
    ///         [MaskedArray] when either side carries validity
    private static Array buildLazyDictPrimitive(DType.Primitive dtype, long n, Array values, Array codes,
            SegmentAllocator arena) {
        BoolArray poolValidity = values instanceof MaskedArray mv ? mv.validity() : null;
        Array valuesData = values instanceof MaskedArray mv ? mv.inner() : values;
        BoolArray codesValidity = codes instanceof MaskedArray mc ? mc.validity() : null;
        Array lazyCodes = codes instanceof MaskedArray mc ? mc.inner() : codes;
        // The pool-validity gather reads every code by index: decode lazy codes once up front so it
        // (and the dict's own materialize) never re-resolves run-end or sparse codes per row.
        Array codesData = poolValidity == null ? lazyCodes : CanonicalArrays.of(lazyCodes, arena);
        PType ptype = dtype.ptype();
        Array dict = switch (ptype) {
            case I64, U64 -> DictLongArray.of(dtype, n, (LongArray) valuesData, codesData);
            case I32, U32 -> DictIntArray.of(dtype, n, (IntArray) valuesData, codesData);
            case I16, U16 -> DictShortArray.of(dtype, n, (ShortArray) valuesData, codesData);
            case I8, U8 -> DictByteArray.of(dtype, n, (ByteArray) valuesData, codesData);
            case F64 -> DictDoubleArray.of(dtype, n, (DoubleArray) valuesData, codesData);
            case F32 -> DictFloatArray.of(dtype, n, (FloatArray) valuesData, codesData);
            case F16 -> DictFloat16Array.of(dtype, n, (Float16Array) valuesData, codesData);
        };
        if (poolValidity == null && codesValidity == null) {
            return dict;
        }
        if (poolValidity == null) {
            return new MaskedArray(dict, codesValidity);
        }
        return new MaskedArray(dict, gatherRowValidity(codesData, codesValidity, poolValidity, n, arena));
    }

    /// Combines codes-side and pool-side validity per row: row `i` is valid iff its code
    /// is valid and the pool slot the code references is valid. Bit-packed LSB-first
    /// ([MaterializedBoolArray] layout).
    ///
    /// @param codes         raw per-row codes
    /// @param codesValidity per-row validity from the codes side, or `null`
    /// @param poolValidity  validity of the values pool
    /// @param n             logical row count
    /// @param arena         allocator for the bitmap
    /// @return a bit-packed row validity array of `n` bits
    private static BoolArray gatherRowValidity(Array codes, BoolArray codesValidity, BoolArray poolValidity,
            long n, SegmentAllocator arena) {
        int width = switch (codes) {
            case ByteArray _ -> Byte.BYTES;
            case ShortArray _ -> Short.BYTES;
            case IntArray _ -> Integer.BYTES;
            case LongArray _ -> Long.BYTES;
            default -> throw new VortexException(EncodingId.VORTEX_DICT,
                    "layout: invalid codes type: " + codes.getClass().getSimpleName());
        };
        // the callers canonicalize the codes, so this is their buffer; anything else is materialized once
        MemorySegment flat = codes.segmentIfPresent().orElseGet(() -> codes.materialize(arena));
        if (flat.byteSize() < n * width) {
            throw new VortexException(EncodingId.VORTEX_DICT, "layout: codes of " + flat.byteSize()
                    + " bytes cover fewer than " + n + " rows");
        }
        MemorySegment bits = arena.allocate((n + 7) >>> 3);
        gatherPoolBits(flat, width, poolValidity.materialize(arena), poolValidity.length(), n, bits);
        if (codesValidity != null) {
            // a row is valid only when its code is too: AND the codes' bitmap in, a byte at a time
            MemorySegment rowBits = codesValidity.materialize(arena);
            long bytes = bits.byteSize();
            if (rowBits.byteSize() < bytes) {
                throw new VortexException(EncodingId.VORTEX_DICT, "layout: codes validity of "
                        + rowBits.byteSize() + " bytes covers fewer than " + n + " rows");
            }
            for (long b = 0; b < bytes; b++) {
                bits.set(ValueLayout.JAVA_BYTE, b,
                        (byte) (bits.get(ValueLayout.JAVA_BYTE, b) & rowBits.get(ValueLayout.JAVA_BYTE, b)));
            }
        }
        return new MaterializedBoolArray(DTypes.BOOL, n, bits.asReadOnly());
    }

    /// Sets bit `i` of `bits` to the pool validity bit code `i` selects, reading the codes from their
    /// flat segment with one loop per code width and assembling each output byte in a register:
    /// measured on TPC-DS `store_sales`, where it was 13% of a full scan as a per-row pattern switch,
    /// two virtual `getBoolean` calls and a read-modify-write of the output byte.
    private static void gatherPoolBits(MemorySegment codes, int width, MemorySegment poolBits, long poolSize, long n,
                                       MemorySegment bits) {
        if (poolBits.byteSize() < (poolSize + 7) >>> 3) {
            throw new VortexException(EncodingId.VORTEX_DICT, "layout: pool validity of "
                    + poolBits.byteSize() + " bytes covers fewer than " + poolSize + " values");
        }
        long acc = 0;
        switch (width) {
            case Byte.BYTES -> {
                for (long i = 0; i < n; i++) {
                    long code = Byte.toUnsignedLong(codes.get(ValueLayout.JAVA_BYTE, i));
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        bits.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
            case Short.BYTES -> {
                for (long i = 0; i < n; i++) {
                    long code = Short.toUnsignedLong(codes.getAtIndex(VortexFormat.LE_SHORT, i));
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        bits.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
            case Integer.BYTES -> {
                for (long i = 0; i < n; i++) {
                    long code = Integer.toUnsignedLong(codes.getAtIndex(LE_INT, i));
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        bits.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
            default -> {
                for (long i = 0; i < n; i++) {
                    long code = codes.getAtIndex(LE_LONG, i);
                    acc |= poolBit(poolBits, poolSize, code) << (i & 7);
                    if ((i & 7) == 7) {
                        bits.set(ValueLayout.JAVA_BYTE, i >>> 3, (byte) acc);
                        acc = 0;
                    }
                }
            }
        }
        if ((n & 7) != 0) {
            bits.set(ValueLayout.JAVA_BYTE, n >>> 3, (byte) acc);
        }
    }

    /// The validity bit, 0 or 1, of pool value `code`.
    private static long poolBit(MemorySegment poolBits, long poolSize, long code) {
        // Untrusted-input guard: codes outside the pool must fail as VortexException, never as a
        // raw JDK IndexOutOfBoundsException. Unsigned, so a negative signed 64-bit code fails too.
        if (Long.compareUnsigned(code, poolSize) >= 0) {
            throw outOfPool(code, poolSize);
        }
        return (poolBits.get(ValueLayout.JAVA_BYTE, code >>> 3) >>> (code & 7)) & 1;
    }

    private static VortexException outOfPool(long code, long poolSize) {
        return new VortexException(EncodingId.VORTEX_DICT,
                "layout: code " + code + " out of range for pool validity of length " + poolSize);
    }
}
