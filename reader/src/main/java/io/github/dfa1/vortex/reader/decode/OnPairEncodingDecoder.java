package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoOnPairMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinOffsetArray;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Read-only decoder for `vortex.onpair` (edition `core2026.08.1`).
///
/// OnPair is a dictionary-based short-string compression: buffer 0 holds the concatenated token
/// bytes and child 0 their `dict_size + 1` offsets (token `t` is `dict[off[t]..off[t+1]]`). Each row
/// is the concatenation of the tokens named by its run of `codes` (child 1); child 2 holds the
/// per-row code boundaries and child 3 the per-row decoded byte lengths, child 4 the optional
/// validity. Rust has no spec section yet; this mirrors `encodings/onpair` at 0.86.1.
///
/// Decodes eagerly into a [VarBinOffsetArray]: codes are walked once in order, so only the first
/// and last code boundary are needed, and row splits come from the decoded lengths.
public final class OnPairEncodingDecoder implements EncodingDecoder {

    private static final EncodingId ID = EncodingId.VORTEX_ONPAIR;
    /// Longest dictionary token, Rust's `onpair::MAX_TOKEN_SIZE`; also the dictionary's read padding.
    private static final int MAX_TOKEN_SIZE = 16;
    /// Largest dictionary the copy loops unpack into a token table (17 bytes per token): a larger one,
    /// which no writer trains (ours and Rust's stop at 4,096 tokens), is copied straight from, so a
    /// crafted dictionary of millions of 1-byte tokens cannot grow 17x on the heap.
    private static final int MAX_TABLE_TOKENS = 1 << 16;

    /// Creates the decoder.
    public OnPairEncodingDecoder() {
    }

    @Override
    public EncodingId encodingId() {
        return ID;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        return Decoder.decode(ctx);
    }

    private static final class Decoder {

        static Array decode(DecodeContext ctx) {
            int numBufs = ctx.node().bufferIndices().length;
            if (numBufs != 1) {
                throw new VortexException(ID, "expected 1 buffer, got " + numBufs);
            }
            int numChildren = ctx.node().children().length;
            if (numChildren != 4 && numChildren != 5) {
                throw new VortexException(ID, "expected 4 or 5 children, got " + numChildren);
            }
            ProtoOnPairMetadata meta = metadata(ctx);
            long n = ctx.rowCount();
            if (n >= Integer.MAX_VALUE) {
                throw new VortexException(ID, "row count too large: " + n);
            }

            MemorySegment dictBytes = ctx.buffer(0);
            IoBounds.toIntSize(dictBytes.byteSize());
            // every token is at least one byte: bound dict_size by the buffer before sizing its offsets
            if (Integer.toUnsignedLong(meta.dict_size()) > dictBytes.byteSize()) {
                throw new VortexException(ID, "dict_size " + Integer.toUnsignedLong(meta.dict_size())
                        + " exceeds the dictionary's " + dictBytes.byteSize() + " bytes");
            }
            long[] dictOffsets = childLongs(ctx, 0, meta.dict_offsets_ptype(), Integer.toUnsignedLong(meta.dict_size()) + 1);
            validateDictionary(dictOffsets, dictBytes.byteSize());

            // only the window's two ends are read: widening every row's code offset was a pass over n
            PType boundsPtype = PType.fromOrdinal(meta.codes_offsets_ptype().value());
            MemorySegment codeBounds = childSegment(ctx, 2, boundsPtype, n + 1);
            long codeStart = PrimitiveArrays.toLongs(codeBounds, 0, 1, boundsPtype, ID)[0];
            long codeEnd = PrimitiveArrays.toLongs(codeBounds, n, 1, boundsPtype, ID)[0];
            if (codeStart < 0 || codeStart > codeEnd || codeEnd > meta.codes_len()) {
                throw new VortexException(ID, "codes window [" + codeStart + ", " + codeEnd
                        + ") out of bounds for codes len " + meta.codes_len());
            }
            PType codesPtype = PType.fromOrdinal(meta.codes_ptype().value());
            MemorySegment codes = childSegment(ctx, 1, codesPtype, meta.codes_len());
            int numTokens = dictOffsets.length - 1;
            requireCodesInRange(codes, codeStart, codeEnd, codesPtype, numTokens);

            long[] lengths = childLongs(ctx, 3, meta.uncompressed_lengths_ptype(), n);
            MemorySegment offsets = ctx.arena().allocate((n + 1) * Long.BYTES, Long.BYTES);
            long total = 0;
            for (int i = 0; i < n; i++) {
                if (lengths[i] < 0) {
                    throw new VortexException(ID, "negative uncompressed length at row " + i);
                }
                total += lengths[i];
                offsets.setAtIndex(VortexFormat.LE_LONG, (long) i + 1, total);
            }

            // token t as two little-endian words (its bytes and the read padding after them) and its
            // length: the copy loop reads one array per token instead of the dictionary segment and
            // its offsets, so it keeps the output cursor in a register
            // Rust's OnPairDecodePlan: each code yields 1 to MAX_TOKEN_SIZE bytes, so the recorded total
            // must fit the codes before the output is allocated from it
            long nCodes = codeEnd - codeStart;
            if (total < nCodes || total > nCodes * MAX_TOKEN_SIZE) {
                throw new VortexException(ID, "recorded length " + total + " is impossible for " + nCodes + " codes");
            }
            MemorySegment bytes = ctx.arena().allocate(Math.max(1, IoBounds.toIntSize(total)));
            long pos;
            if (numTokens > MAX_TABLE_TOKENS || codeEnd - codeStart < numTokens) {
                // fewer codes than tokens (a row range, a filtered chunk): unpacking the whole
                // dictionary would cost more than copying the few tokens straight from it; and a
                // dictionary past MAX_TABLE_TOKENS is never unpacked
                pos = decodeFew(codes, codeStart, codeEnd, codesPtype.byteSize(), dictBytes, dictOffsets, bytes, total);
            } else {
                Tokens tokens = Tokens.of(dictBytes, dictOffsets);
                pos = switch (codesPtype.byteSize()) {
                    case 1 -> decode8(codes, codeStart, codeEnd, tokens, bytes, total);
                    case 2 -> decode16(codes, codeStart, codeEnd, tokens, bytes, total);
                    case 4 -> decode32(codes, codeStart, codeEnd, tokens, bytes, total);
                    default -> decode64(codes, codeStart, codeEnd, tokens, bytes, total);
                };
            }
            if (pos != total) {
                throw new VortexException(ID, "codes decoded to " + pos
                        + " bytes but uncompressed_lengths records " + total);
            }

            Array values = new VarBinOffsetArray(ctx.dtype(), n, bytes, offsets, PType.I64);
            if (numChildren == 5) {
                Array va = ctx.decodeChild(4, DTypes.BOOL, n);
                return new MaskedArray(values, MaskedArray.requireBoolArray(va, ID, "validity child"));
            }
            return values;
        }

