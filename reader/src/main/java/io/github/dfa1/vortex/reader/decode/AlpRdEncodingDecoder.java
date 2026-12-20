package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.proto.ProtoALPRDMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LazyAlpRdDoubleArray;
import io.github.dfa1.vortex.reader.array.LazyAlpRdFloatArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.MaterializedShortArray;
import io.github.dfa1.vortex.reader.array.ShortArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/// Read-only decoder for `vortex.alprd`.
public final class AlpRdEncodingDecoder implements EncodingDecoder {

    /// Rust's `alp::MAX_DICT_SIZE`, the most entries a left-parts dictionary may hold.
    private static final int MAX_DICT_SIZE = 8;

    /// Creates the decoder.
    public AlpRdEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_ALPRD;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        ProtoALPRDMetadata meta = parseMeta(ctx);

        if (!(ctx.dtype() instanceof DType.Primitive p)) {
            throw new VortexException(EncodingId.VORTEX_ALPRD,
                    "expected primitive dtype, got " + ctx.dtype());
        }

        PType leftPartsPtype = PType.fromOrdinal(meta.left_parts_ptype().value());
        if (leftPartsPtype != PType.U16) {
            throw new VortexException(EncodingId.VORTEX_ALPRD,
                    "unsupported left_parts_ptype " + leftPartsPtype + " (#249)");
        }

        PType ptype = p.ptype();
        int floatBits = switch (ptype) {
            case F64 -> Double.SIZE;
            case F32 -> Float.SIZE;
            default -> throw new VortexException(EncodingId.VORTEX_ALPRD, "unsupported dtype " + ptype);
        };
        int rightBitWidth = meta.right_bit_width();
        short[] dict = dictionary(meta, floatBits);
        long n = ctx.rowCount();

        // Validity mirrors the Rust reference: an ALP-RD array's validity IS its
        // left_parts child's validity. Decode the child as an Array so a nullable
        // left_parts surfaces its MaskedArray; capture the mask and re-wrap the decoded
        // result rather than flattening it (which silently dropped nulls — #234).
        Array leftRaw = ctx.decodeChild(0, DTypes.U16, n);
        MaskedArray.Unwrapped unwrapped = MaskedArray.unwrap(leftRaw);
        ShortArray leftArr = checkLeftCodes(ctx, (ShortArray) unwrapped.inner(), unwrapped.validity(), n,
                dict.length);
        if (dict.length == 0) {
            // Every row is null (checkLeftCodes) and its code zeroed; a one-entry table keeps the
            // lazy array's lookup of those rows in bounds.
            dict = new short[1];
        }

        Patches patches = decodePatches(ctx, meta.patches());

