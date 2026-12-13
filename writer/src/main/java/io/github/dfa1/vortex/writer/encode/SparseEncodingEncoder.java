package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.PTypeIO;
import io.github.dfa1.vortex.core.proto.ProtoNullValue;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.core.proto.ProtoSparseMetadata;

import java.lang.foreign.MemorySegment;
import java.util.Set;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Write-only encoder for `vortex.sparse`.
public final class SparseEncodingEncoder implements EncodingEncoder {

    /// This encoding, barred from its own children: the values child keeps the input dtype, so
    /// without this the cascade could sparse-encode the sparse values.
    private static final Set<EncodingId> SELF = Set.of(EncodingId.VORTEX_SPARSE);

    /// The encodings strictly increasing unique positions bar, sparse's indices and a list's rows:
    /// Rust's integer dict, run-end, RLE and sparse schemes.
    private static final Set<EncodingId> POSITIONS_EXCLUDED = Set.of(EncodingId.VORTEX_DICT,
            EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE, EncodingId.VORTEX_SPARSE);

    /// For the sample variant of the null-dominated scheme, the narrowest index type the whole
    /// array needs, which the sample's indices are widened to; `null` for the scheme itself.
    private final PType minIndexPType;

    /// Creates the encoder.
    public SparseEncodingEncoder() {
        this(null);
    }

    /// Rust's `NullDominatedSparseSampleScheme`: the null-dominated encode on a sample, its indices
    /// at least as wide as `minIndexPType`, so a sample of an array past 65,536 rows is not priced
    /// with `u16` indices its array cannot have.
    private SparseEncodingEncoder(PType minIndexPType) {
        this.minIndexPType = minIndexPType;
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_SPARSE;
    }

    /// Primitives, and text, which only Rust's null-dominated string scheme sparse-encodes.
    @Override
    public boolean accepts(DType dtype) {
        return dtype instanceof DType.Primitive || dtype instanceof DType.Utf8;
    }

    /// A nullable array keeps its nulls in the fill or the patch values, as Rust's
    /// `Sparse::encode` does.
    @Override
    public boolean acceptsNullable(DType dtype) {
        return accepts(dtype);
    }

    @Override
    public StatsOptions statsOptions() {
        return StatsOptions.defaults().withTrackMostFrequent(true);
    }

    @Override
    public Estimate expectedRatio(DType dtype, ArrayAndStats data, EncodeContext ctx) {
        if (dtype instanceof DType.Utf8) {
            return NullDominatedText.estimate(data, ctx);
        }
        if (!(dtype instanceof DType.Primitive p)) {
            return Estimate.COMPLETE;
        }
        // An all-null array is a null constant, decided before any scheme
        int len = data.length();
        int nulls = data.nullCount();
        int valueCount = len - nulls;
        if (valueCount == 0) {
            return Estimate.SKIP;
        }
        int elemBytes = p.ptype().byteSize();
        // Rust 0.97 estimates a more than 90% null array on the shared sample, for integers and
        // floats alike, so sparse competes with the other schemes there with its children compressed
        if ((double) nulls / len > 0.9) {
            return nullDominatedEstimate(len, elemBytes, valueCount);
        }
        // Rust's float sparse scheme (NullDominatedSparseScheme) only takes the null-dominated
        // arrays above
        if (p.ptype().isFloating()) {
            return Estimate.SKIP;
        }
        // Rust's SparseScheme (schemes/integer/sparse.rs): the most frequent value becomes the fill
        // once it covers 90% of the valid rows. A capped scan proves no value reaches half.
        ArrayStats stats = data.stats();
        long top = stats.topFrequency();
        if (stats.distinctCapped() || top == valueCount || (double) top / valueCount < 0.9) {
            return Estimate.SKIP;
        }
        // nulls outnumbering the top value make a null fill, storing only the valid rows with no
        // patch bitmap; else every other row, null or not, is a patch keeping its validity
        boolean hasNulls = nulls > 0;
        if (nulls > top) {
            return sparseByteRatio(len, elemBytes, hasNulls, valueCount, false);
        }
        return sparseByteRatio(len, elemBytes, hasNulls, (int) (len - top), hasNulls);
    }

