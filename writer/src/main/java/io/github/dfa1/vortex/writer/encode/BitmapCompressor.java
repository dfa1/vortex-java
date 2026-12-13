package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.core.proto.ProtoRunEndMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.core.proto.ProtoSparseMetadata;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/// Rust 0.97's compression of a validity bitmap (`compress_bitmap` in `vortex-compressor`, with the
/// boolean schemes of `vortex-btrblocks/src/schemes/boolean.rs`): run-end over long runs, sparse
/// over a dominant value, whichever Rust estimates better, when either estimates better than the
/// bitmap. The result is kept only when its buffers are smaller than the bitmap's.
///
/// Rust compresses the bitmap from a fresh context, so its children cascade even below a parent
/// whose own cascade budget is spent.
final class BitmapCompressor {

    /// Rust's `MAX_CASCADE`, less the bitmap's own level.
    private static final int CHILD_DEPTH = 2;

    /// `BoolSparseScheme`'s fill scalar and constant patch-value scalar, 2 bytes each.
    private static final int SPARSE_SCALAR_OVERHEAD_BYTES = 4;

    /// `monotonic_index_exclusions`: the run ends and the sparse indices strictly increase, so
    /// Rust never tries dictionary, run-end, RLE or sparse on them.
    private static final Set<EncodingId> POSITIONS_EXCLUDED = Set.of(
            EncodingId.VORTEX_DICT, EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE, EncodingId.VORTEX_SPARSE);

    private BitmapCompressor() {
    }

    /// The validity child for `validity`: compressed as Rust compresses it, or the plain bitmap.
    ///
    /// @param validity per-row validity
    /// @param ctx      the encode context of the array the validity belongs to
    /// @return the encoded bitmap
    static EncodeResult compress(boolean[] validity, EncodeContext ctx) {
        EncodeResult bitmap = new BoolEncodingEncoder().encode(DTypes.BOOL, validity, ctx);
        int n = validity.length;
        // ponytail: all equal stays a bitmap. A validity reaching here never is (all nulls is a null
        // constant, all valid [#isAllValid(boolean[], EncodeContext)]); a bool column is when it has 16 rows or
        // fewer, where Rust keeps the bitmap too, or on a sample or with vortex.constant excluded,
        // where Rust would still try run-end: handle that if a sample's estimate ever matters.
        if (n == 0 || SimdOperationsSupport.preferred().allEqual(validity)) {
            return bitmap;
        }
        long bitmapBytes = (n + 7L) / 8;
        int trueCount = 0;
        int runs = 1;
        for (int i = 0; i < n; i++) {
            if (validity[i]) {
                trueCount++;
            }
            if (i > 0 && validity[i] != validity[i - 1]) {
                runs++;
            }
        }
        // Rust 0.97's estimates price positions at the width the encoders narrow them to: a run
        // costs an end as wide as the row count plus a value bit
        double runEndRatio = bitmapBytes / (runs * (PType.narrowestUnsigned(n).byteSize() + 0.125));
        double sparseRatio = sparseRatio(validity, trueCount, bitmapBytes);
        if (runEndRatio <= 1.0 && sparseRatio <= 1.0) {
            return bitmap;
        }
        EncodeContext children = EncodeContext.ofDepth(CHILD_DEPTH, ctx.arena(), ctx.registry(), ctx.excluded())
                .withTrace(ctx.trace());
        // ties go to run-end, registered first
        EncodeResult compressed;
        if (sparseRatio > runEndRatio) {
            compressed = sparse(validity, trueCount, children);
        } else {
            compressed = runEnd(validity, runs, children);
        }
        if (bufferBytes(compressed) >= bitmapBytes) {
            return bitmap;
        }
        return compressed;
    }

    /// `BoolSparseScheme`'s estimate: each exception costs an index as wide as the last exception's
    /// position, plus the two scalars; `0` (skipped) when even 1-byte indices cannot shrink the
    /// bitmap.
    private static double sparseRatio(boolean[] validity, int trueCount, long bitmapBytes) {
        int n = validity.length;
        boolean fill = trueCount > n / 2;
        int exceptions = fill ? n - trueCount : trueCount;
        if ((long) exceptions + SPARSE_SCALAR_OVERHEAD_BYTES >= bitmapBytes) {
            return 0;
        }
        int lastIndex = n - 1;
        while (validity[lastIndex] == fill) {
            lastIndex--;
        }
        int indexWidth = PType.narrowestUnsigned(lastIndex).byteSize();
        return bitmapBytes / ((double) exceptions * indexWidth + SPARSE_SCALAR_OVERHEAD_BYTES);
    }

    /// Whether Rust drops `validity` altogether: an all-true bitmap compresses to a
    /// `constant(true)` once that is smaller (from 17 rows on, as [CascadingCompressor] keeps
    /// bool arrays), and `child_to_validity` reads a true constant as all valid, which has no
    /// child. The patch values of a sparse with a null fill are one such array: every row valid.
    /// With `vortex.constant` excluded Rust's `resolve_all_valid_bitmap` keeps the bitmap.
    ///
    /// @param validity per-row validity
    /// @param ctx      the encode context, whose exclusions say whether a constant is allowed
    /// @return `true` when the array gets no validity child
    static boolean isAllValid(boolean[] validity, EncodeContext ctx) {
        return (validity.length + 7) / 8 > CascadingCompressor.CONSTANT_BOOL_BYTES
                && !ctx.excluded().contains(EncodingId.VORTEX_CONSTANT) && allTrue(validity);
    }

