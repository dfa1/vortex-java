package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.proto.ProtoZstdMetadata;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.VarBinViewArray;

import io.github.dfa1.zstd.Zstd;
import io.github.dfa1.zstd.ZstdDecompressContext;
import io.github.dfa1.zstd.ZstdDecompressDictionary;
import io.github.dfa1.zstd.ZstdException;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.util.ArrayList;
import java.util.List;

/// Read-only decoder for `vortex.zstd`.
public final class ZstdEncodingDecoder implements EncodingDecoder {

    private static final int VIEW_SIZE = 16;
    private static final int MAX_INLINED_SIZE = 12;
    /// A data buffer's largest size: a view's offset is a `u32`, and Rust keeps its buffers under
    /// 2 GiB (`MAX_BUFFER_LEN`).
    private static final long MAX_BUFFER_SIZE = Integer.MAX_VALUE;

    // The io.github.dfa1.zstd binding is an OPTIONAL dependency: probe once so a reader
    // touching vortex.zstd without it gets an actionable message instead of a raw
    // NoClassDefFoundError surfacing from the first binding call.
    static final boolean ZSTD_BINDING_PRESENT =
            bindingPresent("io.github.dfa1.zstd.ZstdDecompressContext");

    /// Creates the decoder.
    public ZstdEncodingDecoder() {
    }

    /// Reports whether the named binding class is loadable — package-private and
    /// class-name-parameterized so both branches are unit-testable without the binding
    /// having to actually be absent from the classpath.
    ///
    /// @param className fully qualified class name to probe
    /// @return `true` if the class resolves, `false` if it is absent
    static boolean bindingPresent(String className) {
        try {
            Class.forName(className, false, ZstdEncodingDecoder.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException _) {
            return false;
        }
    }

    /// Fails with an actionable [VortexException] when the optional zstd binding is absent.
    ///
    /// @param present  whether the binding is on the classpath
    /// @param encoding the Zstd-backed encoding the file uses
    /// @throws VortexException naming the two artifacts to add, if `present` is `false`
    static void requireBinding(boolean present, EncodingId encoding) {
        if (!present) {
            throw new VortexException(encoding, "this file uses " + encoding.id() + ", but the "
                    + "optional zstd binding is not on the classpath — add io.github.dfa1.zstd:zstd "
                    + "and io.github.dfa1.zstd:zstd-platform (versions pinned by the vortex BOM)");
        }
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_ZSTD;
    }

    @Override
    public Array decode(DecodeContext ctx) {
        requireBinding(ZSTD_BINDING_PRESENT, EncodingId.VORTEX_ZSTD);
        MemorySegment metaSeg = ctx.metadata();
        ProtoZstdMetadata meta;
        try {
            meta = ProtoZstdMetadata.decode(metaSeg, 0, metaSeg.byteSize());
        } catch (IOException e) {
            throw new VortexException(EncodingId.VORTEX_ZSTD, "invalid metadata", e);
        }
        BoolArray validity = null;
        if (ctx.node().children().length > 0) {
            Array validityArray = ctx.decodeChild(0, DTypes.BOOL, ctx.rowCount());
            if (!(validityArray instanceof BoolArray ba)) {
                throw new VortexException(EncodingId.VORTEX_ZSTD,
                        "validity child decoded to unexpected type: " + validityArray.getClass().getSimpleName());
            }
            validity = ba;
        }

        int frameCount = meta.frames().size();
        long totalUncompressed = 0;
        for (int i = 0; i < frameCount; i++) {
            // Validate each frame's declared size (rejects negative / >2 GB) and accumulate
            // overflow-safely, so a crafted metadata cannot wrap the total to a small positive
            // value and under-allocate, nor drive arena.allocate negative. The per-frame cap also
            // guards the (int) narrowing at the asSlice call site in decompressFrames.
            int frameSize = IoBounds.toIntSize(meta.frames().get(i).uncompressed_size());
            try {
                totalUncompressed = Math.addExact(totalUncompressed, frameSize);
            } catch (ArithmeticException e) {
                throw new VortexException(EncodingId.VORTEX_ZSTD,
                        "total uncompressed size overflows", e);
            }
        }

        MemorySegment decompressed = decompressFrames(ctx, meta, frameCount, totalUncompressed);

        if (validity == null) {
            return buildArray(ctx.dtype(), ctx.rowCount(), decompressed, ctx);
        } else {
            return buildNullableArray(ctx.dtype(), ctx.rowCount(), decompressed, validity, ctx);
        }
    }

    private static Array buildNullableArray(
            DType dtype, long rowCount, MemorySegment validValues, BoolArray validity, DecodeContext ctx) {
        Array child;
        if (dtype instanceof DType.Primitive dt) {
            child = buildScatteredPrimitive(dt, rowCount, validValues, validity, ctx);
        } else if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            child = buildVarBinViews(dtype.withNullable(false), rowCount, validValues, validity, ctx.arena(), MAX_BUFFER_SIZE);
        } else {
            throw new VortexException(EncodingId.VORTEX_ZSTD, "unsupported nullable dtype: " + dtype);
        }
        return new MaskedArray(child, validity);
    }