    /// Rust's `sparse_byte_ratio`: each patch costs its element plus an index as wide as the row
    /// count needs, and a bitmap when the patches keep their validity, against the array's
    /// elements and validity.
    static Estimate sparseByteRatio(int len, int elemBytes, boolean hasNulls, int patchCount,
                                    boolean patchHasValidity) {
        long validityBytes = hasNulls ? (len + 7L) / 8 : 0;
        long uncompressed = (long) len * elemBytes + validityBytes;
        int indexBytes = PType.narrowestUnsigned(Math.max(len - 1, 0)).byteSize();
        long patchValidity = patchHasValidity ? (patchCount + 7L) / 8 : 0;
        long compressed = (long) patchCount * (elemBytes + indexBytes) + patchValidity;
        if (compressed == 0 || compressed >= uncompressed) {
            return Estimate.SKIP;
        }
        return Estimate.ratio((double) uncompressed / compressed);
    }

    /// Rust's `null_dominated_sparse_estimate`: the null-filled sparse measured on the shared
    /// sample, its indices as wide as the whole array's; when no valid row falls in the sample,
    /// [#sparseByteRatio(int, int, boolean, int, boolean)] over the valid rows.
    private static Estimate nullDominatedEstimate(int len, int elemBytes, int valueCount) {
        SparseEncodingEncoder sample = new SparseEncodingEncoder(PType.narrowestUnsigned(Math.max(len - 1, 0)));
        return new TrialEstimate((compressor, dtype, input, ctx, bestRatio, sampled) -> {
            double ratio = sampled.applyAsDouble(sample);
            if (Double.isNaN(ratio)) {
                return sparseByteRatio(len, elemBytes, true, valueCount, false);
            }
            return Estimate.ratio(ratio);
        });
    }

    /// Cascade gate: skip unless analytic sparse size beats raw-bitpacked size.
    /// Cascade variant: exposes patch-index and patch-value buffers as ChildSlot so the
    /// cascade can further compress them (bitpack on small-range U16/U32 indices, bitpack
    /// on small-range mantissa values). Matches Rust which stacks bitpack on Sparse's
    /// children and produces ~50% smaller dict-code segments on taxi tolls_amount /
    /// Airport_fee / congestion_surcharge.
    @Override
    public CascadeStep encodeCascade(DType dtype, Object data, EncodeContext ctx) {
        if (dtype instanceof DType.Utf8) {
            return NullDominatedText.encodeCascade(dtype, data, ctx);
        }
        if (!(dtype instanceof DType.Primitive p)) {
            return CascadeStep.notApplicable();
        }
        if (data instanceof NullableData nullable) {
            return encodeNullableCascade(p, nullable, ctx);
        }
        if (minIndexPType != null) {
            // the sample variant prices a null fill, which an array without nulls cannot take
            return CascadeStep.notApplicable();
        }
        // `data` is the whole logical column -- the fill value and patch positions are derived
        // from it below -- so the column's bounds are just its bounds, patches included.
        MinMax stats = ZoneMapStats.of(dtype, data);
        PType ptype = p.ptype();
        int n = arrayLength(data, ptype);
        if (n == 0) {
            return CascadeStep.notApplicable();
        }
        long fill = fillBits(ptype, data);
        int elemBytes = ptype.byteSize();
        PType idxPtype = PType.narrowestUnsigned(n);
        int idxBytes = idxPtype.byteSize();
        int patchCost = idxBytes + elemBytes;
        int maxPatches = (int) Math.min(Integer.MAX_VALUE, ((long) n * elemBytes / 2L) / patchCost);
        List<Integer> patchIdx = new ArrayList<>();
        List<Long> patchBits = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long bits = readBits(data, ptype, i);
            if (bits != fill) {
                if (patchIdx.size() >= maxPatches) {
                    return CascadeStep.notApplicable();
                }
                patchIdx.add(i);
                patchBits.add(bits);
            }
        }
        int numPatches = patchIdx.size();
        // Rust rejects a sparse array without patches ("Patch indices must not be empty"); an
        // all-equal column is vortex.constant's job, so decline and let the next candidate run.
        if (numPatches == 0) {
            return CascadeStep.notApplicable();
        }