        /// Proto3 omits zero-valued fields, so an all-default message may be written as no metadata
        /// at all, which decodes as empty (U8 ptypes, zero counts).
        private static ProtoOnPairMetadata metadata(DecodeContext ctx) {
            MemorySegment raw = ctx.metadata();
            try {
                return ProtoOnPairMetadata.decode(raw, 0, raw.byteSize());
            } catch (IOException e) {
                throw new VortexException(ID, "invalid metadata", e);
            }
        }

        /// Rust's `CompactDictionary::validate_safety`: offsets start at 0 and are nondecreasing,
        /// every token is 1 to [#MAX_TOKEN_SIZE] bytes, and the buffer is read-padded so a
        /// MAX_TOKEN_SIZE-byte read from the last token start stays inside it. Together these make
        /// every token's fixed-width over-copy in the decode loop in bounds and exact.
        private static void validateDictionary(long[] offsets, long dictSize) {
            if (offsets[0] != 0) {
                throw new VortexException(ID, "dict_offsets must start at 0, got " + offsets[0]);
            }
            for (int i = 1; i < offsets.length; i++) {
                long len = offsets[i] - offsets[i - 1];
                if (len < 0) {
                    throw new VortexException(ID, "dict_offsets must be nondecreasing at " + i);
                }
                if (len == 0 || len > MAX_TOKEN_SIZE) {
                    throw new VortexException(ID, "dictionary token " + (i - 1) + " is " + len
                            + " bytes, must be 1 to " + MAX_TOKEN_SIZE);
                }
            }
            if (offsets.length > 1 && offsets[offsets.length - 2] + MAX_TOKEN_SIZE > dictSize) {
                throw new VortexException(ID, "dictionary of " + dictSize + " bytes lacks the "
                        + MAX_TOKEN_SIZE + "-byte read padding after its last token");
            }
        }

        /// Decodes integer child `i` (of `count` elements) and widens it to `long[]`.
        private static long[] childLongs(DecodeContext ctx, int i, ProtoPType wirePtype, long count) {
            PType ptype = PType.fromOrdinal(wirePtype.value());
            return PrimitiveArrays.toLongs(childSegment(ctx, i, ptype, count), 0, IoBounds.checkCount(count), ptype, ID);
        }