        Array decoded = switch (ptype) {
            case F64 -> {
                Array rightRaw = ctx.decodeChild(1, DTypes.U64, n);
                LongArray rightArr = (LongArray) MaskedArray.innerOrSelf(rightRaw);
                yield new LazyAlpRdDoubleArray(ctx.dtype(), n, dict, rightBitWidth,
                        leftArr, rightArr, patches.indices, patches.leftValues, patches.offset);
            }
            case F32 -> {
                Array rightRaw = ctx.decodeChild(1, DTypes.U32, n);
                IntArray rightArr = (IntArray) MaskedArray.innerOrSelf(rightRaw);
                yield new LazyAlpRdFloatArray(ctx.dtype(), n, dict, rightBitWidth,
                        leftArr, rightArr, patches.indices, patches.leftValues, patches.offset);
            }
            default -> throw new VortexException(EncodingId.VORTEX_ALPRD, "unsupported dtype " + ptype);
        };
        return MaskedArray.wrapIfPresent(decoded, unwrapped.validity());
    }

    /// The left-parts dictionary, checked as Rust 0.97's `ALPRD` deserialize and `validate` do: the
    /// metadata is untrusted, so `dict_len` stays within the stored entries and `MAX_DICT_SIZE`,
    /// `right_bit_width` leaves the left part 1 to 16 bits, and every entry fits in it.
    private static short[] dictionary(ProtoALPRDMetadata meta, int floatBits) {
        int dictLen = meta.dict_len();
        int stored = meta.dict().size();
        if (dictLen < 0 || dictLen > stored) {
            throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD dictionary length "
                    + Integer.toUnsignedString(dictLen) + " exceeds the " + stored + " stored entries");
        }
        if (dictLen > MAX_DICT_SIZE) {
            throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD dictionary holds " + dictLen
                    + " entries, more than MAX_DICT_SIZE (" + MAX_DICT_SIZE + ")");
        }
        int rightBitWidth = meta.right_bit_width();
        if (rightBitWidth < 0 || rightBitWidth >= floatBits) {
            throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD right_bit_width "
                    + Integer.toUnsignedString(rightBitWidth) + " must be below the " + floatBits + "-bit float width");
        }
        int leftBits = floatBits - rightBitWidth;
        if (leftBits > Short.SIZE) {
            throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD right_bit_width " + rightBitWidth
                    + " leaves more than 16 bits for the left part of a " + floatBits + "-bit float");
        }
        short[] dict = new short[dictLen];
        for (int i = 0; i < dictLen; i++) {
            long entry = Integer.toUnsignedLong(meta.dict().get(i));
            if (entry >>> leftBits != 0) {
                throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD dictionary entry " + entry
                        + " does not fit in the " + leftBits + "-bit left part");
            }
            dict[i] = (short) entry;
        }
        return dict;
    }

    /// Rust's `check_left_parts_codes`: every valid row's code indexes the dictionary. Rust zeroes
    /// the codes of null rows instead of checking them, so an out-of-range one there is no error;
    /// it is zeroed in a copy, so the lazy array never looks it up. The common case is one max
    /// over the codes, as the dict decoder takes it.
    private static ShortArray checkLeftCodes(DecodeContext ctx, ShortArray left, BoolArray validity, long n,
            int dictLen) {
        if (DictEncodingDecoder.maxCode(left, PType.U16) < dictLen) {
            return left;
        }
        MemorySegment zeroed = ctx.arena().allocate(n * Short.BYTES, Short.BYTES);
        for (long i = 0; i < n; i++) {
            int code = Short.toUnsignedInt(left.getShort(i));
            boolean valid = validity == null || validity.getBoolean(i);
            if (valid && code >= dictLen) {
                throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD left-parts code " + code
                        + " is not in the " + dictLen + "-entry dictionary");
            }
            zeroed.setAtIndex(VortexFormat.LE_SHORT, i, valid ? (short) code : 0);
        }
        return new MaterializedShortArray(DTypes.U16, n, zeroed);
    }

    /// Decoded patches: sorted absolute indices (as a typed Array for in-place lookup)
    /// plus the actual left u16 values pulled into a short[].
    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    private record Patches(Array indices, short[] leftValues, long offset) {
        static final Patches EMPTY = new Patches(null, new short[0], 0L);
    }

    private static Patches decodePatches(DecodeContext ctx, ProtoPatchesMetadata pm) {
        if (pm == null || pm.len() == 0) {
            return Patches.EMPTY;
        }
        long numPatches = pm.len();
        // Rust's Patches::new: no more patches than rows. pm.len() is a u64, so this also bounds
        // the short[] below, which a one-element (broadcast) child would not.
        if (numPatches < 0 || numPatches > Math.min(ctx.rowCount(), Integer.MAX_VALUE)) {
            throw new VortexException(EncodingId.VORTEX_ALPRD, "ALP-RD holds " + Long.toUnsignedString(numPatches)
                    + " patches for " + ctx.rowCount() + " rows");
        }
        long offset = pm.offset();
        PType idxPtype = PType.fromOrdinal(pm.indices_ptype().value());
        DType idxDtype = new DType.Primitive(idxPtype, false);

        Array idxArr = ctx.decodeChild(2, idxDtype, numPatches);
        Array idxData = MaskedArray.innerOrSelf(idxArr);

        // Pull the small left-values table into a short[] so lookups don't pay an
        // Array-dispatch per patch hit. Patches are typically <1% of rows.
        MemorySegment valSeg = ctx.decodeChildSegment(3, DTypes.U16, numPatches);
        long valCap = SegmentBroadcast.capacity(valSeg, 2, numPatches);
        short[] leftValues = new short[(int) numPatches];
        if (valCap == 1) {
            Arrays.fill(leftValues, valSeg.get(VortexFormat.LE_SHORT, 0));
        } else {
            MemorySegment.copy(valSeg, VortexFormat.LE_SHORT, 0, leftValues, 0, leftValues.length);
        }
        return new Patches(idxData, leftValues, offset);
    }

    private static ProtoALPRDMetadata parseMeta(DecodeContext ctx) {
        MemorySegment rawMeta = ctx.metadata();
        if (rawMeta.byteSize() == 0) {
            return new ProtoALPRDMetadata(0, 0, java.util.List.of(),
                    io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(PType.U16.ordinal()), null);
        }
        try {
            return ProtoALPRDMetadata.decode(rawMeta, 0, rawMeta.byteSize());
        } catch (IOException e) {
            throw new VortexException(EncodingId.VORTEX_ALPRD, "invalid metadata", e);
        }
    }
}