        Object valArr = PrimitiveArrays.fromBitsArray(
                patchBits.stream().mapToLong(Long::longValue).toArray(), ptype, EncodingId.VORTEX_SPARSE);
        int[] rows = patchIdx.stream().mapToInt(Integer::intValue).toArray();
        return step(p, scalar(ptype, fill), n, rows, idxPtype, valArr, stats, ctx);
    }

    /// Rust 0.97's sparse schemes on a nullable array. A float (only ever null-dominated here), the
    /// sample variant, and an integer whose nulls outnumber its most frequent value take a null fill:
    /// the valid rows are the patches, their values all valid, their indices narrowed to the last
    /// one (widened to [#minIndexPType] on a sample). Otherwise the most frequent valid value is the
    /// fill and every other row, null or not, is a patch, the values keeping the validity.
    private CascadeStep encodeNullableCascade(DType.Primitive dtype, NullableData data, EncodeContext ctx) {
        PType ptype = dtype.ptype();
        boolean[] validity = data.validity();
        int n = validity.length;
        int nulls = data.nullCount();
        if (nulls == n) {
            return CascadeStep.notApplicable();
        }
        MinMax stats = ZoneMapStats.of(dtype.withNullable(false), data);
        ArrayStats valueStats = ArrayStats.compute(ptype, data.validValues(),
                StatsOptions.defaults().withTrackMostFrequent(true));
        if (ptype.isFloating() || minIndexPType != null || nulls > valueStats.topFrequency()) {
            int[] idx = data.validIndices(nulls);
            PType idxPtype = PType.narrowestUnsigned(idx[idx.length - 1]);
            if (minIndexPType != null && idxPtype.byteSize() < minIndexPType.byteSize()) {
                idxPtype = minIndexPType;
            }
            boolean[] allValid = new boolean[idx.length];
            Arrays.fill(allValid, true);
            ProtoScalarValue nullFill = ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE);
            return step(dtype, nullFill, n, idx, idxPtype, new NullableData(data.validValues(), allValid), stats,
                    ctx);
        }
        PType idxPtype = PType.narrowestUnsigned(n);
        Object values = data.values();
        long fill = valueStats.mostFrequentBits();
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (!validity[i] || readBits(values, ptype, i) != fill) {
                count++;
            }
        }
        if (count == 0) {
            return CascadeStep.notApplicable();
        }
        int[] idx = new int[count];
        long[] bits = new long[count];
        boolean[] patchValidity = new boolean[count];
        for (int i = 0, p = 0; i < n; i++) {
            if (!validity[i] || readBits(values, ptype, i) != fill) {
                idx[p] = i;
                bits[p] = validity[i] ? readBits(values, ptype, i) : 0;
                patchValidity[p] = validity[i];
                p++;
            }
        }
        Object patchValues = PrimitiveArrays.fromBitsArray(bits, ptype, EncodingId.VORTEX_SPARSE);
        return step(dtype, scalar(ptype, fill), n, idx, idxPtype, new NullableData(patchValues, patchValidity),
                stats, ctx);
    }

    /// The sparse step, or Rust 0.97's `SparseScheme::refine`: with `vortex.patched.integer` allowed
    /// (the `unstable` edition), the integer scheme writes its patches around a constant fill
    /// instead. Its sample variant, an estimate only, is not refined.
    private CascadeStep step(DType.Primitive dtype, ProtoScalarValue fill, int n, int[] rows, PType idxPtype,
                             Object patchValues, MinMax stats, EncodeContext ctx) {
        if (dtype.ptype().isInteger() && minIndexPType == null
                && !ctx.excluded().contains(EncodingId.VORTEX_PATCHED_INTEGER)) {
            return patchedStep(dtype, fill, n, rows, patchValues, stats, ctx);
        }
        return cascadeStep(dtype, fill, rows, idxPtype, patchValues, stats, ctx);
    }

    /// Rust's `encode_patched_constant`: a `vortex.patched.integer` node over a `vortex.constant`
    /// base of the fill, the patches' positions local to their 1024-row chunk as `u16`, the patch
    /// values, and per chunk the index of its first patch, narrowed. The values and positions are
    /// open, barring what sparse's bar; the base and chunk offsets are kept as built.
    private static CascadeStep patchedStep(DType dtype, ProtoScalarValue fillScalar, int n, int[] rows,
                                           Object patchValues, MinMax stats, EncodeContext ctx) {
        ChunkPatches patches = ChunkPatches.of(n, rows);
        EncodeResult base = EncodeResult.simple(EncodingId.VORTEX_CONSTANT,
                EncodedBuffer.bytes(MemorySegment.ofArray(fillScalar.encode())));
        EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_PATCHED_INTEGER, patches.metadata(),
                new EncodeNode[4], new int[0]);
        List<ChildSlot> slots = List.of(
                new ChildSlot(dtype, base, 0, Set.of()),
                new ChildSlot(DTypes.U16, patches.localArray(), 1, POSITIONS_EXCLUDED),
                new ChildSlot(dtype, patchValues, 2, SELF),
                new ChildSlot(new DType.Primitive(patches.offsetsPtype(), false), patches.offsets(ctx), 3, Set.of()));
        return new CascadeStep(partialRoot, List.of(), slots, ZoneMapStats.minOf(stats), ZoneMapStats.maxOf(stats),
                true);
    }

    /// The sparse node with its fill scalar as the one owned buffer and the patch indices and
    /// values as open children, so the cascade compresses both: the indices bar the schemes
    /// pointless on increasing unique positions, the values sparse itself.
    private static CascadeStep cascadeStep(DType dtype, ProtoScalarValue fillScalar, int[] patchIdx, PType idxPtype,
                                           Object patchValues, MinMax stats, EncodeContext ctx) {
        return cascadeStep(dtype, fillScalar, patchIdx, idxPtype, POSITIONS_EXCLUDED, patchValues, SELF, stats,
                ctx);
    }

    /// [#cascadeStep(DType, ProtoScalarValue, int[], PType, Object, MinMax, EncodeContext)] with the
    /// encodings each child bars.
    private static CascadeStep cascadeStep(DType dtype, ProtoScalarValue fillScalar, int[] patchIdx, PType idxPtype,
                                           Set<EncodingId> idxExcluded, Object patchValues,
                                           Set<EncodingId> valuesExcluded, MinMax stats, EncodeContext ctx) {
        int numPatches = patchIdx.length;
        byte[] fillBytes = fillScalar.encode();
        MemorySegment fillBuf = ctx.arena().allocate(fillBytes.length);
        MemorySegment.copy(MemorySegment.ofArray(fillBytes), 0, fillBuf, 0, fillBytes.length);
        Object idxArr = PrimitiveArrays.fromIntsArray(patchIdx, idxPtype, EncodingId.VORTEX_SPARSE);
        ProtoPatchesMetadata patchesMeta = new ProtoPatchesMetadata(numPatches, 0L,
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(idxPtype.ordinal()), null, null, null);
        byte[] metaBytes = new ProtoSparseMetadata(patchesMeta).encode();
        EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_SPARSE,
                MemorySegment.ofArray(metaBytes),
                new EncodeNode[]{null, null}, new int[]{0});
        DType idxDtype = new DType.Primitive(idxPtype, false);
        ChildSlot idxSlot = new ChildSlot(idxDtype, idxArr, 0, idxExcluded);
        ChildSlot valSlot = new ChildSlot(dtype, patchValues, 1, valuesExcluded);
        return new CascadeStep(partialRoot, List.of(EncodedBuffer.bytes(fillBuf)), List.of(idxSlot, valSlot), ZoneMapStats.minOf(stats), ZoneMapStats.maxOf(stats), true);
    }

    /// Rust's `FixedSizeListSparseScheme::encode`: a null fill, the valid rows' positions narrowed to
    /// the largest, and the valid rows, which the caller has already compressed. The positions bar
    /// the integer dict, run-end, RLE and sparse schemes, pointless on increasing unique positions.
    ///
    /// @param dtype     the nullable fixed-size list dtype
    /// @param validRows the positions of the valid rows, increasing, at least one
    /// @param values    the valid rows, compressed
    /// @param ctx       the encode context
    /// @return the step whose open child is the positions
    static CascadeStep nullFilledList(DType dtype, int[] validRows, EncodeResult values, EncodeContext ctx) {
        return cascadeStep(dtype, ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE), validRows,
                PType.narrowestUnsigned(validRows[validRows.length - 1]), POSITIONS_EXCLUDED, values, Set.of(),
                null, ctx);
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        if (!(dtype instanceof DType.Primitive p)) {
            throw new VortexException(EncodingId.VORTEX_SPARSE,
                    "encode only supports Primitive dtype, got " + dtype);
        }
        PType ptype = p.ptype();
        int n = arrayLength(data, ptype);
        long fill = n == 0 ? 0L : fillBits(ptype, data);

        List<Integer> patchIdx = new ArrayList<>();
        List<Long> patchBits = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long bits = readBits(data, ptype, i);
            if (bits != fill) {
                patchIdx.add(i);
                patchBits.add(bits);
            }
        }

        int numPatches = patchIdx.size();
        PType idxPtype = PType.narrowestUnsigned(n);

        ProtoScalarValue fillScalar = scalar(ptype, fill);
        byte[] fillBytes = fillScalar.encode();
        MemorySegment fillBuf = ctx.arena().allocate(fillBytes.length);
        MemorySegment.copy(MemorySegment.ofArray(fillBytes), 0, fillBuf, 0, fillBytes.length);

        MemorySegment idxBuf = buildIdxBuf(patchIdx, idxPtype, numPatches, ctx);
        MemorySegment valBuf = buildValBuf(patchBits, ptype, numPatches, ctx);

        ProtoPatchesMetadata patchesMeta = new ProtoPatchesMetadata(
                numPatches,
                0L,
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(idxPtype.ordinal()),
                null,
                null,
                null
        );
        byte[] metaBytes = new ProtoSparseMetadata(patchesMeta).encode();

        EncodeNode idxNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 1);
        EncodeNode valNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 2);
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_SPARSE, MemorySegment.ofArray(metaBytes),
                new EncodeNode[]{idxNode, valNode}, new int[]{0});
        return new EncodeResult(root, List.of(EncodedBuffer.bytes(fillBuf), EncodedBuffer.of(idxBuf, idxPtype),
                EncodedBuffer.of(valBuf, ptype)), null, null).withStats(ZoneMapStats.of(dtype, data));
    }

    private static int arrayLength(Object data, PType ptype) {
        return switch (ptype) {
            case I8, U8 -> ((byte[]) data).length;
            case I16, U16, F16 -> ((short[]) data).length;
            case I32, U32 -> ((int[]) data).length;
            case I64, U64 -> ((long[]) data).length;
            case F32 -> ((float[]) data).length;
            case F64 -> ((double[]) data).length;
        };
    }

    private static long readBits(Object data, PType ptype, int i) {
        return switch (ptype) {
            case I8 -> ((byte[]) data)[i];
            case U8 -> Byte.toUnsignedLong(((byte[]) data)[i]);
            case I16 -> ((short[]) data)[i];
            case U16, F16 -> Short.toUnsignedLong(((short[]) data)[i]);
            case I32 -> ((int[]) data)[i];
            case U32 -> Integer.toUnsignedLong(((int[]) data)[i]);
            case I64, U64 -> ((long[]) data)[i];
            case F32 -> Float.floatToRawIntBits(((float[]) data)[i]);
            case F64 -> Double.doubleToRawLongBits(((double[]) data)[i]);
        };
    }

    /// The fill: the most frequent value's bits, as Rust's sparse compress takes it from the
    /// stats' `most_frequent_value`, widened the way [#readBits] widens.
    private static long fillBits(PType ptype, Object data) {
        return ArrayStats.compute(ptype, data, StatsOptions.defaults().withTrackMostFrequent(true)).mostFrequentBits();
    }

    private static ProtoScalarValue scalar(PType ptype, long bits) {
        return switch (ptype) {
            case I8, I16, I32, I64 -> ProtoScalarValue.ofInt64Value(bits);
            case U8, U16, U32, U64 -> ProtoScalarValue.ofUint64Value(bits);
            case F16 -> ProtoScalarValue.ofF16Value(Short.toUnsignedLong((short) bits));
            case F32 -> ProtoScalarValue.ofF32Value(Float.intBitsToFloat((int) bits));
            case F64 -> ProtoScalarValue.ofF64Value(Double.longBitsToDouble(bits));
        };
    }

    private static MemorySegment buildIdxBuf(List<Integer> patchIdx, PType idxPtype, int numPatches, EncodeContext ctx) {
        int elemBytes = idxPtype.byteSize();
        MemorySegment seg = ctx.arena().allocate(Math.max(1L, (long) numPatches * elemBytes), elemBytes);
        for (int i = 0; i < numPatches; i++) {
            PTypeIO.set(seg, (long) i * elemBytes, idxPtype, patchIdx.get(i));
        }
        return seg;
    }

    private static MemorySegment buildValBuf(List<Long> patchBits, PType ptype, int numPatches, EncodeContext ctx) {
        int elemBytes = ptype.byteSize();
        MemorySegment seg = ctx.arena().allocate(Math.max(1L, (long) numPatches * elemBytes), elemBytes);
        for (int i = 0; i < numPatches; i++) {
            PTypeIO.set(seg, (long) i * elemBytes, ptype, patchBits.get(i));
        }
        return seg;
    }

    /// Rust 0.97's `NullDominatedSparseScheme` for text (`schemes/string/sparse.rs`): a column more
    /// than 90% null keeps only its valid rows, as patches under a null fill, and the other text
    /// schemes compress those values.
    private static final class NullDominatedText {

        /// Rust's `BinaryView`: the bytes a row costs in a canonical text array.
        private static final int VIEW_BYTES = 16;
        /// `SAMPLE_RUNS` runs of `SAMPLE_RUN_LEN` valid values make the trial's sample.
        private static final int SAMPLE_RUNS = 16;
        private static final int SAMPLE_RUN_LEN = 64;
        /// The indices bar sparse and dict, pointless on increasing unique positions; the values
        /// bar nothing, as being all valid no sparse estimate takes them.
        private static final Set<EncodingId> INDICES_EXCLUDED = Set.of(EncodingId.VORTEX_SPARSE, EncodingId.VORTEX_DICT);

        private NullDominatedText() {
        }

        /// `expected_compression_ratio`: sparse drops the views of the null rows and adds an index per
        /// value. Past the cascade the values keep their bytes; otherwise a trial compresses a sample
        /// of them, unless the indices alone cannot beat the best estimate so far.
        static Estimate estimate(ArrayAndStats data, EncodeContext ctx) {
            if (!(data.data() instanceof NullableData nullable)) {
                return Estimate.SKIP;
            }
            int len = nullable.length();
            int nulls = nullable.nullCount();
            int valueCount = len - nulls;
            if (valueCount == 0 || (double) nulls / len <= 0.9) {
                return Estimate.SKIP;
            }
            long before = CascadingCompressor.viewBytes(nullable, Integer.MAX_VALUE, 0L);
            long values = before - (long) nulls * VIEW_BYTES;
            long indices = (long) valueCount * PType.narrowestUnsigned(len - 1L).byteSize();
            if (ctx.finishedCascading()) {
                return Estimate.ratio((double) before / (values + indices));
            }
            return new TrialEstimate((compressor, dtype, input, trialCtx, bestRatio, sampled) -> {
                double maxRatio = (double) before / indices;
                if (bestRatio != null && maxRatio <= bestRatio) {
                    return Estimate.SKIP;
                }
                NullableData sample = sampleValues(validRows(nullable));
                long sampleBefore = CascadingCompressor.viewBytes(sample, Integer.MAX_VALUE, 0L);
                // A subsample is measured as a sample, so constant detection cannot collapse a
                // uniform subsample and the string trainers take their sample settings.
                EncodeContext valuesCtx = valuesContext(trialCtx);
                if (sample.length() < valueCount) {
                    valuesCtx = valuesCtx.withSampling();
                }
                EncodeResult compressed = compressor.encode(dtype, sample, valuesCtx);
                long sampleAfter = CascadingCompressor.totalBytes(compressed);
                if (sampleBefore == 0 || sampleAfter == 0) {
                    return Estimate.SKIP;
                }
                // A symbol table or token dictionary is paid once for all the values, not scaled
                // with the sample.
                long fixed = Math.min(CascadingCompressor.fixedBytes(compressed), sampleAfter);
                double compressedValues = fixed + values * (double) (sampleAfter - fixed) / sampleBefore;
                return Estimate.ratio(before / (compressedValues + indices));
            });
        }

        /// `Sparse::encode` with no fill on a null-dominated array: a null fill, the valid rows'
        /// positions narrowed to their largest, and the valid values as an all-valid array.
        static CascadeStep encodeCascade(DType dtype, Object data, EncodeContext ctx) {
            if (!(data instanceof NullableData nullable) || nullable.nullCount() <= 0.9 * nullable.length()
                    || nullable.nullCount() == nullable.length()) {
                return CascadeStep.notApplicable();
            }
            int[] idx = nullable.validIndices(nullable.nullCount());
            MinMax stats = ZoneMapStats.of(dtype.withNullable(false), nullable);
            return cascadeStep(dtype, ProtoScalarValue.ofNullValue(ProtoNullValue.NULL_VALUE), idx,
                    PType.narrowestUnsigned(idx[idx.length - 1]), INDICES_EXCLUDED, validRows(nullable), Set.of(),
                    stats, ctx);
        }

        /// The valid rows alone, all valid, as Rust's filter of the array leaves them.
        private static NullableData validRows(NullableData nullable) {
            byte[][] rows = VarBinBytes.toByteArrays(nullable.values());
            boolean[] validity = nullable.validity();
            byte[][] valid = new byte[rows.length - nullable.nullCount()][];
            for (int i = 0, p = 0; i < rows.length; i++) {
                if (validity[i]) {
                    valid[p++] = rows[i];
                }
            }
            return allValid(valid);
        }

        /// `sample_values`: `SAMPLE_RUNS` evenly spaced runs of the values, or all of them if they
        /// are few.
        private static NullableData sampleValues(NullableData values) {
            byte[][] rows = (byte[][]) values.values();
            if (rows.length <= SAMPLE_RUNS * SAMPLE_RUN_LEN) {
                return values;
            }
            byte[][] sample = new byte[SAMPLE_RUNS * SAMPLE_RUN_LEN][];
            for (int run = 0; run < SAMPLE_RUNS; run++) {
                int start = (int) ((long) run * rows.length / SAMPLE_RUNS);
                System.arraycopy(rows, start, sample, run * SAMPLE_RUN_LEN, SAMPLE_RUN_LEN);
            }
            return allValid(sample);
        }

        private static NullableData allValid(byte[][] rows) {
            boolean[] validity = new boolean[rows.length];
            Arrays.fill(validity, true);
            return new NullableData(rows, validity);
        }

        /// The context the values child is compressed under (Rust's `compress_child` of child 0),
        /// as the cascade derives it for the values slot.
        private static EncodeContext valuesContext(EncodeContext ctx) {
            return ctx.withDecrementedDepth().withTrace(ctx.trace().child(EncodingId.VORTEX_SPARSE, 1));
        }
    }
}