        /// Decodes integer child `i` (of `count` elements) to its segment, expanding a
        /// constant-encoded child that physically holds a single element.
        private static MemorySegment childSegment(DecodeContext ctx, int i, PType ptype, long count) {
            int n = IoBounds.checkCount(count);
            MemorySegment seg = ctx.decodeChildSegment(i, new DType.Primitive(ptype, false), count);
            int width = ptype.byteSize();
            if (SegmentBroadcast.capacity(seg, width, n) < n) {
                MemorySegment expanded = ctx.arena().allocate((long) n * width, width);
                SegmentBroadcast.broadcastCopy(seg, expanded, n, width);
                seg = expanded;
            }
            return seg;
        }

        /// Every code of the window selects a token: checked once over the window, the vectorized
        /// maximum the dictionary decoder takes, so the copy loops index the tokens unchecked. As Rust,
        /// the codes may be any integer type (`codes must be non-nullable integer`): a signed type is
        /// read as its unsigned width, so a negative code reads at least half that width's range and
        /// fails the half-range bound.
        private static void requireCodesInRange(MemorySegment codes, long from, long to, PType ptype, int numTokens) {
            if (!ptype.isInteger()) {
                throw new VortexException(ID, "codes must be an integer ptype, got " + ptype);
            }
            if (from == to) {
                return;
            }
            int width = ptype.byteSize();
            PType unsigned = switch (ptype) {
                case I8 -> PType.U8;
                case I16 -> PType.U16;
                case I32 -> PType.U32;
                case I64 -> PType.U64;
                default -> ptype;
            };
            long limit = numTokens;
            if (ptype.isSigned()) {
                limit = Math.min(limit, 1L << (8 * width - 1));
            }
            MemorySegment window = codes.asSlice(from * width, (to - from) * width);
            long max = SimdOperationsSupport.preferred().maxUnsigned(window, to - from, unsigned);
            if (Long.compareUnsigned(max, limit) >= 0) {
                String readAs = ptype.isSigned() ? " (read as " + unsigned + ")" : "";
                throw new VortexException(ID, "code " + Long.toUnsignedString(max) + readAs
                        + " out of range: " + ptype + " codes over " + numTokens + " tokens must be below " + limit);
            }
        }

        // Rust's `try_decode_into`, one loop per code width: batches of fixed 16-byte over-copies.
        // `batch` is the most tokens provably within `out` from the cursor (each advances it by at
        // most MAX_TOKEN_SIZE), so the inner loop needs no per-token output check; the validated read
        // padding makes the 16-byte source read in bounds for every token. Returns the bytes written.
        private static long decode8(MemorySegment codes, long c, long end, Tokens tokens, MemorySegment out,
                long total) {
            long pos = 0;
            while (c < end) {
                long stop = Math.min(end, c + (total - pos) / MAX_TOKEN_SIZE);
                if (stop == c) {
                    break;
                }
                for (; c < stop; c++) {
                    pos = overCopy(Byte.toUnsignedInt(codes.get(ValueLayout.JAVA_BYTE, c)), tokens, out, pos);
                }
            }
            for (; c < end; c++) {
                pos = exactCopy(Byte.toUnsignedInt(codes.get(ValueLayout.JAVA_BYTE, c)), tokens, out, pos, total);
            }
            return pos;
        }

        private static long decode16(MemorySegment codes, long c, long end, Tokens tokens, MemorySegment out,
                long total) {
            long pos = 0;
            while (c < end) {
                long stop = Math.min(end, c + (total - pos) / MAX_TOKEN_SIZE);
                if (stop == c) {
                    break;
                }
                for (; c < stop; c++) {
                    pos = overCopy(Short.toUnsignedInt(codes.getAtIndex(VortexFormat.LE_SHORT, c)), tokens, out, pos);
                }
            }
            for (; c < end; c++) {
                pos = exactCopy(Short.toUnsignedInt(codes.getAtIndex(VortexFormat.LE_SHORT, c)), tokens, out, pos,
                        total);
            }
            return pos;
        }

        private static long decode32(MemorySegment codes, long c, long end, Tokens tokens, MemorySegment out,
                long total) {
            long pos = 0;
            while (c < end) {
                long stop = Math.min(end, c + (total - pos) / MAX_TOKEN_SIZE);
                if (stop == c) {
                    break;
                }
                for (; c < stop; c++) {
                    pos = overCopy(codes.getAtIndex(VortexFormat.LE_INT, c), tokens, out, pos);
                }
            }
            for (; c < end; c++) {
                pos = exactCopy(codes.getAtIndex(VortexFormat.LE_INT, c), tokens, out, pos, total);
            }
            return pos;
        }

