package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoDictMetadata;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.CanonicalArrays;
import io.github.dfa1.vortex.reader.array.DecimalArray;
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
import io.github.dfa1.vortex.reader.array.LazyDecimalArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedBoolArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/// Read-only decoder for `vortex.dict`.
///
/// Every value type decodes lazily: primitives to the `DictXxxArray` carriers, strings to
/// [VarBinArray#ofDict]. Nothing is expanded into a per-row buffer — an `n`-row column over a
/// small pool costs the pool plus the codes, not `n * elemSize`. This is the same shape
/// [io.github.dfa1.vortex.reader.layout.DictLayoutDecoder] produces for the layout-level form
/// of the same dictionary (ADR 0012); the two used to disagree, with this path expanding
/// eagerly (#336).
///
/// Broadcast is preserved rather than special-cased: an undersized codes or values buffer (a
/// `ConstantEncoding` fan-out) is fanned out by the `Materialized*` accessors' own
/// `i % elementCount`, which is where the old `expandXxx` scatter loops got it too. A
/// zero-element child would make that wrap divide by zero, so it is still rejected up front.
public final class DictEncodingDecoder implements EncodingDecoder {

    /// Creates the decoder.
    public DictEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_DICT;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        MemorySegment meta = ctx.metadata();

        // Binary dictionaries share the Utf8 shape (VarBin values + codes); Rust dict-encodes
        // e.g. the `value` child of `vortex.parquet.variant` this way.
        if (ctx.dtype() instanceof DType.Utf8 || ctx.dtype() instanceof DType.Binary) {
            if (ctx.node().children().length == 0) {
                if (meta.byteSize() == 0) {
                    throw new VortexException(EncodingId.VORTEX_DICT, "missing metadata for legacy utf8 dict");
                }
                return decodeUtf8DictLegacy(ctx, meta);
            }
            if (meta.byteSize() == 0) {
                throw new VortexException(EncodingId.VORTEX_DICT, "missing metadata for utf8 dict");
            }
            return decodeUtf8DictProto(ctx, meta);
        }

        if (meta.byteSize() == 0) {
            throw new VortexException(EncodingId.VORTEX_DICT, "missing metadata");
        }