    private static Array buildScatteredPrimitive(
            DType.Primitive dt, long rowCount, MemorySegment validValues, BoolArray validity, DecodeContext ctx) {
        int byteSize = dt.ptype().byteSize();
        MemorySegment out = ctx.arena().allocate(rowCount * byteSize);
        long readPos = 0;
        long available = validValues.byteSize();
        for (long i = 0; i < rowCount; i++) {
            if (validity.getBoolean(i)) {
                // The frames' declared sizes come from untrusted metadata (absent metadata means
                // zero frames), so they may hold fewer values than the validity marks valid
                if (readPos + byteSize > available) {
                    throw new VortexException(EncodingId.VORTEX_ZSTD, "frames hold fewer values than the "
                            + "validity marks valid: " + available + " bytes");
                }
                MemorySegment.copy(validValues, readPos, out, i * byteSize, byteSize);
                readPos += byteSize;
            }
        }
        DType.Primitive nonNull = new DType.Primitive(dt.ptype(), false);
        return MaterializedArrays.of(nonNull, nonNull.ptype(), rowCount, out);
    }

    private static MemorySegment decompressFrames(
            DecodeContext ctx,
            ProtoZstdMetadata meta,
            int frameCount,
            long totalUncompressed) {
        // Zero-copy: decompress each native frame straight into its slice of the arena output,
        // no heap byte[] bounce. The mmap'd file buffers are already native; the scratch arena
        // only services the heap segments unit tests hand in.
        //
        // Buffer layout mirrors the Rust reference: with a shared dictionary, buffer[0] is the
        // dictionary and the frames follow at buffer[1..]; without one, the frames start at
        // buffer[0]. The frames count is metadata-driven either way.
        boolean hasDictionary = meta.dictionary_size() != 0;
        int frameBufferBase = hasDictionary ? 1 : 0;
        MemorySegment out = ctx.arena().allocate(totalUncompressed);
        try (ZstdDecompressContext dctx = Zstd.newDecompressContext();
             Arena scratch = Arena.ofConfined()) {
            try (ZstdDecompressDictionary dictionary = hasDictionary
                                                           ? digestDictionary(asNative(ctx.buffer(0), scratch), meta.dictionary_size())
                                                           : null) {
                long outOffset = 0;
                for (int i = 0; i < frameCount; i++) {
                    MemorySegment src = asNative(ctx.buffer(frameBufferBase + i), scratch);
                    int uncompSize = IoBounds.toIntSize(meta.frames().get(i).uncompressed_size());
                    MemorySegment dst = out.asSlice(outOffset, uncompSize);
                    decompressFrame(dctx, dst, src, dictionary, EncodingId.VORTEX_ZSTD, i);
                    outOffset += uncompSize;
                }
            }
        }
        return out;
    }

    /// Digests the raw dictionary bytes carried in `dictBuffer` into a reusable native
    /// decompression dictionary shared by every frame in this segment.
    ///
    /// Zero-copy: the dictionary buffer (an mmap'd native slice in production) is handed straight
    /// to `ZSTD_createDDict`, which copies it into its own native allocation. No heap `byte[]`
    /// bounce.
    ///
    /// `declaredSize` is the metadata's `dictionary_size`; it must match the dictionary buffer's
    /// byte size (the Rust reference enforces the same invariant), otherwise the segment is
    /// malformed and we fail fast rather than digest a truncated dictionary.
    private static ZstdDecompressDictionary digestDictionary(MemorySegment dictBuffer, long declaredSize) {
        if (dictBuffer.byteSize() != declaredSize) {
            throw new VortexException(EncodingId.VORTEX_ZSTD,
                    "dictionary size metadata " + declaredSize
                            + " does not match buffer size " + dictBuffer.byteSize());
        }
        return Zstd.newDecompressDictionary(dictBuffer);
    }

