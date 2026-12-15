package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;

import java.lang.foreign.MemorySegment;

import static io.github.dfa1.vortex.core.io.VortexFormat.LE_LONG;

/// 4-way interleaved tANS decoder for one pco latent variable.
///
/// Build via [#build(int, PcoBin[])]; then call [#decodePage] once per page.
/// Port of `pco/src/ans/spec.rs` (spread) and `pco/src/ans/decoding.rs` (nodes).
final class PcoTansDecoder {

    public static final int BATCH_N = 256;
    public static final int ANS_INTERLEAVING = 4;
    // One packed int and one long per state s, instead of four arrays: meta[s] holds the next
    // state's base in its low 16 bits ((symbolXs << bitsToRead) - tableSize, below tableSize <= 2^15),
    // the bits the ANS step reads in bits 16..23 and the bin's offset bits in bits 24..31;
    // lowers[s] is the bin's lower bound. Two independent loads per step, as pcodec reads one node.
    private final int[] meta;
    private final long[] lowers;
    // Bits one element reads at most: its ANS step plus its offset. Bounds a batch's reads, so a
    // batch that fits the stream decodes without checking each read.
    private final int maxElementBits;
    // Whether a bin's offset is wider than one 8-byte load reads, as a float's can be: decided per
    // table, so the offset loop never branches on the width per element.
    private final boolean wideOffsets;

    private PcoTansDecoder(int[] meta, long[] lowers, int maxReadBits, int maxOffsetBits) {
        this.meta = meta;
        this.lowers = lowers;
        this.maxElementBits = maxReadBits + maxOffsetBits;
        this.wideOffsets = maxOffsetBits > LeBitReader.FAST_MAX_BITS;
    }

    /// Build the decode table from chunk latent-var metadata.
    ///
    /// Port of `Spec::from_weights` + `Decoder::new` from pcodec.
    public static PcoTansDecoder build(int ansSizeLog, PcoBin[] bins) {
        int tableSize = 1 << ansSizeLog;
        if (bins.length == 0) {
            // Degenerate: no bins → every state decodes to offset zero. Sized to tableSize
            // (not a fixed 1-state table): the initial ANS state indices a page carries are
            // read with ansSizeLog bits (so any value in [0, tableSize) is possible) before
            // this decoder is consulted — a corrupt file pairing zero bins with a nonzero
            // ansSizeLog previously indexed a real 1-entry table out of bounds, a raw
            // ArrayIndexOutOfBoundsException instead of a VortexException (ADR 0003).
            return new PcoTansDecoder(new int[tableSize], new long[tableSize], 0, 0);
        }

        int[] weights = new int[bins.length];
        for (int i = 0; i < bins.length; i++) {
            weights[i] = bins[i].weight();
        }

        int[] stateSymbols = spreadStateSymbols(weights, tableSize);

        int[] symbolXs = weights.clone();
        int[] meta = new int[tableSize];
        long[] lowers = new long[tableSize];
        int maxReadBits = 0;
        int maxOffsetBits = 0;
        for (int s = 0; s < tableSize; s++) {
            int sym = stateSymbols[s];
            int xs = symbolXs[sym];
            int btr = Integer.numberOfLeadingZeros(xs) - Integer.numberOfLeadingZeros(tableSize);
            int nextBase = (xs << btr) - tableSize;
            int offsetBits = sym < bins.length ? bins[sym].offsetBits() : 0;
            meta[s] = nextBase | btr << 16 | offsetBits << 24;
            lowers[s] = sym < bins.length ? bins[sym].lower() : 0L;
            maxReadBits = Math.max(maxReadBits, btr);
            maxOffsetBits = Math.max(maxOffsetBits, offsetBits);
            symbolXs[sym]++;
        }
        return new PcoTansDecoder(meta, lowers, maxReadBits, maxOffsetBits);
    }

    /// Port of `Spec::spread_state_symbols` from pcodec.
    ///
    /// Spreads symbols across the table with a stride of ~3/5 * tableSize (odd).
    static int[] spreadStateSymbols(int[] weights, int tableSize) {
        int[] stateSymbols = new int[tableSize];
        int stride = (3 * tableSize) / 5;
        if (stride % 2 == 0) {
            stride++;
        }
        int modMask = tableSize - 1;
        int step = 0;
        for (int sym = 0; sym < weights.length; sym++) {
            for (int k = 0; k < weights[sym]; k++) {
                stateSymbols[(stride * step) & modMask] = sym;
                step++;
            }
        }
        return stateSymbols;
    }

