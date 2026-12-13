package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.PTypeIO;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.proto.ProtoALPMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;

import java.lang.foreign.MemorySegment;
import java.util.Set;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Write-only encoder for `vortex.alp`.
public final class AlpEncodingEncoder implements EncodingEncoder {
    private static final double[] F10_F64 = {1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22, 1e23};
    private static final double[] IF10_F64 = {1e-0, 1e-1, 1e-2, 1e-3, 1e-4, 1e-5, 1e-6, 1e-7, 1e-8, 1e-9, 1e-10, 1e-11, 1e-12, 1e-13, 1e-14, 1e-15, 1e-16, 1e-17, 1e-18, 1e-19, 1e-20, 1e-21, 1e-22, 1e-23};
    private static final float[] F10_F32 = {1e0f, 1e1f, 1e2f, 1e3f, 1e4f, 1e5f, 1e6f, 1e7f, 1e8f, 1e9f, 1e10f};
    private static final float[] IF10_F32 = {1e-0f, 1e-1f, 1e-2f, 1e-3f, 1e-4f, 1e-5f, 1e-6f, 1e-7f, 1e-8f, 1e-9f, 1e-10f};

    private static final int MAX_EXPONENT_F64 = 18;
    private static final int MAX_EXPONENT_F32 = 10;

    /// Rust's `fast_round` constant, `2^52 + 2^51`: `(x + SWEET) - SWEET` rounds `x` to the nearest
    /// integer (ties to even) in two IEEE additions, which Java evaluates bit-for-bit as Rust does.
    private static final double SWEET_F64 = (double) (1L << 52) + (double) (1L << 51);
    /// `2^23 + 2^22`, the f32 counterpart of [#SWEET_F64].
    private static final float SWEET_F32 = (float) (1 << 23) + (float) (1 << 22);

    /// The exponent search runs on at most this many values, `SAMPLE_BLOCK`-long runs spread
    /// evenly over the array: Rust's `alp` crate (0.0.4, as vortex 0.86.1 pins it) `SAMPLE_SIZE`.
    /// The search is the dominant cost of every ALP encode and trial encode, so its sample size
    /// sets ALP's cost.
    private static final int SAMPLE_SIZE = 64;
    /// Rust's `SAMPLE_BLOCK`.
    private static final int SAMPLE_BLOCK = 8;

    /// Bytes an exception costs in the size estimate: the value plus a `u16` position (Rust's
    /// `patch_bytes`).
    private static final int PATCH_BYTES_F64 = Double.BYTES + Short.BYTES;
    private static final int PATCH_BYTES_F32 = Float.BYTES + Short.BYTES;
    /// Initial capacity of the exception arrays, grown by doubling: most columns have few.
    private static final int INITIAL_PATCHES = 16;

