package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.IntConsumer;

/// Arrow StringView / BinaryView [VarBinArray].
///
/// Each row is a 16-byte view in `views`: bytes 0-3 are the u32 size; for
/// sizes ≤ 12 bytes the data is inlined in bytes 4..15; for sizes > 12 bytes
/// bytes 4-7 hold a 4-byte prefix (ignored on read), bytes 8-11 the u32 buffer
/// index into `dataBufs`, and bytes 12-15 the u32 offset within that
/// buffer. Per-row accessors resolve the view on demand — no concat or
/// materialization at construction time.
///
/// [#bytesSegment()] returns [MemorySegment#NULL] because there is
/// no single contiguous bytes segment; callers needing one must materialize via
/// the typed accessors.
///
/// @param dtype    logical element type (Utf8 or Binary)
/// @param length   total logical row count
/// @param views    16-byte view per row; length must be ≥ `length * 16`
/// @param dataBufs zero or more shared data buffers referenced by long views
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable refs that flow through pipelines without ever being compared.
public record VarBinViewArray(DType dtype, long length, MemorySegment views, MemorySegment[] dataBufs)
        implements VarBinArray {

    private static final int VIEW_SIZE = 16;
    private static final int MAX_INLINED_SIZE = 12;

    @Override
    public MemorySegment bytesSegment() {
        return MemorySegment.NULL;
    }

    /// No single contiguous segment — view rows reference shared data buffers.
    ///
    /// @return always empty
    @Override
    public Optional<MemorySegment> segmentIfPresent() {
        return Optional.empty();
    }

    @Override
    public int getByteLength(long i) {
        return checkedSize(views.get(VortexFormat.LE_INT, viewOffset(i)));
    }

    @Override
    public byte[] getBytes(long i) {
        long viewOff = viewOffset(i);
        int size = checkedSize(views.get(VortexFormat.LE_INT, viewOff));
        byte[] out = new byte[size];
        if (size <= MAX_INLINED_SIZE) {
            // Inlined data always fits the remaining 12 bytes of the view itself.
            MemorySegment.copy(views, viewOff + 4, MemorySegment.ofArray(out), 0, size);
        } else {
            long srcOffset = Integer.toUnsignedLong(views.get(VortexFormat.LE_INT, viewOff + 12));
            MemorySegment.copy(dataBuffer(i, viewOff, size), srcOffset, MemorySegment.ofArray(out), 0, size);
        }
        return out;
    }

    @Override
    public String getString(long i) {
        return new String(getBytes(i), StandardCharsets.UTF_8);
    }

    @Override
    public void forEachByteLength(IntConsumer c) {
        long n = length;
        // Sized once, outside the loop, so the per-row body stays uniform — same
        // trade-off as VarBinOffsetArray: a negative size on the wire still reaches the
        // consumer, and [#getBytes(long)] rejects it when the row is read.
        checkViewsExtent(n);
        for (long i = 0; i < n; i++) {
            c.accept(views.get(VortexFormat.LE_INT, i * VIEW_SIZE));
        }
    }

    @Override
    public VarBinArray limited(long rows) {
        if (rows >= length) {
            return this;
        }
        checkViewsExtent(rows);
        return new VarBinViewArray(dtype, rows, views.asSlice(0, rows * VIEW_SIZE), dataBufs);
    }

    /// Copies the rows into one contiguous bytes segment with `I64` offsets, straight from the
    /// views and data buffers: no `byte[]` per row, as [VarBinArray#toOffsetMode] would otherwise
    /// take. A view that is malformed (negative size, missing buffer, bytes past its buffer) throws
    /// [VortexException], as [#getBytes(long)] does.
    ///
    /// @param arena allocator for the bytes and offsets
    /// @return the same rows as a [VarBinOffsetArray]
    VarBinOffsetArray toOffsetModeBulk(SegmentAllocator arena) {
        long n = length;
        checkViewsExtent(n);
        long total = 0;
        for (long i = 0; i < n; i++) {
            total += checkedSize(views.get(VortexFormat.LE_INT, i * VIEW_SIZE));
        }
        MemorySegment bytes = arena.allocate(Math.max(total, 1));
        MemorySegment offsets = arena.allocate((n + 1) * Long.BYTES, Long.BYTES);
        offsets.setAtIndex(VortexFormat.LE_LONG, 0, 0L);
        long at = 0;
        for (long i = 0; i < n; i++) {
            long view = i * VIEW_SIZE;
            int size = views.get(VortexFormat.LE_INT, view);
            if (size <= MAX_INLINED_SIZE) {
                MemorySegment.copy(views, view + 4, bytes, at, size);
            } else {
                long srcOffset = Integer.toUnsignedLong(views.get(VortexFormat.LE_INT, view + 12));
                MemorySegment.copy(dataBuffer(i, view, size), srcOffset, bytes, at, size);
            }
            at += size;
            offsets.setAtIndex(VortexFormat.LE_LONG, i + 1, at);
        }
        return new VarBinOffsetArray(dtype, n, bytes.asReadOnly(), offsets, PType.I64);
    }

    // The data buffer a long view references, checked to hold its `size` bytes at its offset.
    private MemorySegment dataBuffer(long row, long view, int size) {
        int bufferIndex = views.get(VortexFormat.LE_INT, view + 8);
        long srcOffset = Integer.toUnsignedLong(views.get(VortexFormat.LE_INT, view + 12));
        if (bufferIndex < 0 || bufferIndex >= dataBufs.length) {
            throw new VortexException("varbin view at row " + row + " references data buffer "
                    + bufferIndex + " of " + dataBufs.length);
        }
        MemorySegment buf = dataBufs[bufferIndex];
        if (srcOffset + size > buf.byteSize()) {
            throw new VortexException("varbin view bytes [" + srcOffset + ", "
                    + (srcOffset + size) + ") out of range for data buffer " + bufferIndex
                    + " of " + buf.byteSize() + " bytes");
        }
        return buf;
    }

    /// Byte offset of view `i`, rejecting a row the views segment does not cover.
    ///
    /// @param i zero-based row index
    /// @return the byte offset of the 16-byte view for row `i`
    private long viewOffset(long i) {
        long off = i * VIEW_SIZE;
        if (i < 0 || off + VIEW_SIZE > views.byteSize()) {
            throw new VortexException("varbin view index " + i
                    + " out of range for a views segment of " + views.byteSize() + " bytes");
        }
        return off;
    }

    /// Verifies the views segment holds `rows` complete 16-byte views.
    ///
    /// @param rows number of rows whose views are about to be read
    private void checkViewsExtent(long rows) {
        if (rows > views.byteSize() / VIEW_SIZE) {
            throw new VortexException("varbin views segment of " + views.byteSize()
                    + " bytes holds fewer than " + rows + " views");
        }
    }

    /// Rejects a negative element size read from a view header, which would otherwise
    /// reach `new byte[size]` as a `NegativeArraySizeException` (ADR 0003).
    ///
    /// @param size element size read from the view
    /// @return `size` when it is non-negative
    private static int checkedSize(int size) {
        if (size < 0) {
            throw new VortexException("negative varbin view size " + size);
        }
        return size;
    }
}