    /// Decode `n` raw latent values (U64) from `reader` into `out`.
    ///
    /// Caller must have already read 4 initial ANS state indices and called
    /// [LeBitReader#alignToByte()] before this call.
    /// `ansStateIdxs` is modified in place and not valid after return.
    /// `batchLowers` and `batchOffsetBits` are caller-provided scratch arrays of
    /// length ≥ [#BATCH_N]; they are fully overwritten before use.
    public void decodePage(LeBitReader reader, int[] ansStateIdxs, int n,
            MemorySegment out, long outByteOffset,
            long[] batchLowers, int[] batchOffsetBits) {
        int remaining = n;
        long pos = outByteOffset;
        while (remaining > 0) {
            int batchN = Math.min(remaining, BATCH_N);
            decodeBatch(reader, ansStateIdxs, batchN, batchLowers, batchOffsetBits, out, pos);
            pos += (long) batchN * Long.BYTES;
            remaining -= batchN;
        }
    }

    /// Decode exactly `batchN` latent values into `out[outByteOffset..]` and advance
    /// the ANS states.
    ///
    /// `batchLowers` and `batchOffsetBits` are caller-provided scratch arrays of
    /// length ≥ `batchN`; they are fully overwritten before use.
    public void decodeBatch(LeBitReader reader, int[] ansStateIdxs, int batchN,
            long[] batchLowers, int[] batchOffsetBits,
            MemorySegment out, long outByteOffset) {
        // Every read of the batch starts before batchN * maxElementBits past the position: when the
        // reader can serve all of those unchecked, as almost every batch of a page allows, none is checked.
        if (reader.fitsUnchecked((long) batchN * maxElementBits)) {
            reader.seek(decodeBatchInBounds(reader.data(), reader.bitPosition(), ansStateIdxs, batchN,
                    batchLowers, batchOffsetBits, out, outByteOffset));
        } else {
            decodeBatchChecked(reader, ansStateIdxs, batchN, batchLowers, batchOffsetBits, out, outByteOffset);
        }
    }

    // The bit position stays in a local across the batch, as pcodec's batch decode keeps it: as a
    // field of the reader, every read stored and reloaded it, a chain through memory per element.
    private long decodeBatchInBounds(MemorySegment data, long bitPos, int[] ansStateIdxs, int batchN,
            long[] batchLowers, int[] batchOffsetBits, MemorySegment out, long outByteOffset) {
        long at = bitPos;
        for (int i = 0; i < batchN; i++) {
            int lane = i & (ANS_INTERLEAVING - 1);
            int si = ansStateIdxs[lane];
            int m = meta[si];
            int read = (m >>> 16) & 0xFF;
            batchLowers[i] = lowers[si];
            batchOffsetBits[i] = m >>> 24;
            int nextSi = (m & 0xFFFF) + (int) LeBitReader.peek(data, at, read);
            at += read;
            if (nextSi < 0 || nextSi >= meta.length) {
                throw corruptState(nextSi, meta.length);
            }
            ansStateIdxs[lane] = nextSi;
        }
        // Offsets, one loop per kind of table: a width branch per element kept C2 from hoisting the
        // segments' access checks out of the loop, which cost a float column 40% of its decode
        long pos = outByteOffset;
        if (wideOffsets) {
            for (int i = 0; i < batchN; i++) {
                int offsetBits = batchOffsetBits[i];
                out.set(LE_LONG, pos, batchLowers[i] + LeBitReader.peekTwoLoads(data, at, offsetBits));
                at += offsetBits;
                pos += Long.BYTES;
            }
        } else {
            for (int i = 0; i < batchN; i++) {
                int offsetBits = batchOffsetBits[i];
                out.set(LE_LONG, pos, batchLowers[i] + LeBitReader.peek(data, at, offsetBits));
                at += offsetBits;
                pos += Long.BYTES;
            }
        }
        return at;
    }

    // The batches near the end of the stream: each read checked, so a truncated stream fails as
    // VortexException.
    private void decodeBatchChecked(LeBitReader reader, int[] ansStateIdxs, int batchN,
            long[] batchLowers, int[] batchOffsetBits, MemorySegment out, long outByteOffset) {
        for (int i = 0; i < batchN; i++) {
            int lane = i & (ANS_INTERLEAVING - 1);
            int si = ansStateIdxs[lane];
            int m = meta[si];
            batchLowers[i] = lowers[si];
            batchOffsetBits[i] = m >>> 24;
            long ansVal = reader.readBits((m >>> 16) & 0xFF);
            int nextSi = (m & 0xFFFF) + (int) ansVal;
            if (nextSi < 0 || nextSi >= meta.length) {
                throw corruptState(nextSi, meta.length);
            }
            ansStateIdxs[lane] = nextSi;
        }
        long pos = outByteOffset;
        for (int i = 0; i < batchN; i++) {
            long offset = reader.readBits(batchOffsetBits[i]);
            out.set(LE_LONG, pos, batchLowers[i] + offset);
            pos += Long.BYTES;
        }
    }

    private static VortexException corruptState(int nextSi, int tableSize) {
        return new VortexException(EncodingId.VORTEX_PCO,
                "corrupt pco ANS state " + nextSi + " out of range [0, " + tableSize + ")");
    }
}