    /// Creates the encoder.
    public AlpEncodingEncoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_ALP;
    }

    /// Rust's `ALPScheme` verdict (`vortex-btrblocks` `schemes/float/alp.rs`): only worth its
    /// cascaded integer child, so skip once cascading is finished; else defer to the sample.
    @Override
    public Estimate expectedRatio(DType dtype, ArrayAndStats data, EncodeContext ctx) {
        return ctx.finishedCascading() ? Estimate.SKIP : Estimate.COMPLETE;
    }

    @Override
    public boolean accepts(DType dtype) {
        if (!(dtype instanceof DType.Primitive p)) {
            return false;
        }
        return p.ptype() == PType.F64 || p.ptype() == PType.F32;
    }

    /// A nullable array keeps the validity on the encoded ints, picks its exponents from valid rows
    /// only and patches only valid exceptions, as Rust 0.97's `alp_encode` does.
    @Override
    public boolean acceptsNullable(DType dtype) {
        return accepts(dtype);
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        if (data instanceof NullableData) {
            // No cascade to fill the encoded ints with: they stay a primitive keeping the validity,
            // and the patches stay in ALP, as the non-null encode keeps them
            CascadeStep step = encodeCascade(dtype, data, ctx.withExcluded(EncodingId.VORTEX_PATCHED_FLOAT));
            ChildSlot slot = step.openChildren().getFirst();
            EncodeResult child = new PrimitiveEncodingEncoder().encode(slot.childDtype(), slot.childData(), ctx);
            List<EncodedBuffer> buffers = new ArrayList<>(step.ownedBuffers());
            EncodeNode[] children = step.partialRoot().children().clone();
            children[slot.parentChildIdx()] = EncodeNode.remapBufferIndices(child.rootNode(), buffers.size());
            buffers.addAll(child.encodedBuffers());
            EncodeNode root = new EncodeNode(EncodingId.VORTEX_ALP, step.partialRoot().metadata(), children,
                    new int[0]);
            return new EncodeResult(root, List.copyOf(buffers), step.statsMin(), step.statsMax());
        }
        PType ptype = ((DType.Primitive) dtype).ptype();
        return switch (ptype) {
            case F64 -> encodeF64((double[]) data, ctx);
            case F32 -> encodeF32((float[]) data, ctx);
            default -> throw new UnsupportedOperationException("ALP encode not supported for " + ptype);
        };
    }

    @Override
    public CascadeStep encodeCascade(DType dtype, Object data, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData(Object values1, boolean[] validity1)) {
            validity = validity1;
            values = values1;
        }
        CascadeStep step;
        if (ptype == PType.F64) {
            step = encodeCascadeF64((double[]) values, validity, ctx);
        } else {
            step = encodeCascadeF32((float[]) values, validity, ctx);
        }
        // the bounds are the valid values', never a null slot's placeholder
        return validity == null ? step : step.withStats(ZoneMapStats.of(dtype.withNullable(false), data));
    }

    /// Rust's `sample_valid_values`: every valid row when there are at most `maxSample`, else
    /// `maxSample / block` runs of `block` consecutive valid rows, the runs spread evenly over the
    /// valid rows' ranks. A null slot's bits never reach the parameter search; ALP samples 64 rows
    /// in runs of 8, ALP-RD 4096 in runs of 64.
    ///
    /// @param validity  per-row validity
    /// @param maxSample the most rows sampled
    /// @param block     the rows of one run
    /// @return the sampled rows, ascending
    static int[] sampleValidRows(boolean[] validity, int maxSample, int block) {
        int trueCount = 0;
        for (boolean valid : validity) {
            if (valid) {
                trueCount++;
            }
        }
        int[] rows = new int[Math.min(trueCount, maxSample)];
        int k = 0;
        if (trueCount <= maxSample) {
            for (int i = 0; i < validity.length; i++) {
                if (validity[i]) {
                    rows[k++] = i;
                }
            }
            return rows;
        }
        int blocks = Math.max(maxSample / Math.max(block, 1), 1);
        int baseQuota = maxSample / blocks;
        int quotaRem = maxSample % blocks;
        int gapTotal = trueCount - maxSample;
        int baseGap = blocks > 1 ? gapTotal / (blocks - 1) : 0;
        int gapRem = blocks > 1 ? gapTotal % (blocks - 1) : 0;
        int run = 0;
        int blockStart = 0;
        int blockEnd = baseQuota + (quotaRem > 0 ? 1 : 0);
        int rank = 0;
        for (int i = 0; i < validity.length && run < blocks; i++) {
            if (!validity[i]) {
                continue;
            }
            if (rank >= blockStart) {
                rows[k++] = i;
                if (rank + 1 == blockEnd) {
                    blockStart = blockEnd + baseGap + (run < gapRem ? 1 : 0);
                    run++;
                    blockEnd = blockStart + baseQuota + (run < quotaRem ? 1 : 0);
                }
            }
            rank++;
        }
        return rows;
    }

    /// Whether `validity` has a null, so the encode is Rust's masked one: a fully valid array takes
    /// the plain `alp` encode, as Rust's `Mask::AllTrue` does.
    static boolean masked(boolean[] validity) {
        return validity != null && !BitmapCompressor.allTrue(validity);
    }

    /// Rust 0.97's `PatchedALPScheme` (`refine` when the edition allows `vortex.patched.float`): the
    /// exceptions leave the ALP array for a `vortex.patched.float` around it, their positions, values
    /// and chunk starts kept uncompressed (`KeptPatches::Patched`). The encoded integers compress as
    /// ALP's own child would, the wrapper taking no cascade level.
    private static CascadeStep patchedStep(int expE, int expF, DType intDtype, Object encodedArr, boolean[] validity,
                                           long[] rows, Object patchValues, PType ptype, int n, MinMax stats,
                                           EncodeContext ctx) {
        if (ctx.finishedCascading()) {
            // ALP's ints are a cascaded child, so with no level left it is skipped, as its unpatched
            // steps are; the terminal wrapper must not dodge that by compressing them past the budget
            return CascadeStep.notApplicable();
        }
        ChildSlot encoded = encodedSlot(intDtype, encodedArr, validity);
        MemorySegment values = PTypeIO.copyArray(ptype, patchValues, rows.length);
        EncodeResult ints = new CascadingCompressor(List.copyOf(ctx.registry().encoderMap().values()))
                .encode(encoded.childDtype(), encoded.childData(),
                        CascadingCompressor.childContext(ctx, EncodingId.VORTEX_ALP, encoded));
        EncodeNode alp = new EncodeNode(EncodingId.VORTEX_ALP,
                MemorySegment.ofArray(new ProtoALPMetadata(expE, expF, null).encode()),
                new EncodeNode[]{ints.rootNode()}, new int[0]);
        ChunkPatches patches = ChunkPatches.of(n, Arrays.stream(rows).mapToInt(Math::toIntExact).toArray());
        EncodeResult[] parts = {new EncodeResult(alp, ints.encodedBuffers(), null, null), patches.indices(ctx),
                EncodeResult.simple(EncodingId.VORTEX_PRIMITIVE, EncodedBuffer.of(values, ptype)), patches.offsets(ctx)};
        List<EncodedBuffer> buffers = new ArrayList<>();
        EncodeNode[] children = new EncodeNode[parts.length];
        for (int i = 0; i < parts.length; i++) {
            children[i] = EncodeNode.remapBufferIndices(parts[i].rootNode(), buffers.size());
            buffers.addAll(parts[i].encodedBuffers());
        }
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_PATCHED_FLOAT, patches.metadata(), children, new int[0]);
        return CascadeStep.terminal(new EncodeResult(root, buffers, null, null)).withStats(stats);
    }

    /// The encoded ints, keeping the column's validity when it has one.
    private static ChildSlot encodedSlot(DType dtype, Object encoded, boolean[] validity) {
        Object data = validity == null ? encoded : new NullableData(encoded, validity);
        return new ChildSlot(dtype.withNullable(validity != null), data, 0, Set.of(EncodingId.VORTEX_ALP));
    }

    // Rust's `encode_single_unchecked`: `(value * 10^e * 10^-f).fast_round() as i64`, the cast
    // saturating (and NaN -> 0) exactly as Rust's `as` does.
    private static long encodeF64(double v, int e, int f) {
        return (long) ((v * F10_F64[e] * IF10_F64[f] + SWEET_F64) - SWEET_F64);
    }

    // Rust's `decode_single`: `encoded as f64 * 10^f * 10^-e`.
    private static double decodeF64(long encoded, int e, int f) {
        return encoded * F10_F64[f] * IF10_F64[e];
    }

    /// Rust's `SamplePlan::subsample`: the whole array when it is short, else
    /// `SAMPLE_SIZE / SAMPLE_BLOCK` runs of `SAMPLE_BLOCK` values, evenly spaced from the start
    /// to the end.
    private static double[] sampleF64(double[] values) {
        int n = values.length;
        if (n <= SAMPLE_SIZE) {
            return values;
        }
        int blocks = SAMPLE_SIZE / SAMPLE_BLOCK;
        int spacing = (n - SAMPLE_BLOCK) / (blocks - 1);
        double[] sample = new double[blocks * SAMPLE_BLOCK];
        for (int i = 0; i < blocks; i++) {
            System.arraycopy(values, i * spacing, sample, i * SAMPLE_BLOCK, SAMPLE_BLOCK);
        }
        return sample;
    }

    /// Rust's `find_best_exponents` (`alp` 0.0.4) over `sample`: every `f <= e`, `e` descending, scored by
    /// [#estimateEncodedSizeF64]; a tie goes to the smaller `e - f`.
    private static int[] findExponentsF64(double[] sample) {
        int bestE = 0;
        int bestF = 0;
        long bestSize = estimateEncodedSizeF64(sample, 0, 0, Long.MAX_VALUE);
        for (int e = MAX_EXPONENT_F64 - 1; e >= 0; e--) {
            for (int f = 0; f <= e; f++) {
                long size = estimateEncodedSizeF64(sample, e, f, bestSize);
                if (size >= 0 && (size < bestSize || size == bestSize && e - f < bestE - bestF)) {
                    bestSize = size;
                    bestE = e;
                    bestF = f;
                }
            }
        }
        return new int[]{bestE, bestF};
    }

    /// Rust's `estimate_encoded_size_within`: the encoded values frame-of-referenced and bit-packed
    /// at the width of the round-tripping values' range (all values' when none round-trips), plus
    /// [#PATCH_BYTES_F64] per exception.
    ///
    /// @return the estimate, or `-1` once the exceptions alone cost more than `limit`
    private static long estimateEncodedSizeF64(double[] values, int e, int f, long limit) {
        long keptMin = Long.MAX_VALUE;
        long keptMax = Long.MIN_VALUE;
        long allMin = Long.MAX_VALUE;
        long allMax = Long.MIN_VALUE;
        int patches = 0;
        for (double v : values) {
            long encoded = encodeF64(v, e, f);
            allMin = Math.min(allMin, encoded);
            allMax = Math.max(allMax, encoded);
            if (Double.doubleToRawLongBits(decodeF64(encoded, e, f)) == Double.doubleToRawLongBits(v)) {
                keptMin = Math.min(keptMin, encoded);
                keptMax = Math.max(keptMax, encoded);
            } else {
                patches++;
                if ((long) patches * PATCH_BYTES_F64 > limit) {
                    return -1;
                }
            }
        }
        boolean allPatched = patches == values.length;
        int bits = bitsForRange(allPatched ? allMin : keptMin, allPatched ? allMax : keptMax, Long.SIZE);
        return ((long) values.length * bits + 7) / 8 + (long) patches * PATCH_BYTES_F64;
    }

    /// Bits to bit-pack `[min, max]` after frame of reference: `ilog2(max - min) + 1`, `0` for a
    /// single value, and `typeBits` for an empty range or one whose difference overflows (Rust's
    /// `checked_sub` failing).
    private static int bitsForRange(long min, long max, int typeBits) {
        if (min > max) {
            return typeBits;
        }
        long diff = max - min;
        if (((max ^ min) & (max ^ diff)) < 0) {
            return typeBits;
        }
        return Long.SIZE - Long.numberOfLeadingZeros(diff);
    }

    /// Rust's `alp_encode_components_typed`. With a null, the exponents come from the valid rows'
    /// sample, only valid rows can be exceptions, and every null and exception slot takes the fill:
    /// the first sampled value that round-trips, else the first valid one that encodes, else `0`
    /// (`encode_masked_into`), so a null slot's bits never widen the encoded range.
    private static AlpF64Data computeF64(double[] values, boolean[] validity) {
        int n = values.length;
        boolean masked = masked(validity);
        int[] exps;
        long fill = 0L;
        boolean haveFill = false;
        if (masked) {
            int[] rows = sampleValidRows(validity, SAMPLE_SIZE, SAMPLE_BLOCK);
            double[] sample = new double[rows.length];
            for (int i = 0; i < rows.length; i++) {
                sample[i] = values[rows[i]];
            }
            exps = findExponentsF64(sample);
            for (double v : sample) {
                long encoded = encodeF64(v, exps[0], exps[1]);
                if (Double.doubleToRawLongBits(decodeF64(encoded, exps[0], exps[1])) == Double.doubleToRawLongBits(v)) {
                    fill = encoded;
                    haveFill = true;
                    break;
                }
            }
        } else {
            exps = findExponentsF64(sampleF64(values));
        }
        int expE = exps[0];
        int expF = exps[1];

        long[] encodedArr = new long[n];
        long[] patchIndices = new long[INITIAL_PATCHES];
        double[] patchValues = new double[INITIAL_PATCHES];
        int patches = 0;

        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (masked && !validity[i]) {
                continue;
            }
            double v = values[i];
            long encoded = encodeF64(v, expE, expF);
            encodedArr[i] = encoded;
            // Bit-exact, as Rust's is_eq: -0.0 encodes to 0 and decodes to +0.0, so it is an
            // exception like any other value that does not round-trip.
            if (Double.doubleToRawLongBits(decodeF64(encoded, expE, expF)) != Double.doubleToRawLongBits(v)) {
                if (patches == patchIndices.length) {
                    patchIndices = Arrays.copyOf(patchIndices, patches * 2);
                    patchValues = Arrays.copyOf(patchValues, patches * 2);
                }
                patchIndices[patches] = i;
                patchValues[patches] = v;
                patches++;
            } else if (!haveFill) {
                fill = encoded;
                haveFill = true;
            }
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }
        // Rust's encode fills every exception's slot with the first value that did encode, so the
        // encoded child keeps its range (a 0 there widened prices' frame of reference); with no
        // such value the raw encodings stay, as in Rust. A masked encode fills the null slots too,
        // with 0 when no valid value encodes.
        if (haveFill || masked) {
            for (int p = 0; p < patches; p++) {
                encodedArr[(int) patchIndices[p]] = fill;
            }
        }
        if (masked) {
            for (int i = 0; i < n; i++) {
                if (!validity[i]) {
                    encodedArr[i] = fill;
                }
            }
        }

        ProtoScalarValue statsMin = n > 0 ? scalarF64(min) : null;
        ProtoScalarValue statsMax = n > 0 ? scalarF64(max) : null;
        return new AlpF64Data(expE, expF, encodedArr, Arrays.copyOf(patchIndices, patches),
                Arrays.copyOf(patchValues, patches), statsMin, statsMax);
    }

    private static EncodeResult encodeF64(double[] values, EncodeContext ctx) {
        AlpF64Data d = computeF64(values, null);
        int n = values.length;

        MemorySegment encodedBuf = ctx.arena().allocate((long) n * 8, 8);
        for (int i = 0; i < n; i++) {
            encodedBuf.setAtIndex(VortexFormat.LE_LONG, i, d.encodedArr()[i]);
        }

        EncodeNode encodedNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 0);

        if (d.patchIndices().length == 0) {
            byte[] metaBytes = new ProtoALPMetadata(d.expE(), d.expF(), null).encode();
            EncodeNode root = new EncodeNode(EncodingId.VORTEX_ALP,
                MemorySegment.ofArray(metaBytes), new EncodeNode[]{encodedNode}, new int[0]);
            return new EncodeResult(root, List.of(EncodedBuffer.of(encodedBuf, PType.I64)), d.statsMin(), d.statsMax());
        }

        PatchBuffers patchBuffers = PatchBuffers.of(d.patchIndices(), n, ctx);
        List<EncodedBuffer> buffers = new ArrayList<>(List.of(EncodedBuffer.of(encodedBuf, PType.I64)));
        EncodeNode[] patchNodes = patchBuffers.append(d.patchValues(), PType.F64, buffers, ctx);
        byte[] metaBytes = new ProtoALPMetadata(d.expE(), d.expF(), patchBuffers.meta(d.patchIndices().length))
                .encode();
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_ALP, MemorySegment.ofArray(metaBytes),
            new EncodeNode[]{encodedNode, patchNodes[0], patchNodes[1], patchNodes[2]}, new int[0]);
        return new EncodeResult(root, buffers, d.statsMin(), d.statsMax());
    }

    private static CascadeStep encodeCascadeF64(double[] values, boolean[] validity, EncodeContext ctx) {
        AlpF64Data d = computeF64(values, validity);
        int kept = d.patchIndices().length;
        if (kept == 0) {
            byte[] metaBytes = new ProtoALPMetadata(d.expE(), d.expF(), null).encode();
            EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_ALP,
                MemorySegment.ofArray(metaBytes), new EncodeNode[1], new int[0]);
            ChildSlot slot = encodedSlot(DTypes.I64, d.encodedArr(), validity);
            return new CascadeStep(partialRoot, List.of(), List.of(slot), d.statsMin(), d.statsMax(), true);
        }

        if (!ctx.excluded().contains(EncodingId.VORTEX_PATCHED_FLOAT)) {
            return patchedStep(d.expE(), d.expF(), DTypes.I64, d.encodedArr(), validity, d.patchIndices(),
                    d.patchValues(), PType.F64, values.length, new MinMax(d.statsMin(), d.statsMax()), ctx);
        }
        PatchBuffers patchBuffers = PatchBuffers.of(Arrays.copyOf(d.patchIndices(), kept), values.length, ctx);
        List<EncodedBuffer> buffers = new ArrayList<>();
        EncodeNode[] patchNodes = patchBuffers.append(Arrays.copyOf(d.patchValues(), kept), PType.F64, buffers, ctx);
        byte[] metaBytes = new ProtoALPMetadata(d.expE(), d.expF(), patchBuffers.meta(kept)).encode();
        EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_ALP, MemorySegment.ofArray(metaBytes),
            new EncodeNode[]{null, patchNodes[0], patchNodes[1], patchNodes[2]}, new int[0]);
        ChildSlot slot = encodedSlot(DTypes.I64, d.encodedArr(), validity);
        return new CascadeStep(partialRoot, buffers, List.of(slot), d.statsMin(), d.statsMax(), true);
    }

    private static int encodeF32(float v, int e, int f) {
        return (int) ((v * F10_F32[e] * IF10_F32[f] + SWEET_F32) - SWEET_F32);
    }

    private static float decodeF32(int encoded, int e, int f) {
        return encoded * F10_F32[f] * IF10_F32[e];
    }

    /// See [#sampleF64(double[])].
    private static float[] sampleF32(float[] values) {
        int n = values.length;
        if (n <= SAMPLE_SIZE) {
            return values;
        }
        int blocks = SAMPLE_SIZE / SAMPLE_BLOCK;
        int spacing = (n - SAMPLE_BLOCK) / (blocks - 1);
        float[] sample = new float[blocks * SAMPLE_BLOCK];
        for (int i = 0; i < blocks; i++) {
            System.arraycopy(values, i * spacing, sample, i * SAMPLE_BLOCK, SAMPLE_BLOCK);
        }
        return sample;
    }

    /// See [#findExponentsF64(double[])].
    private static int[] findExponentsF32(float[] sample) {
        int bestE = 0;
        int bestF = 0;
        long bestSize = estimateEncodedSizeF32(sample, 0, 0, Long.MAX_VALUE);
        for (int e = MAX_EXPONENT_F32 - 1; e >= 0; e--) {
            for (int f = 0; f <= e; f++) {
                long size = estimateEncodedSizeF32(sample, e, f, bestSize);
                if (size >= 0 && (size < bestSize || size == bestSize && e - f < bestE - bestF)) {
                    bestSize = size;
                    bestE = e;
                    bestF = f;
                }
            }
        }
        return new int[]{bestE, bestF};
    }

    /// See [#estimateEncodedSizeF64(double[], int, int, long)]; the range is over `i32`.
    private static long estimateEncodedSizeF32(float[] values, int e, int f, long limit) {
        int keptMin = Integer.MAX_VALUE;
        int keptMax = Integer.MIN_VALUE;
        int allMin = Integer.MAX_VALUE;
        int allMax = Integer.MIN_VALUE;
        int patches = 0;
        for (float v : values) {
            int encoded = encodeF32(v, e, f);
            allMin = Math.min(allMin, encoded);
            allMax = Math.max(allMax, encoded);
            if (Float.floatToRawIntBits(decodeF32(encoded, e, f)) == Float.floatToRawIntBits(v)) {
                keptMin = Math.min(keptMin, encoded);
                keptMax = Math.max(keptMax, encoded);
            } else {
                patches++;
                if ((long) patches * PATCH_BYTES_F32 > limit) {
                    return -1;
                }
            }
        }
        boolean allPatched = patches == values.length;
        int min = allPatched ? allMin : keptMin;
        int max = allPatched ? allMax : keptMax;
        // An i32 difference never overflows a long, so only the empty range needs the type width.
        int bits = min > max ? Integer.SIZE : Long.SIZE - Long.numberOfLeadingZeros((long) max - min);
        return ((long) values.length * bits + 7) / 8 + (long) patches * PATCH_BYTES_F32;
    }

    /// See [#computeF64(double[], boolean[])].
    private static AlpF32Data computeF32(float[] values, boolean[] validity) {
        int n = values.length;
        boolean masked = masked(validity);
        int[] exps;
        int fill = 0;
        boolean haveFill = false;
        if (masked) {
            int[] rows = sampleValidRows(validity, SAMPLE_SIZE, SAMPLE_BLOCK);
            float[] sample = new float[rows.length];
            for (int i = 0; i < rows.length; i++) {
                sample[i] = values[rows[i]];
            }
            exps = findExponentsF32(sample);
            for (float v : sample) {
                int encoded = encodeF32(v, exps[0], exps[1]);
                if (Float.floatToRawIntBits(decodeF32(encoded, exps[0], exps[1])) == Float.floatToRawIntBits(v)) {
                    fill = encoded;
                    haveFill = true;
                    break;
                }
            }
        } else {
            exps = findExponentsF32(sampleF32(values));
        }
        int expE = exps[0];
        int expF = exps[1];
        int[] encodedArr = new int[n];
        long[] patchIndices = new long[INITIAL_PATCHES];
        float[] patchValues = new float[INITIAL_PATCHES];
        int patches = 0;

        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (masked && !validity[i]) {
                continue;
            }
            float v = values[i];
            int encoded = encodeF32(v, expE, expF);
            encodedArr[i] = encoded;
            // Bit-exact: see the F64 path above for why (-0.0 vs +0.0).
            if (Float.floatToRawIntBits(decodeF32(encoded, expE, expF)) != Float.floatToRawIntBits(v)) {
                if (patches == patchIndices.length) {
                    patchIndices = Arrays.copyOf(patchIndices, patches * 2);
                    patchValues = Arrays.copyOf(patchValues, patches * 2);
                }
                patchIndices[patches] = i;
                patchValues[patches] = v;
                patches++;
            } else if (!haveFill) {
                fill = encoded;
                haveFill = true;
            }
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }
        if (haveFill || masked) {
            for (int p = 0; p < patches; p++) {
                encodedArr[(int) patchIndices[p]] = fill;
            }
        }
        if (masked) {
            for (int i = 0; i < n; i++) {
                if (!validity[i]) {
                    encodedArr[i] = fill;
                }
            }
        }

        ProtoScalarValue statsMin = n > 0 ? scalarF32(min) : null;
        ProtoScalarValue statsMax = n > 0 ? scalarF32(max) : null;
        return new AlpF32Data(expE, expF, encodedArr, Arrays.copyOf(patchIndices, patches),
                Arrays.copyOf(patchValues, patches), statsMin, statsMax);
    }

    /// The F32 counterpart of [#encodeCascadeF64(double[], boolean[], EncodeContext)]: Rust's ALP scheme
    /// compresses the encoded `i32`s through the cascade for either width.
    private static CascadeStep encodeCascadeF32(float[] values, boolean[] validity, EncodeContext ctx) {
        AlpF32Data d = computeF32(values, validity);
        int kept = d.patchIndices().length;
        if (kept == 0) {
            byte[] metaBytes = new ProtoALPMetadata(d.expE(), d.expF(), null).encode();
            EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_ALP,
                MemorySegment.ofArray(metaBytes), new EncodeNode[1], new int[0]);
            ChildSlot slot = encodedSlot(DTypes.I32, d.encodedArr(), validity);
            return new CascadeStep(partialRoot, List.of(), List.of(slot), d.statsMin(), d.statsMax(), true);
        }

        if (!ctx.excluded().contains(EncodingId.VORTEX_PATCHED_FLOAT)) {
            return patchedStep(d.expE(), d.expF(), DTypes.I32, d.encodedArr(), validity, d.patchIndices(),
                    d.patchValues(), PType.F32, values.length, new MinMax(d.statsMin(), d.statsMax()), ctx);
        }
        PatchBuffers patchBuffers = PatchBuffers.of(Arrays.copyOf(d.patchIndices(), kept), values.length, ctx);
        List<EncodedBuffer> buffers = new ArrayList<>();
        EncodeNode[] patchNodes = patchBuffers.append(Arrays.copyOf(d.patchValues(), kept), PType.F32, buffers, ctx);
        byte[] metaBytes = new ProtoALPMetadata(d.expE(), d.expF(), patchBuffers.meta(kept)).encode();
        EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_ALP, MemorySegment.ofArray(metaBytes),
            new EncodeNode[]{null, patchNodes[0], patchNodes[1], patchNodes[2]}, new int[0]);
        ChildSlot slot = encodedSlot(DTypes.I32, d.encodedArr(), validity);
        return new CascadeStep(partialRoot, buffers, List.of(slot), d.statsMin(), d.statsMax(), true);
    }

    private static EncodeResult encodeF32(float[] values, EncodeContext ctx) {
        AlpF32Data d = computeF32(values, null);
        int n = values.length;
        int expE = d.expE();
        int expF = d.expF();
        int[] encodedArr = d.encodedArr();
        long[] patchIndices = d.patchIndices();
        float[] patchValues = d.patchValues();
        ProtoScalarValue statsMin = d.statsMin();
        ProtoScalarValue statsMax = d.statsMax();

        MemorySegment encodedBuf = ctx.arena().allocate((long) n * 4, 4);
        for (int i = 0; i < n; i++) {
            encodedBuf.setAtIndex(VortexFormat.LE_INT, i, encodedArr[i]);
        }

        EncodeNode encodedNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 0);

        if (patchIndices.length == 0) {
            byte[] metaBytes = new ProtoALPMetadata(expE, expF, null).encode();
            EncodeNode root = new EncodeNode(EncodingId.VORTEX_ALP,
                MemorySegment.ofArray(metaBytes), new EncodeNode[]{encodedNode}, new int[0]);
            return new EncodeResult(root, List.of(EncodedBuffer.of(encodedBuf, PType.I32)), statsMin, statsMax);
        }

        PatchBuffers patchBuffers = PatchBuffers.of(patchIndices, n, ctx);
        List<EncodedBuffer> buffers = new ArrayList<>(List.of(EncodedBuffer.of(encodedBuf, PType.I32)));
        EncodeNode[] patchNodes = patchBuffers.append(patchValues, PType.F32, buffers, ctx);
        byte[] metaBytes = new ProtoALPMetadata(expE, expF, patchBuffers.meta(patchIndices.length)).encode();
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_ALP, MemorySegment.ofArray(metaBytes),
            new EncodeNode[]{encodedNode, patchNodes[0], patchNodes[1], patchNodes[2]}, new int[0]);
        return new EncodeResult(root, buffers, statsMin, statsMax);
    }

    private static ProtoScalarValue scalarF64(double v) {
        return ProtoScalarValue.ofF64Value(v);
    }

    private static ProtoScalarValue scalarF32(float v) {
        return ProtoScalarValue.ofF32Value(v);
    }

    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    private record AlpF32Data(int expE, int expF, int[] encodedArr,
                              long[] patchIndices, float[] patchValues,
                              ProtoScalarValue statsMin, ProtoScalarValue statsMax) {
    }

    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    private record AlpF64Data(int expE, int expF, long[] encodedArr,
                              long[] patchIndices, double[] patchValues,
                              ProtoScalarValue statsMin, ProtoScalarValue statsMax) {
    }
}