    /// Returns `seg` unchanged when it is already native (the production mmap path); otherwise
    /// copies it into `scratch` so the zero-copy native API can read it.
    /// Decompresses one Zstd frame into exactly `dst`. A corrupt frame, or one whose content does
    /// not fill `dst` exactly, throws [VortexException]: the binding reports frame errors as its
    /// own unchecked `ZstdException`, which must not escape the reader (ADR 0003).
    ///
    /// @param dctx       decompression context
    /// @param dst        output slice, sized to the frame's declared uncompressed size
    /// @param src        the compressed frame, native
    /// @param dictionary shared dictionary, or `null`
    /// @param encoding   the encoding being decoded, for error attribution
    /// @param frame      frame index, for the error message
    static void decompressFrame(ZstdDecompressContext dctx, MemorySegment dst, MemorySegment src,
            ZstdDecompressDictionary dictionary, EncodingId encoding, int frame) {
        long written;
        try {
            written = dictionary == null ? dctx.decompress(dst, src) : dctx.decompress(dst, src, dictionary);
        } catch (ZstdException e) {
            throw new VortexException(encoding, "frame " + frame + ": " + e.getMessage(), e);
        }
        if (written != dst.byteSize()) {
            throw new VortexException(encoding,
                    "frame " + frame + ": expected " + dst.byteSize() + " bytes, got " + written);
        }
    }

    static MemorySegment asNative(MemorySegment seg, Arena scratch) {
        if (seg.isNative()) {
            return seg;
        }
        MemorySegment copy = scratch.allocate(Math.max(seg.byteSize(), 1));
        MemorySegment.copy(seg, 0, copy, 0, seg.byteSize());
        return copy.asSlice(0, seg.byteSize());
    }

