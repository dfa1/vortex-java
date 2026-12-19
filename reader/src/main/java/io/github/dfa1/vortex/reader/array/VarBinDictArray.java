package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.IntConsumer;

/// Dictionary-encoded [VarBinArray].
///
/// Stores dictionary values and per-row codes; all accessors resolve through the
/// dictionary without materializing strings at construction time.
///
/// [#getString(long)] decodes each dictionary entry once and returns the same `String` for every
/// row with that code (#551): a low-cardinality column would otherwise copy and decode the same
/// few values once per row. The Rust reference has no such cache because its strings are views
/// into the shared buffer; building a `java.lang.String` always copies, so the cost is JVM-only.
public final class VarBinDictArray implements VarBinArray {

    /// Most entries the string cache holds. The dictionary size comes from an untrusted offsets
    /// buffer, so codes past this bound decode per call rather than size a heap array from it.
    private static final int MAX_CACHED_STRINGS = 1 << 16;

    private final DType dtype;
    private final long length;
    private final MemorySegment bytesSegment;
    private final MemorySegment dictValOffsets;
    private final PType dictValOffPType;
    private final MemorySegment dictCodesSegs;
    private final PType dictCodesPType;
    /// Number of dictionary entries, from the value-offsets extent (never negative).
    private final long dictSize;
    /// Codes below this are cached; also bounded by `length` so a dictionary far larger than
    /// the rows (a shared dictionary over a small chunk) never allocates more than the rows do.
    private final int cacheSize;
    /// Allocated on the first [#getString(long)]. Unsynchronized on purpose: `String` is
    /// immutable, so a race only decodes an entry twice.
    private String[] strings;

    /// Creates a dictionary-encoded array.
    ///
    /// @param dtype           logical type (Utf8 or Binary)
    /// @param length          number of logical elements (rows)
    /// @param bytesSegment    concatenated raw bytes for all dictionary values
    /// @param dictValOffsets  offsets into `bytesSegment` for each dictionary entry (length = dictSize + 1)
    /// @param dictValOffPType physical type of the dictionary value offsets
    /// @param dictCodesSegs   per-row dictionary code indices (length = `length`)
    /// @param dictCodesPType  physical type of the dictionary codes
    public VarBinDictArray(DType dtype, long length, MemorySegment bytesSegment,
                           MemorySegment dictValOffsets, PType dictValOffPType,
                           MemorySegment dictCodesSegs, PType dictCodesPType) {
        this.dtype = dtype;
        this.length = length;
        this.bytesSegment = bytesSegment;
        this.dictValOffsets = dictValOffsets;
        this.dictValOffPType = dictValOffPType;
        this.dictCodesSegs = dictCodesSegs;
        this.dictCodesPType = dictCodesPType;
        this.dictSize = Math.max(0, dictValOffsets.byteSize() / dictValOffPType.byteSize() - 1);
        this.cacheSize = (int) Math.min(dictSize, Math.min(length, MAX_CACHED_STRINGS));
    }