    /// Whether every row is valid, as Rust's `Mask::AllTrue`.
    ///
    /// @param validity per-row validity
    /// @return `true` when no row is null
    static boolean allTrue(boolean[] validity) {
        return validity.length == 0 || validity[0] && SimdOperationsSupport.preferred().allEqual(validity);
    }

    /// `BoolSparseScheme`: the majority value as the fill, the other rows' indices as the patches,
    /// whose values are one constant.
    private static EncodeResult sparse(boolean[] validity, int trueCount, EncodeContext ctx) {
        int n = validity.length;
        boolean fill = trueCount > n / 2;
        int[] indices = new int[fill ? n - trueCount : trueCount];
        int p = 0;
        for (int i = 0; i < n; i++) {
            if (validity[i] != fill) {
                indices[p++] = i;
            }
        }
        PType indexPType = PType.narrowestUnsigned(indices[indices.length - 1]);
        EncodeResult indexResult = fullCompressor(ctx).encode(
                new DType.Primitive(indexPType, false),
                PrimitiveArrays.fromIntsArray(indices, indexPType, EncodingId.VORTEX_SPARSE),
                ctx.withExcluded(POSITIONS_EXCLUDED).withTrace(ctx.trace().child(EncodingId.VORTEX_SPARSE, 0)));
        boolean[] patchValues = new boolean[indices.length];
        Arrays.fill(patchValues, !fill);
        EncodeResult valueResult = new ConstantEncodingEncoder().encode(DTypes.BOOL, patchValues, ctx);

        List<EncodedBuffer> buffers = new ArrayList<>();
        buffers.add(EncodedBuffer.bytes(MemorySegment.ofArray(ProtoScalarValue.ofBoolValue(fill).encode())));
        buffers.addAll(indexResult.encodedBuffers());
        EncodeNode indexNode = EncodeNode.remapBufferIndices(indexResult.rootNode(), 1);
        EncodeNode valueNode = EncodeNode.remapBufferIndices(valueResult.rootNode(), buffers.size());
        buffers.addAll(valueResult.encodedBuffers());
        byte[] metadata = new ProtoSparseMetadata(new ProtoPatchesMetadata(indices.length, 0L,
                ProtoPType.fromValue(indexPType.ordinal()), null, null, null)).encode();
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_SPARSE, MemorySegment.ofArray(metadata),
                new EncodeNode[]{indexNode, valueNode}, new int[]{0});
        return new EncodeResult(root, List.copyOf(buffers), null, null);
    }

    /// `BoolRunEndScheme`: each run's end, narrowed and cascaded, and its value as a plain bitmap.
    private static EncodeResult runEnd(boolean[] validity, int runs, EncodeContext ctx) {
        int n = validity.length;
        int[] ends = new int[runs];
        boolean[] values = new boolean[runs];
        int r = 0;
        for (int i = 1; i < n; i++) {
            if (validity[i] != validity[i - 1]) {
                values[r] = validity[i - 1];
                ends[r++] = i;
            }
        }
        values[r] = validity[n - 1];
        ends[r] = n;
        PType endsPType = PType.narrowestUnsigned(n);
        EncodeResult endsResult = fullCompressor(ctx).encode(
                new DType.Primitive(endsPType, false),
                PrimitiveArrays.fromIntsArray(ends, endsPType, EncodingId.VORTEX_RUNEND),
                ctx.withExcluded(POSITIONS_EXCLUDED).withTrace(ctx.trace().child(EncodingId.VORTEX_RUNEND, 0)));
        EncodeResult valuesResult = new BoolEncodingEncoder().encode(DTypes.BOOL, values, ctx);

        List<EncodedBuffer> buffers = new ArrayList<>(endsResult.encodedBuffers());
        EncodeNode valuesNode = EncodeNode.remapBufferIndices(valuesResult.rootNode(), buffers.size());
        buffers.addAll(valuesResult.encodedBuffers());
        byte[] metadata = new ProtoRunEndMetadata(ProtoPType.fromValue(endsPType.ordinal()), runs, 0L).encode();
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_RUNEND, MemorySegment.ofArray(metadata),
                new EncodeNode[]{endsResult.rootNode(), valuesNode}, new int[0]);
        return new EncodeResult(root, List.copyOf(buffers), null, null);
    }

    /// Rust's `compress_child`: the indices and ends go through the full compressor, whose
    /// constant check keeps a one-value array primitive instead of a 0-bit pack.
    private static CascadingCompressor fullCompressor(EncodeContext ctx) {
        return new CascadingCompressor(List.copyOf(ctx.registry().encoderMap().values()));
    }

    private static long bufferBytes(EncodeResult result) {
        long total = 0;
        for (MemorySegment buffer : result.buffers()) {
            total += buffer.byteSize();
        }
        return total;
    }
}