    private static Array buildArray(DType dtype, long n, MemorySegment decompressed, DecodeContext ctx) {
        if (dtype instanceof DType.Primitive dt) {
            return MaterializedArrays.of(dt, dt.ptype(), n, decompressed);
        }
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            return buildVarBinViews(dtype, n, decompressed, null, ctx.arena(), MAX_BUFFER_SIZE);
        }
        throw new VortexException(EncodingId.VORTEX_ZSTD, "unsupported dtype: " + dtype);
    }

    /// Builds the rows as views over the decompressed `[len: u32][bytes]` records, as Rust does
    /// (`vortex-zstd`'s `try_reconstruct_views`): the records already hold the values contiguously,
    /// so a view references them in place instead of copying each one out (#924). One pass reads
    /// each length, checks its record lies within `data`, and writes the row's 16-byte view: up to
    /// 12 bytes inline, else the 4-byte prefix, the data buffer and the offset in it. A data buffer
    /// stays under 2 GiB, so a view's offset fits its `u32`: a record that would end past that
    /// starts the next buffer, a slice of `data` from the record on.
    ///
    /// @param dtype         the column's Utf8 or Binary dtype, as the array's
    /// @param n             rows
    /// @param data          the decompressed records, one per valid row
    /// @param validity      row validity, or `null` when every row is valid; an invalid row has
    ///                      no record and gets an empty view
    /// @param arena         allocator for the views
    /// @param maxBufferSize largest data buffer; [#MAX_BUFFER_SIZE] but in tests
    /// @return the rows
    static VarBinViewArray buildVarBinViews(
            DType dtype, long n, MemorySegment data, BoolArray validity, SegmentAllocator arena, long maxBufferSize) {
        // Every valid row's record needs its 4-byte length, so frames too short for the valid
        // rows are malformed: rejected here, before the views are sized from the untrusted row
        // count, which would otherwise allocate first and fail as OutOfMemoryError.
        long valid = validity == null ? n : countValid(validity, n);
        if (valid > data.byteSize() / 4) {
            throw new VortexException(EncodingId.VORTEX_ZSTD, "frames of " + data.byteSize()
                    + " bytes cannot hold " + valid + " valid rows");
        }
        long viewBytes;
        try {
            viewBytes = Math.multiplyExact(n, VIEW_SIZE);
        } catch (ArithmeticException e) {
            throw new VortexException(EncodingId.VORTEX_ZSTD, n + " rows overflow their views", e);
        }
        MemorySegment views = arena.allocate(viewBytes, VIEW_SIZE);
        ViewWriter writer = new ViewWriter(data, views, maxBufferSize);
        if (validity == null) {
            for (long i = 0; i < n; i++) {
                writer.next(i);
            }
        } else {
            for (long i = 0; i < n; i++) {
                if (validity.getBoolean(i)) {
                    writer.next(i);
                } else {
                    writer.empty(i);
                }
            }
        }
        writer.requireEnd();
        return new VarBinViewArray(dtype, n, views, writer.buffers());
    }

    private static long countValid(BoolArray validity, long n) {
        long valid = 0;
        for (long i = 0; i < n; i++) {
            if (validity.getBoolean(i)) {
                valid++;
            }
        }
        return valid;
    }

    /// The cursor over the records and the data buffers cut so far, for [#buildVarBinViews].
    private static final class ViewWriter {
        private final MemorySegment data;
        private final MemorySegment views;
        private final long size;
        private final long maxBufferSize;
        private final List<MemorySegment> buffers = new ArrayList<>();
        private long pos;
        private long bufferStart;

        ViewWriter(MemorySegment data, MemorySegment views, long maxBufferSize) {
            this.data = data;
            this.views = views;
            this.size = data.byteSize();
            this.maxBufferSize = maxBufferSize;
        }

        /// Reads the next record and writes it as row `row`'s view.
        void next(long row) {
            if (size - pos < 4) {
                throw new VortexException(EncodingId.VORTEX_ZSTD, "frames end inside the length of row " + row
                        + ": " + size + " bytes");
            }
            int len = data.get(VortexFormat.LE_INT, pos);
            long start = pos + 4;
            if (len < 0 || len > size - start) {
                throw new VortexException(EncodingId.VORTEX_ZSTD, "row " + row + " of " + len
                        + " bytes at " + start + " overruns the frames' " + size + " bytes");
            }
            long view = row * VIEW_SIZE;
            views.set(VortexFormat.LE_INT, view, len);
            if (len <= MAX_INLINED_SIZE) {
                inline(view, start, len);
            } else {
                if (start + len - bufferStart > maxBufferSize) {
                    buffers.add(data.asSlice(bufferStart, start - bufferStart));
                    bufferStart = start;
                }
                views.set(VortexFormat.LE_INT, view + 4, data.get(VortexFormat.LE_INT, start));
                views.set(VortexFormat.LE_INT, view + 8, buffers.size());
                views.set(VortexFormat.LE_INT, view + 12, (int) (start - bufferStart));
            }
            pos = start + len;
        }

        /// Rejects frames holding more than one record per valid row, as Rust does.
        void requireEnd() {
            if (pos != size) {
                throw new VortexException(EncodingId.VORTEX_ZSTD, "frames hold " + (size - pos)
                        + " bytes past the last valid row's value");
            }
        }

        /// Writes row `row`'s view as an empty value: a null row, which has no record.
        void empty(long row) {
            long view = row * VIEW_SIZE;
            views.set(VortexFormat.LE_LONG, view, 0L);
            views.set(VortexFormat.LE_LONG, view + 8, 0L);
        }

        /// The data buffers the long views reference: every one cut so far, then the rest of `data`.
        MemorySegment[] buffers() {
            buffers.add(data.asSlice(bufferStart));
            return buffers.toArray(MemorySegment[]::new);
        }

        // The value's bytes into the view's last 12, zero past `len`. Two wide loads when 12 bytes
        // are readable from `start`, which every record but the last few has; else a copy.
        private void inline(long view, long start, int len) {
            if (size - start >= MAX_INLINED_SIZE) {
                long lo = data.get(VortexFormat.LE_LONG, start);
                long hi = data.get(VortexFormat.LE_INT, start + 8);
                if (len < 8) {
                    lo &= (1L << (len * 8)) - 1;
                    hi = 0;
                } else {
                    hi &= (1L << ((len - 8) * 8)) - 1;
                }
                views.set(VortexFormat.LE_LONG, view + 4, lo);
                views.set(VortexFormat.LE_INT, view + 12, (int) hi);
            } else {
                views.set(VortexFormat.LE_LONG, view + 4, 0L);
                views.set(VortexFormat.LE_INT, view + 12, 0);
                MemorySegment.copy(data, start, views, view + 4, len);
            }
        }
    }
}