    @Override
    public DType dtype() {
        return dtype;
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public MemorySegment bytesSegment() {
        return bytesSegment;
    }

    /// Returns the offsets into [#bytesSegment()] for each dictionary entry.
    ///
    /// @return the value offsets segment (length = dictSize + 1)
    public MemorySegment dictValOffsets() {
        return dictValOffsets;
    }

    /// Returns the physical type of the dictionary value offsets.
    ///
    /// @return the offsets ptype
    public PType dictValOffPType() {
        return dictValOffPType;
    }

    /// Returns the per-row dictionary codes.
    ///
    /// @return the codes segment (length = [#length()])
    public MemorySegment dictCodesSegs() {
        return dictCodesSegs;
    }

    /// Returns the physical type of the dictionary codes.
    ///
    /// @return the codes ptype
    public PType dictCodesPType() {
        return dictCodesPType;
    }

    /// Returns the dictionary values as an array, one element per entry, so a predicate can be
    /// evaluated once per entry instead of once per row (Rust's `DictArray::values`).
    ///
    /// @return a zero-copy view over the dictionary entries
    public VarBinOffsetArray values() {
        return new VarBinOffsetArray(dtype, dictSize, bytesSegment, dictValOffsets, dictValOffPType);
    }

    /// Returns the dictionary code of row `i`: the index of its entry in [#values()].
    ///
    /// @param i zero-based row index
    /// @return the code, widened to a signed long; not checked against the dictionary size
    public long code(long i) {
        return dictReadCode(i);
    }

    @Override
    public byte[] getBytes(long i) {
        long code = dictReadCode(i);
        long start = dictReadOff(code);
        long end = dictReadOff(code + 1);
        int len = VarBinArrays.checkedLength(bytesSegment, start, end);
        byte[] out = new byte[len];
        MemorySegment.copy(bytesSegment, start, MemorySegment.ofArray(out), 0, len);
        return out;
    }

    @Override
    public int compareUnsigned(long i, byte[] other) {
        long code = dictReadCode(i);
        return VarBinArrays.compareUnsigned(bytesSegment, dictReadOff(code), dictReadOff(code + 1), other);
    }

    @Override
    public String getString(long i) {
        long code = dictReadCode(i);
        if (code < 0 || code >= cacheSize) {
            return new String(getBytes(i), StandardCharsets.UTF_8);
        }
        String[] cache = strings;
        if (cache == null) {
            cache = new String[cacheSize];
            strings = cache;
        }
        String s = cache[(int) code];
        if (s == null) {
            s = new String(getBytes(i), StandardCharsets.UTF_8);
            cache[(int) code] = s;
        }
        return s;
    }

    @Override
    public int getByteLength(long i) {
        long code = dictReadCode(i);
        return VarBinArrays.checkedLength(bytesSegment, dictReadOff(code), dictReadOff(code + 1));
    }

    @Override
    public void forEachByteLength(IntConsumer c) {
        // Hot loop (#925). The dictionary is resolved once into a heap table of entry
        // lengths, then the rows walk an int-indexed counted loop per code width, so the
        // per-row body is one sequential code read plus one array load: C2 hoists the
        // code-segment check (a linear int index, after the extent test below) and keeps a
        // single compare for `lengths[code]`.
        //
        // The per-row body must stay branch-free, so the untrusted-code bounds check is
        // a boundary catch-and-wrap around the whole loop rather than a test per row:
        // an out-of-pool code trips the array access and must surface as a
        // VortexException, never a raw IndexOutOfBoundsException. The handler
        // re-validates on the cold path so the blame — and the exception type — land on
        // whichever input actually failed, including the caller's own consumer.
        if (length > dictCodesSegs.byteSize() / dictCodesPType.byteSize()) {
            throw new VortexException("dict codes segment of " + dictCodesSegs.byteSize()
                    + " bytes holds fewer than " + length + " " + dictCodesPType + " codes");
        }
        try {
            if (length > Integer.MAX_VALUE || dictSize > length) {
                // A dictionary larger than the rows (shared over a small chunk) would cost
                // more to tabulate than to walk.
                for (long i = 0; i < length; i++) {
                    // Checked here so an out-of-pool code reaches attribute(), which names
                    // the code and row, rather than dictReadOff's offsets-segment message.
                    long code = Objects.checkIndex(readCodeAt(i), dictSize);
                    c.accept((int) (dictReadOff(code + 1) - dictReadOff(code)));
                }
            } else {
                forEachTabulatedByteLength(entryLengths((int) dictSize), (int) length, c);
            }
        } catch (IndexOutOfBoundsException e) {
            throw attribute(e);
        }
    }

    /// Cold path: works out which untrusted input made a bulk length walk run off the
    /// end, so the message names the segment that actually failed.
    ///
    /// Re-checks every code against the value-offsets extent — affordable here because it
    /// only runs after something has already thrown (the codes extent is checked before the
    /// walk). When every code checks out the failure came from the caller's [IntConsumer],
    /// and that exception is returned unchanged rather than relabeled as malformed input.
    ///
    /// @param e the out-of-bounds failure raised by the walk
    /// @return a [VortexException] describing the malformed input, or `e` itself
    private RuntimeException attribute(IndexOutOfBoundsException e) {
        long offsetCount = dictValOffsets.byteSize() / dictValOffPType.byteSize();
        for (long i = 0; i < length; i++) {
            long code = readCodeAt(i);
            if (code < 0 || code + 1 >= offsetCount) {
                return new VortexException("dict code " + code + " at row " + i
                        + " out of range for " + offsetCount + " value offsets");
            }
        }
        return e;
    }

    /// Byte length of every dictionary entry, `offsets[k + 1] - offsets[k]`, read once at
    /// the offsets' own width. The table is bounded by the row count (the caller checks
    /// `dictSize <= length`), so an untrusted offsets buffer cannot size it on its own.
    ///
    /// @param dictSize number of dictionary entries
    /// @return the per-entry byte lengths
    private int[] entryLengths(int dictSize) {
        int[] lengths = new int[dictSize];
        if (dictSize == 0) {
            return lengths;
        }
        if (dictValOffPType == PType.I32) {
            int prev = dictValOffsets.getAtIndex(VortexFormat.LE_INT, 0);
            for (int k = 0; k < dictSize; k++) {
                int next = dictValOffsets.getAtIndex(VortexFormat.LE_INT, k + 1L);
                lengths[k] = next - prev;
                prev = next;
            }
        } else {
            long prev = dictReadOff(0);
            for (int k = 0; k < dictSize; k++) {
                long next = dictReadOff(k + 1L);
                lengths[k] = (int) (next - prev);
                prev = next;
            }
        }
        return lengths;
    }

    /// Fast path of [#forEachByteLength(IntConsumer)]: the code-ptype switch is hoisted
    /// out of the loop so each specialized body reads codes at one fixed stride with an
    /// `int` index, and resolves each code with a single array load. A code outside
    /// `lengths` throws [ArrayIndexOutOfBoundsException], which the caller attributes.
    ///
    /// @param lengths per-entry byte lengths from [#entryLengths(int)]
    /// @param n       row count, already checked against the codes extent
    /// @param c       consumer called once per row with the byte length at that index
    private void forEachTabulatedByteLength(int[] lengths, int n, IntConsumer c) {
        MemorySegment codes = dictCodesSegs;
        switch (dictCodesPType) {
            case U8 -> {
                for (int i = 0; i < n; i++) {
                    c.accept(lengths[Byte.toUnsignedInt(codes.get(ValueLayout.JAVA_BYTE, i))]);
                }
            }
            case U16 -> {
                for (int i = 0; i < n; i++) {
                    c.accept(lengths[Short.toUnsignedInt(codes.getAtIndex(VortexFormat.LE_SHORT, i))]);
                }
            }
            case U32, I32 -> {
                // A U32 code of 2^31 or more reads negative and fails the array access,
                // as it must: no table holds that many entries.
                for (int i = 0; i < n; i++) {
                    c.accept(lengths[codes.getAtIndex(VortexFormat.LE_INT, i)]);
                }
            }
            case I64, U64 -> {
                for (int i = 0; i < n; i++) {
                    long code = codes.getAtIndex(VortexFormat.LE_LONG, i);
                    c.accept(lengths[(int) Objects.checkIndex(code, lengths.length)]);
                }
            }
            default -> throw new VortexException("unsupported codes ptype: " + dictCodesPType);
        }
    }

    @Override
    public VarBinArray limited(long rows) {
        if (rows >= length) {
            return this;
        }
        int codeBytes = dictCodesPType.byteSize();
        if (rows > dictCodesSegs.byteSize() / codeBytes) {
            throw new VortexException("dict codes segment of " + dictCodesSegs.byteSize()
                    + " bytes holds fewer than " + rows + " " + dictCodesPType + " codes");
        }
        return VarBinArray.ofDict(dtype, rows, bytesSegment, dictValOffsets, dictValOffPType,
                dictCodesSegs.asSlice(0, rows * codeBytes), dictCodesPType);
    }

    /// Reads the dictionary code for row `i` at the width of [#dictCodesPType].
    ///
    /// The codes buffer is untrusted and may be shorter than [#length()], so an
    /// overrun is reported as a [VortexException] instead of a raw
    /// `IndexOutOfBoundsException` (ADR 0003).
    ///
    /// @param i zero-based row index
    /// @return the dictionary code, widened to a signed long
    private long dictReadCode(long i) {
        try {
            return readCodeAt(i);
        } catch (IndexOutOfBoundsException e) {
            throw new VortexException("dict code index " + i + " (" + dictCodesPType
                    + ") out of range for a codes segment of "
                    + dictCodesSegs.byteSize() + " bytes", e);
        }
    }

    private long readCodeAt(long i) {
        return switch (dictCodesPType) {
            case U8 -> Byte.toUnsignedLong(dictCodesSegs.get(ValueLayout.JAVA_BYTE, i));
            case U16 -> Short.toUnsignedLong(dictCodesSegs.getAtIndex(VortexFormat.LE_SHORT, i));
            case U32 -> Integer.toUnsignedLong(dictCodesSegs.getAtIndex(VortexFormat.LE_INT, i));
            case I32 -> dictCodesSegs.getAtIndex(VortexFormat.LE_INT, i);
            case I64, U64 -> dictCodesSegs.getAtIndex(VortexFormat.LE_LONG, i);
            default -> throw new VortexException("unsupported codes ptype: " + dictCodesPType);
        };
    }

    /// Reads dictionary-value offset `i` at the true width of [#dictValOffPType].
    ///
    /// Offsets can arrive at any integer width — FSST decompresses its values to a
    /// child with I32 offsets, legacy dicts use I64, and narrow sequence-encoded
    /// offsets keep their U8/U16 ptype on the wire. Reading at the wrong width (e.g.
    /// an 8-byte read against a 4-byte-stride buffer) walks off the segment. The
    /// buffer bounds and ptype are untrusted input, so both are checked here and a
    /// [VortexException] is thrown rather than a bare `IndexOutOfBoundsException`
    /// (ADR 0003).
    ///
    /// @param i zero-based offset index (in `[0, dictSize]`)
    /// @return the offset value widened to a signed long
    private long dictReadOff(long i) {
        int width = dictValOffPType.byteSize();
        long byteOffset = i * width;
        if (i < 0 || byteOffset + width > dictValOffsets.byteSize()) {
            throw new VortexException("dict value offset index " + i + " (" + dictValOffPType
                    + ", " + width + "-byte) out of range for offsets segment of "
                    + dictValOffsets.byteSize() + " bytes");
        }
        return switch (dictValOffPType) {
            case U8 -> Byte.toUnsignedLong(dictValOffsets.get(ValueLayout.JAVA_BYTE, byteOffset));
            case I8 -> dictValOffsets.get(ValueLayout.JAVA_BYTE, byteOffset);
            case U16 -> Short.toUnsignedLong(dictValOffsets.get(VortexFormat.LE_SHORT, byteOffset));
            case I16 -> dictValOffsets.get(VortexFormat.LE_SHORT, byteOffset);
            case U32 -> Integer.toUnsignedLong(dictValOffsets.get(VortexFormat.LE_INT, byteOffset));
            case I32 -> dictValOffsets.get(VortexFormat.LE_INT, byteOffset);
            case I64, U64 -> dictValOffsets.get(VortexFormat.LE_LONG, byteOffset);
            default -> throw new VortexException(
                    "unsupported dict value offset ptype: " + dictValOffPType);
        };
    }
}