        if (meta.byteSize() == 1) {
            return decodeLegacyJava(ctx, meta.get(ValueLayout.JAVA_BYTE, 0));
        }
        return decodeRustProto(ctx, meta);
    }

    private static Array decodeLegacyJava(DecodeContext ctx, byte codeTypeByte) {
        PType codePType = PType.fromOrdinal(Byte.toUnsignedInt(codeTypeByte));
        PType valPType = valuePType(ctx.dtype());
        long rowCount = ctx.rowCount();
        requireUnsignedCodePType(codePType);

        MemorySegment valuesBuf = ctx.childBuffer(0, 0);

        DType codesDtype = new DType.Primitive(codePType, false);
        MemorySegment codesBuf = ctx.decodeChildSegment(1, codesDtype, rowCount);

        rejectEmptyChildren(rowCount, codesBuf.byteSize(), codePType.byteSize(),
                valuesBuf.byteSize(), valPType.byteSize());

        long poolLength = valuesBuf.byteSize() / valPType.byteSize();
        Array values = MaterializedArrays.of(ctx.dtype(), valPType, poolLength, valuesBuf);
        Array codes = MaterializedArrays.of(codesDtype, codePType, rowCount, codesBuf);
        Array checked = codesInRange(ctx, codes, codePType, null, poolLength, EncodingId.VORTEX_DICT);
        return buildLazyDict(ctx.dtype(), valPType, rowCount, values, checked);
    }

    private static Array decodeRustProto(DecodeContext ctx, MemorySegment metaBuf) {
        ProtoDictMetadata meta;
        try {
            meta = ProtoDictMetadata.decode(metaBuf, 0, metaBuf.byteSize());
        } catch (IOException e) {
            throw new VortexException(EncodingId.VORTEX_DICT, "invalid proto metadata", e);
        }

        PType codePType = PType.fromOrdinal(meta.codes_ptype().value());
        long valuesLen = meta.values_len();
        long rowCount = ctx.rowCount();
        requireUnsignedCodePType(codePType);
        if (ctx.dtype() instanceof DType.Decimal decimal) {
            return decodeDecimal(ctx, decimal, codePType, valuesLen);
        }
        PType valPType = valuePType(ctx.dtype());

        // Row validity mirrors the Rust reference: a DictArray row is null when its CODE
        // is null (codes-side validity child) or when the code points at an invalid pool
        // slot (pool-null representation). Both arrive as MaskedArray children and must
        // be propagated per row, not flattened away (#210).
        DType codesDtype = new DType.Primitive(codePType, ctx.dtype().nullable());
        Array codesArr = ctx.decodeChild(0, codesDtype, rowCount);
        MaskedArray.Unwrapped unwrappedCodes = MaskedArray.unwrap(codesArr);
        Array decodedCodes = unwrappedCodes.inner();
        BoolArray codesValidity = unwrappedCodes.validity();

        Array valuesArr = ctx.decodeChild(1, ctx.dtype(), valuesLen);
        MaskedArray.Unwrapped unwrappedValues = MaskedArray.unwrap(valuesArr);
        Array rawValues = unwrappedValues.inner();
        BoolArray poolValidity = unwrappedValues.validity();

        rejectEmptyChildren(rowCount, physicalBytes(decodedCodes), codePType.byteSize(),
                physicalBytes(rawValues), valPType.byteSize());
        Array rawCodes = codesInRange(ctx, decodedCodes, codePType, codesValidity, rawValues.length(),
                EncodingId.VORTEX_DICT);

        // A floating pool is decoded once, as Rust's dict canonicalizes its values before
        // gathering: a lazy ALP pool re-ran its multiply on every row. An integer pool stays lazy:
        // FoR costs an add a row, and decoding it shifted the gathers' type profile enough to cost
        // the TPC-DS store_sales scan 3.5%.
        Array pool = rawValues instanceof DoubleArray || rawValues instanceof FloatArray
                ? CanonicalArrays.of(rawValues, ctx.arena())
                : rawValues;
        Array values = buildLazyDict(ctx.dtype(), valPType, rowCount, pool, rawCodes);
        BoolArray rowValidity = poolValidity == null
                ? codesValidity
                : rowValidity(ctx, ctx.materialize(rawCodes), codePType, codesValidity, poolValidity, rowCount);
        return rowValidity == null ? values : new MaskedArray(values, rowValidity);
    }

    /// Builds the matching lazy `DictXxxArray` for a primitive dictionary — the same carriers
    /// [io.github.dfa1.vortex.reader.layout.DictLayoutDecoder] builds for the layout-level
    /// form of the same dictionary. Nothing is expanded: `getXxx(i)` resolves
    /// `values[codes[i]]` on access, so an `n`-row column over a small pool costs the pool
    /// plus the codes, not `n * elemSize`.
    ///
    /// @param dtype    logical element type
    /// @param valPType value ptype (selects the carrier)
    /// @param n        logical row count
    /// @param values   dictionary pool, already mask-unwrapped
    /// @param codes    per-row codes, already mask-unwrapped
    /// @return the lazy dict array
    /// Rust 0.95's `DecimalDictScheme` writes a decimal pool, a null as one invalid entry and its
    /// codes never null. The rows are gathered as the dict layout gathers a decimal pool
    /// ([LazyDecimalArray#ofDict]), every code checked against the pool first.
    private static Array decodeDecimal(DecodeContext ctx, DType.Decimal dtype, PType codePType, long valuesLen) {
        long rowCount = ctx.rowCount();
        MaskedArray.Unwrapped codes = MaskedArray.unwrap(
                ctx.decodeChild(0, new DType.Primitive(codePType, dtype.nullable()), rowCount));
        MaskedArray.Unwrapped values = MaskedArray.unwrap(ctx.decodeChild(1, dtype, valuesLen));
        if (!(values.inner() instanceof DecimalArray pool)) {
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "values child is not a decimal array: " + values.inner().getClass().getSimpleName());
        }
        if (rowCount > 0 && pool.length() == 0) {
            throw new VortexException(EncodingId.VORTEX_DICT, "empty decimal pool for " + rowCount + " rows");
        }
        Array codeRows = codesInRange(ctx, codes.inner(), codePType, codes.validity(), pool.length(),
                EncodingId.VORTEX_DICT);
        Array rows = LazyDecimalArray.ofDict(dtype, rowCount, pool, pool.length(), codeRows, ctx.arena());
        BoolArray rowValidity = codes.validity();
        if (values.validity() != null) {
            rowValidity = rowValidity(ctx, ctx.materialize(codeRows), codePType, codes.validity(),
                    values.validity(), rowCount);
        }
        return rowValidity == null ? rows : new MaskedArray(rows, rowValidity);
    }

    private static PType valuePType(DType dtype) {
        if (!(dtype instanceof DType.Primitive p)) {
            throw new VortexException(EncodingId.VORTEX_DICT, "unsupported dict dtype: " + dtype);
        }
        return p.ptype();
    }

    private static Array buildLazyDict(DType dtype, PType valPType, long n, Array values, Array codes) {
        try {
            return switch (valPType) {
                case I64, U64 -> DictLongArray.of(dtype, n, (LongArray) values, codes);
                case I32, U32 -> DictIntArray.of(dtype, n, (IntArray) values, codes);
                case I16, U16 -> DictShortArray.of(dtype, n, (ShortArray) values, codes);
                case I8, U8 -> DictByteArray.of(dtype, n, (ByteArray) values, codes);
                case F64 -> DictDoubleArray.of(dtype, n, (DoubleArray) values, codes);
                case F32 -> DictFloatArray.of(dtype, n, (FloatArray) values, codes);
                case F16 -> DictFloat16Array.of(dtype, n, (Float16Array) values, codes);
            };
        } catch (ClassCastException e) {
            // The values child is untrusted and may decode to any Array family regardless of
            // the declared dtype; a raw ClassCastException would violate ADR 0003.
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "values child is not a " + valPType + " array: " + values.getClass().getSimpleName(), e);
        }
    }

    /// Rejects a codes ptype the format does not allow. Codes are unsigned indices into the
    /// pool, so only `U8`/`U16`/`U32` are legal — the eager expansion enforced this through the
    /// `expandU8`/`expandU16`/`expandU32` switch it dispatched on, and the lazy carriers would
    /// otherwise accept a signed or `U64` codes child that no writer emits.
    ///
    /// @param codePType codes ptype from the metadata
    private static void requireUnsignedCodePType(PType codePType) {
        switch (codePType) {
            case U8, U16, U32 -> {
                // legal
            }
            default -> throw new VortexException(EncodingId.VORTEX_DICT, "unexpected code type: " + codePType);
        }
    }

    /// Checks the codes against the values pool at decode, and returns the codes to gather with.
    ///
    /// A lazy carrier resolves codes at scan time, where an out-of-range code would surface as a
    /// raw `IndexOutOfBoundsException` rather than a [VortexException] (ADR 0003), and far from
    /// the malformed file; so the check runs here.
    ///
    /// Only a valid row's code must index the pool: Rust's `take` zeroes the codes of null rows
    /// (`fill_null(0)`) before it bounds-checks the rest. The common case is one pass with no
    /// allocation: the largest code ([#maxCode], SIMD over a backing segment, only the physical
    /// elements of a broadcast), compared once. Only when it is out of range are the rows walked:
    /// a valid row's out-of-range code fails, and a null row's is zeroed in an `n`-row copy that
    /// the caller gathers with instead, so no later gather looks it up. Shared with
    /// [AlpRdEncodingDecoder], whose left-parts codes index its dictionary the same way.
    ///
    /// @param ctx        decode context, for the copy's allocation
    /// @param codes      per-row codes, mask-unwrapped
    /// @param codePType  the codes' unsigned ptype
    /// @param validity   the rows' validity, `null` when every row is valid
    /// @param poolLength number of entries in the values pool
    /// @param encoding   the encoding the codes belong to, for the message
    /// @return `codes`, or a copy with the null rows' out-of-range codes zeroed
    static Array codesInRange(DecodeContext ctx, Array codes, PType codePType, BoolArray validity,
            long poolLength, EncodingId encoding) {
        long n = codes.length();
        if (n == 0) {
            return codes;
        }
        long max = maxCode(codes, codePType, encoding);
        if (Long.compareUnsigned(max, poolLength) < 0) {
            return codes;
        }
        if (validity == null) {
            throw codeOutOfRange(encoding, max, poolLength);
        }
        // One loop per width (AGENTS.md hot-loop rule): a writer that leaves garbage under its
        // nulls sends every chunk down this path.
        int width = codePType.byteSize();
        MemorySegment zeroed = ctx.arena().allocate(n * width, width);
        switch (codes) {
            case ByteArray a -> {
                for (long i = 0; i < n; i++) {
                    long code = kept(Byte.toUnsignedLong(a.getByte(i)), validity, i, poolLength, encoding);
                    zeroed.set(ValueLayout.JAVA_BYTE, i, (byte) code);
                }
            }
            case ShortArray a -> {
                for (long i = 0; i < n; i++) {
                    long code = kept(Short.toUnsignedLong(a.getShort(i)), validity, i, poolLength, encoding);
                    zeroed.setAtIndex(VortexFormat.LE_SHORT, i, (short) code);
                }
            }
            case IntArray a -> {
                for (long i = 0; i < n; i++) {
                    long code = kept(Integer.toUnsignedLong(a.getInt(i)), validity, i, poolLength, encoding);
                    zeroed.setAtIndex(VortexFormat.LE_INT, i, (int) code);
                }
            }
            default -> throw new VortexException(encoding,
                    "unsupported codes array type: " + codes.getClass().getSimpleName());
        }
        return MaterializedArrays.of(new DType.Primitive(codePType, false), codePType, n, zeroed);
    }

    /// Row `i`'s code as [#codesInRange] keeps it: `0` for a null row, else the code, which must
    /// index the pool.
    private static long kept(long code, BoolArray validity, long i, long poolLength, EncodingId encoding) {
        if (!validity.getBoolean(i)) {
            return 0;
        }
        if (code >= poolLength) {
            throw codeOutOfRange(encoding, code, poolLength);
        }
        return code;
    }

    private static VortexException codeOutOfRange(EncodingId encoding, long code, long poolLength) {
        return new VortexException(encoding, "code " + Long.toUnsignedString(code)
                + " out of range for a values pool of " + poolLength + " element(s)");
    }

    /// The largest of `codes`, zero-extended: SIMD over a backing segment (only its physical
    /// elements when it is a broadcast), else each lazy array's own sequential walk.
    ///
    /// @param codes     per-row codes, `U8`, `U16` or `U32`
    /// @param codePType the codes' unsigned ptype
    /// @param encoding  the encoding the codes belong to, for the message
    /// @return the largest code, `0` for no codes
    private static long maxCode(Array codes, PType codePType, EncodingId encoding) {
        long n = codes.length();
        Optional<MemorySegment> segment = codes.segmentIfPresent();
        if (segment.isPresent()) {
            return SimdOperationsSupport.preferred().maxUnsigned(segment.get(),
                    Math.min(n, segment.get().byteSize() / codePType.byteSize()), codePType);
        }
        // Walks lazy codes (run-end, sparse, ...) through their own sequential forEach: indexed access
        // re-resolves every row, a binary search per row for run-end codes.
        long[] max = {0};
        switch (codes) {
            case ByteArray ba -> ba.forEachByte(c -> max[0] = Math.max(max[0], Byte.toUnsignedLong(c)));
            case ShortArray sa -> sa.forEachShort(c -> max[0] = Math.max(max[0], Short.toUnsignedLong(c)));
            case IntArray ia -> ia.forEachInt(c -> max[0] = Math.max(max[0], Integer.toUnsignedLong(c)));
            default -> throw new VortexException(encoding,
                    "unsupported codes array type: " + codes.getClass().getSimpleName());
        }
        return max[0];
    }

    /// Rejects a child with no elements at all while the metadata claims rows.
    ///
    /// The `Materialized*` accessors deliberately broadcast an undersized buffer with
    /// `i % elementCount` (the `ConstantEncoding` fan-out), which a zero-element buffer turns
    /// into a divide-by-zero — an `ArithmeticException`, not a [VortexException] (ADR 0003).
    /// The eager expansion rejected the same shape up front; the lazy carriers need it just
    /// as much, since the division moves to scan time rather than disappearing.
    ///
    /// @param rowCount       logical row count
    /// @param codesBytes     physical bytes behind the codes child, or `-1` when unknown
    /// @param codeWidth      code element width
    /// @param valuesBytes    physical bytes behind the values child, or `-1` when unknown
    /// @param valueWidth     value element width
    private static void rejectEmptyChildren(long rowCount, long codesBytes, int codeWidth,
            long valuesBytes, int valueWidth) {
        boolean codesEmpty = codesBytes >= 0 && codesBytes < codeWidth;
        boolean valuesEmpty = valuesBytes >= 0 && valuesBytes < valueWidth;
        if (rowCount > 0 && (codesEmpty || valuesEmpty)) {
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "empty dict child for " + rowCount + " rows (codes=" + codesBytes
                            + " bytes, values=" + valuesBytes + " bytes)");
        }
    }

    /// Physical byte size behind `array`, or `-1` when it has no single backing segment
    /// (a lazy child, whose own decoder already enforced its length).
    ///
    /// @param array the child array
    /// @return backing byte size, or `-1` when not segment-backed
    private static long physicalBytes(Array array) {
        return array.segmentIfPresent().map(MemorySegment::byteSize).orElse(-1L);
    }


    /// Combines codes-side and pool-side validity into per-row validity: row `i` is
    /// valid iff its code is valid and the pool slot the code references is valid.
    /// Returns `null` when neither side carries validity (all rows valid), and the
    /// codes-side mask unchanged when the pool is all-valid (it is already per-row).
    /// Output is bit-packed LSB-first ([MaterializedBoolArray] layout), assembled by
    /// [DictValidity#rowBits]; a constant codes child needs only its one code's pool bit.
    ///
    /// @param ctx           decode context (allocation arena)
    /// @param codesBuf      decoded raw codes buffer
    /// @param codePType     unsigned code ptype (U8/U16/U32)
    /// @param codesValidity per-row validity from the codes child, or `null`
    /// @param poolValidity  validity of the values pool, or `null`
    /// @param rowCount      logical row count
    /// @return a bit-packed row validity array of `rowCount` bits, or `null` when all valid
    private static BoolArray rowValidity(DecodeContext ctx, MemorySegment codesBuf, PType codePType,
            BoolArray codesValidity, BoolArray poolValidity, long rowCount) {
        if (poolValidity == null) {
            return codesValidity;
        }
        int width = codePType.byteSize();
        MemorySegment poolBits = poolValidity.materialize(ctx.arena());
        if (SegmentBroadcast.capacity(codesBuf, width, rowCount) < rowCount) {
            // a constant codes child (the only shape shorter than the rows): every row selects the
            // same pool value, so the rows are the codes' own validity if it is valid, else all null
            MemorySegment first = DictValidity.rowBits(ctx.arena(), codesBuf, width, poolBits,
                    poolValidity.length(), null, 1);
            if ((first.get(ValueLayout.JAVA_BYTE, 0) & 1) != 0) {
                return codesValidity;
            }
            return new MaterializedBoolArray(DTypes.BOOL, rowCount,
                    ctx.arena().allocate((rowCount + 7) >>> 3).asReadOnly());
        }
        MemorySegment codesBits = codesValidity == null ? null : codesValidity.materialize(ctx.arena());
        MemorySegment bits = DictValidity.rowBits(ctx.arena(), codesBuf, width, poolBits, poolValidity.length(),
                codesBits, rowCount);
        return new MaterializedBoolArray(DTypes.BOOL, rowCount, bits.asReadOnly());
    }

    private static Array decodeUtf8DictLegacy(DecodeContext ctx, MemorySegment meta) {
        PType codePType = PType.fromOrdinal(Byte.toUnsignedInt(meta.get(ValueLayout.JAVA_BYTE, 0)));
        long n = ctx.rowCount();

        MemorySegment dictBytes = ctx.buffer(0);
        MemorySegment dictOffsets = ctx.buffer(1);
        MemorySegment codes = ctx.buffer(2);

        return VarBinArray.ofDict(ctx.dtype(), n,
                dictBytes, dictOffsets, PType.I64,
                codes, codePType);
    }

    private static Array decodeUtf8DictProto(DecodeContext ctx, MemorySegment metaBuf) {
        ProtoDictMetadata meta;
        try {
            meta = ProtoDictMetadata.decode(metaBuf, 0, metaBuf.byteSize());
        } catch (IOException e) {
            throw new VortexException(EncodingId.VORTEX_DICT, "invalid utf8 dict proto metadata", e);
        }
        PType codePType = PType.fromOrdinal(meta.codes_ptype().value());
        long dictSize = meta.values_len();
        long n = ctx.rowCount();

        // Same two null representations as the primitive path (#210): codes-side
        // validity and/or an invalid pool slot referenced by null rows.
        DType codesDtype = new DType.Primitive(codePType, ctx.dtype().nullable());
        Array codesArr = ctx.decodeChild(0, codesDtype, n);
        MaskedArray.Unwrapped unwrappedCodes = MaskedArray.unwrap(codesArr);
        BoolArray codesValidity = unwrappedCodes.validity();

        Array valuesDecoded = ctx.decodeChild(1, ctx.dtype(), dictSize);
        MaskedArray.Unwrapped unwrappedValues = MaskedArray.unwrap(valuesDecoded);
        BoolArray poolValidity = unwrappedValues.validity();
        VarBinArray valuesArr = (VarBinArray) unwrappedValues.inner();
        VarBinOffsetArray dictValues = VarBinArray.toOffsetMode(valuesArr, ctx.arena());
        Array rawCodes = codesInRange(ctx, unwrappedCodes.inner(), codePType, codesValidity, dictValues.length(),
                EncodingId.VORTEX_DICT);
        MemorySegment codesBuf = ctx.materialize(rawCodes);

        BoolArray rowValidity = rowValidity(ctx, codesBuf, codePType, codesValidity, poolValidity, n);
        // Carry the offsets ptype that `dictValues` actually materialized. `toOffsetMode`
        // only builds fresh I64 offsets on its slow path; on the fast path it returns the
        // decoded values array unchanged, keeping its own ptype (e.g. FSST decompresses to
        // I32 offsets). Hardcoding I64 here made the VarBinDictArray carrier disagree with its
        // buffer width (4-byte stride read as 8) and threw IOOBE — see #215.
        Array dict = VarBinArray.ofDict(ctx.dtype(), n,
                dictValues.bytesSegment(), dictValues.offsetsSegment(), dictValues.offsetsPtype(),
                codesBuf, codePType);
        return rowValidity == null ? dict : new MaskedArray(dict, rowValidity);
    }

}
