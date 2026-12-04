package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.ReadRegistry;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;

/// Decoding context passed to each [EncodingDecoder].
///
/// Buffers are [MemorySegment] slices materialized from the file's segment table;
/// children are decoded recursively via [#decodeChild(int)].
/// The arena is scoped to one chunk epoch — all decode output allocated from it is
/// valid until the next chunk is opened.
///
/// @param node           the array node describing this encoding's tree structure
/// @param dtype          logical type expected for the decoded array
/// @param rowCount       number of logical rows to decode
/// @param segmentBuffers    all segment buffers for the current flat segment, indexed by segment position
/// @param registry          read registry used for recursive child decoding
/// @param arena             allocator for decode output; lifetime matches the current chunk epoch
/// @param bufferAlignments  the alignment in bytes each segment buffer declares, indexed as
///                          `segmentBuffers`, or `null` when unknown (a context built by hand)
@SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
public record DecodeContext(
        ArrayNode node,
        DType dtype,
        long rowCount,
        MemorySegment[] segmentBuffers,
        ReadRegistry registry,
        SegmentAllocator arena,
        int[] bufferAlignments) {

    /// A context whose buffers declare no alignment, so [#bufferAligned(int, int)] trusts them.
    ///
    /// @param node           the array node describing this encoding's tree structure
    /// @param dtype          logical type expected for the decoded array
    /// @param rowCount       number of logical rows to decode
    /// @param segmentBuffers all segment buffers for the current flat segment, indexed by segment position
    /// @param registry       read registry used for recursive child decoding
    /// @param arena          allocator for decode output; lifetime matches the current chunk epoch
    public DecodeContext(ArrayNode node, DType dtype, long rowCount, MemorySegment[] segmentBuffers,
                         ReadRegistry registry, SegmentAllocator arena) {
        this(node, dtype, rowCount, segmentBuffers, registry, arena, null);
    }

    /// A context for another node over the same segment buffers, such as a child.
    ///
    /// @param node     the node to decode
    /// @param dtype    logical type expected for the decoded array
    /// @param rowCount number of logical rows to decode
    /// @return the context, sharing this one's buffers, their alignments, registry and arena
    public DecodeContext derive(ArrayNode node, DType dtype, long rowCount) {
        return new DecodeContext(node, dtype, rowCount, segmentBuffers, registry, arena, bufferAlignments);
    }

    /// Recursively decode child `i` using this context's dtype and row count.
    ///
    /// @param i zero-based child index within this node's children array
    /// @return the decoded [Array] for child `i`
    public Array decodeChild(int i) {
        var childCtx = derive(child(i), dtype, rowCount);
        return registry.decode(childCtx);
    }

    /// Recursively decode child `i` with an explicit dtype and row count.
    ///
    /// Use this overload when the child has a different logical type or length
    /// than the parent (e.g. run-end arrays, patch children, validity bitmaps).
    ///
    /// @param i        zero-based child index within this node's children array
    /// @param dtype    logical type to assign to the child context
    /// @param rowCount number of logical rows for the child
    /// @return the decoded [Array] for child `i`
    public Array decodeChild(int i, DType dtype, long rowCount) {
        var childCtx = derive(child(i), dtype, rowCount);
        return registry.decode(childCtx);
    }

    /// Recursively decode child `i` and return its primary backing segment.
    ///
    /// @param i zero-based child index within this node's children array
    /// @return the primary [MemorySegment] of the decoded child
    public MemorySegment decodeChildSegment(int i) {
        return decodeChildSegment(i, dtype, rowCount);
    }

    /// Recursively decode child `i` with an explicit dtype and row count, returning its primary segment.
    ///
    /// A primitive child's segment has one of the two legal shapes, checked here once for every
    /// decoder ([SegmentBroadcast#capacity(MemorySegment, int, long)]): at least `rowCount`
    /// elements, or exactly one (a constant child broadcast across every row).
    ///
    /// @param i        zero-based child index within this node's children array
    /// @param dtype    logical type to assign to the child context
    /// @param rowCount number of logical rows for the child
    /// @return the primary [MemorySegment] of the decoded child
    /// @throws io.github.dfa1.vortex.core.error.VortexException if the segment has neither shape
    public MemorySegment decodeChildSegment(int i, DType dtype, long rowCount) {
        var childCtx = derive(child(i), dtype, rowCount);
        MemorySegment segment = registry.decodeAsSegment(childCtx);
        if (dtype instanceof DType.Primitive p) {
            SegmentBroadcast.capacity(segment, p.ptype().byteSize(), rowCount);
        }
        return segment;
    }

    /// Returns buffer `bufferPosition` of child `i` without decoding that child.
    ///
    /// Package-private: it exists only so decoders that read a child's raw segment
    /// directly (the legacy dict layout) go through the same bounds-checked accessors as
    /// every other read instead of indexing the children and segment arrays by hand.
    ///
    /// @param i              zero-based child index within this node's children array
    /// @param bufferPosition zero-based index into the child's `bufferIndices` array
    /// @return the child's [MemorySegment] at that position
    MemorySegment childBuffer(int i, int bufferPosition) {
        var childCtx = derive(child(i), dtype, rowCount);
        return childCtx.buffer(bufferPosition);
    }

    /// Returns child `i` of this node, rejecting an index the node does not have.
    ///
    /// The child vector is shaped by untrusted file data — a node may declare fewer
    /// children than its encoding requires — so a missing child must fail as a
    /// [VortexException] rather than a raw `ArrayIndexOutOfBoundsException` (ADR 0003).
    ///
    /// @param i zero-based child index within this node's children array
    /// @return the child [ArrayNode]
    private ArrayNode child(int i) {
        ArrayNode[] children = node.children();
        if (i < 0 || i >= children.length) {
            throw new VortexException(node.encodingId(),
                    "child index " + i + " out of bounds for " + children.length + " child(ren)");
        }
        return children[i];
    }

    /// Materializes an already-decoded array into a flat primary segment, allocating lazy
    /// variants from this context's arena.
    ///
    /// Use when a decoder already holds a decoded child — e.g. after unwrapping a
    /// [io.github.dfa1.vortex.reader.array.MaskedArray] for its validity — and needs the
    /// raw buffer for a bulk read, rather than re-decoding via [#decodeChildSegment(int)].
    ///
    /// @param arr the decoded array to materialize
    /// @return the array's primary [MemorySegment]
    public MemorySegment materialize(Array arr) {
        return arr.materialize(arena);
    }

    /// Returns the number of segment buffers available to this context.
    ///
    /// @return the segment buffer count
    public int bufferCount() {
        return segmentBuffers.length;
    }

    /// Returns the buffer at position `i` in this node's bufferIndices.
    ///
    /// Both the position and the segment index it holds come from untrusted file data: a
    /// node may declare fewer buffers than its encoding reads, or point at a segment that
    /// does not exist. Either way the read fails as a [VortexException] rather than a raw
    /// `ArrayIndexOutOfBoundsException` (ADR 0003).
    ///
    /// @param i zero-based index into this node's `bufferIndices` array
    /// @return the [MemorySegment] for the referenced segment buffer
    public MemorySegment buffer(int i) {
        return segmentBuffers[segmentIndex(i)];
    }

    /// Whether the buffer at position `i` declares at least `alignment` bytes of alignment, as
    /// Rust checks a fixed-width buffer against its value type (`DecimalData::validate`). A
    /// context without declared alignments trusts every buffer.
    ///
    /// @param i         zero-based index into this node's `bufferIndices` array
    /// @param alignment the alignment in bytes the buffer's values need
    /// @return `true` when the declared alignment is at least `alignment`, or is unknown
    public boolean bufferAligned(int i, int alignment) {
        int segmentIndex = segmentIndex(i);
        return bufferAlignments == null || bufferAlignments[segmentIndex] >= alignment;
    }

    private int segmentIndex(int i) {
        int[] bufferIndices = node.bufferIndices();
        if (i < 0 || i >= bufferIndices.length) {
            throw new VortexException(node.encodingId(),
                    "buffer position " + i + " out of bounds for " + bufferIndices.length + " declared buffer(s)");
        }
        int segmentIndex = bufferIndices[i];
        if (segmentIndex < 0 || segmentIndex >= bufferCount()) {
            throw new VortexException(node.encodingId(),
                    "buffer index " + segmentIndex + " out of bounds for " + bufferCount() + " segment(s)");
        }
        return segmentIndex;
    }

    /// Returns the encoding-specific metadata bytes for this node; absent metadata is empty, as in
    /// Rust.
    ///
    /// @return the metadata [MemorySegment], never `null`
    public MemorySegment metadata() {
        return node.metadata();
    }
}