        // 64-bit codes are in range (requireCodesInRange), so they narrow to int exactly
        private static long decode64(MemorySegment codes, long c, long end, Tokens tokens, MemorySegment out,
                long total) {
            long pos = 0;
            while (c < end) {
                long stop = Math.min(end, c + (total - pos) / MAX_TOKEN_SIZE);
                if (stop == c) {
                    break;
                }
                for (; c < stop; c++) {
                    pos = overCopy((int) codes.getAtIndex(VortexFormat.LE_LONG, c), tokens, out, pos);
                }
            }
            for (; c < end; c++) {
                pos = exactCopy((int) codes.getAtIndex(VortexFormat.LE_LONG, c), tokens, out, pos, total);
            }
            return pos;
        }

        // A window of fewer codes than the dictionary has tokens: each token copied exactly, straight
        // from the dictionary, one loop per code width (AGENTS.md's hot-loop rule: the width is not
        // switched per code). Returns the bytes written; a token that would run past `total` fails.
        private static long decodeFew(MemorySegment codes, long from, long to, int width, MemorySegment dict,
                long[] offsets, MemorySegment out, long total) {
            long pos = 0;
            switch (width) {
                case 1 -> {
                    for (long c = from; c < to; c++) {
                        pos = copyExact(Byte.toUnsignedInt(codes.get(ValueLayout.JAVA_BYTE, c)), dict, offsets, out, pos,
                                total);
                    }
                }
                case 2 -> {
                    for (long c = from; c < to; c++) {
                        pos = copyExact(Short.toUnsignedInt(codes.getAtIndex(VortexFormat.LE_SHORT, c)), dict, offsets,
                                out, pos, total);
                    }
                }
                case 4 -> {
                    for (long c = from; c < to; c++) {
                        pos = copyExact(codes.getAtIndex(VortexFormat.LE_INT, c), dict, offsets, out, pos, total);
                    }
                }
                default -> {
                    for (long c = from; c < to; c++) {
                        pos = copyExact((int) codes.getAtIndex(VortexFormat.LE_LONG, c), dict, offsets, out, pos, total);
                    }
                }
            }
            return pos;
        }

        // Token `token` copied exactly from the dictionary at `pos`; returns the new cursor.
        private static long copyExact(int token, MemorySegment dict, long[] offsets, MemorySegment out, long pos,
                long total) {
            long start = offsets[token];
            long len = offsets[token + 1] - start;
            if (len > total - pos) {
                throw new VortexException(ID, "codes decode to more bytes than uncompressed_lengths records");
            }
            MemorySegment.copy(dict, start, out, pos, len);
            return pos + len;
        }

        // Token `token`'s bytes at `pos`, over-copied as two 8-byte words; returns the new cursor.
        private static long overCopy(int token, Tokens tokens, MemorySegment out, long pos) {
            long[] words = tokens.words();
            out.set(VortexFormat.LE_LONG, pos, words[2 * token]);
            out.set(VortexFormat.LE_LONG, pos + 8, words[2 * token + 1]);
            return pos + tokens.lengths()[token];
        }

        // The tail, under MAX_TOKEN_SIZE bytes left: exact copies that fail once a token won't fit.
        private static long exactCopy(int token, Tokens tokens, MemorySegment out, long pos, long total) {
            int len = tokens.lengths()[token];
            if (len > total - pos) {
                throw new VortexException(ID, "codes decode to more bytes than uncompressed_lengths records");
            }
            long[] words = tokens.words();
            for (int k = 0; k < len; k++) {
                long word = words[2 * token + (k >>> 3)];
                out.set(ValueLayout.JAVA_BYTE, pos + k, (byte) (word >>> ((k & 7) * 8)));
            }
            return pos + len;
        }

        /// The dictionary unpacked for the copy loop: token `t`'s 16 bytes from its start (its bytes,
        /// then the read padding) as `words[2t]` and `words[2t + 1]`, its length as `lengths[t]`.
        ///
        /// @param words   two little-endian words per token
        /// @param lengths each token's length, 1 to MAX_TOKEN_SIZE
        @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
        private record Tokens(long[] words, byte[] lengths) {

            // Called for at most MAX_TABLE_TOKENS tokens; the validated read padding makes both words of
            // every token in bounds.
            static Tokens of(MemorySegment dict, long[] offsets) {
                int numTokens = offsets.length - 1;
                long[] words = new long[2 * numTokens];
                byte[] lengths = new byte[numTokens];
                for (int t = 0; t < numTokens; t++) {
                    long start = offsets[t];
                    words[2 * t] = dict.get(VortexFormat.LE_LONG, start);
                    words[2 * t + 1] = dict.get(VortexFormat.LE_LONG, start + 8);
                    lengths[t] = (byte) (offsets[t + 1] - start);
                }
                return new Tokens(words, lengths);
            }
        }
    }
}
