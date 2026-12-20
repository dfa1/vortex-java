package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.LongIntMap;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.proto.ProtoALPRDMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPatchesMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Write-only encoder for `vortex.alprd`.
public final class AlpRdEncodingEncoder implements EncodingEncoder {

    /// Rust's `alp` crate trains the dictionary on at most this many values (`MAX_SAMPLE`).
    private static final int MAX_SAMPLE = 4096;
    /// Length of each contiguous run of the training sample (`SAMPLE_BLOCK`).
    private static final int SAMPLE_BLOCK = 64;
    private static final int MAX_CUT = 16;
    private static final int MAX_DICT_SIZE = 8;

    /// Creates the encoder.
    public AlpRdEncodingEncoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_ALPRD;
    }

    @Override
    public boolean accepts(DType dtype) {
        if (!(dtype instanceof DType.Primitive p)) {
            return false;
        }
        return p.ptype() == PType.F32 || p.ptype() == PType.F64;
    }

    /// A nullable array keeps the validity on the bit-packed left parts, trains the dictionary on
    /// valid rows only, splits a null row into zero parts and takes exceptions only at valid rows,
    /// as Rust 0.97's `alp_rd_encode` does.
    @Override
    public boolean acceptsNullable(DType dtype) {
        return accepts(dtype);
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData(Object values1, boolean[] validity1)) {
            validity = validity1;
            values = values1;
        }
        EncodeResult result = switch (ptype) {
            case F64 -> encodeF64((double[]) values, validity, ctx);
            case F32 -> encodeF32((float[]) values, validity, ctx);
            default -> throw new UnsupportedOperationException("ALP-RD encode not supported for " + ptype);
        };
        // the bounds are the valid values', never a null slot's placeholder
        return validity == null ? result : result.withStats(ZoneMapStats.of(dtype.withNullable(false), data));
    }

    private static EncodeResult encodeF64(double[] values, boolean[] validity, EncodeContext ctx) {
        int n = values.length;
        if (n == 0) {
            return emptyResult(DTypes.U64, ctx);
        }

        // Rust's SamplePlan::subsample: contiguous runs spread over the whole array, so a periodic
        // input cannot hide one phase from the dictionary, and a head-only sample cannot flood
        // the tail with exceptions (#304 review).
        boolean masked = AlpEncodingEncoder.masked(validity);
        double[] sample = masked ? validSampleF64(values, validity) : sampleF64(values);
        int sampleLen = sample.length;
        Dictionary64 best = findBestDictionaryF64(sample, sampleLen);

        long rightMask = -1L >>> (64 - best.rightBitWidth);

        short[] leftCodes = new short[n];
        long[] rightParts = new long[n];
        Exceptions exceptions = new Exceptions();

        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (masked && !validity[i]) {
                // Rust's split_parts_masked: a null row is zero parts, never an exception
                continue;
            }
            double v = values[i];
            long bits = Double.doubleToRawLongBits(v);
            short leftU16 = (short) (bits >>> best.rightBitWidth);
            rightParts[i] = bits & rightMask;
            int code = indexOf(best.dict, leftU16);
            if (code >= 0) {
                leftCodes[i] = (short) code;
            } else {
                leftCodes[i] = 0;
                exceptions.add(i, leftU16);
            }
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }

        return buildEncodeResult(
            best.dict, best.rightBitWidth, leftCodes, validity, rightParts,
            DTypes.U64, exceptions, scalarF64(min), scalarF64(max), ctx);
    }

    /// Rust's `rd_encoder_from_masked`: the dictionary trains on the valid rows' sample, or on a
    /// lone `0.0` when every row is null.
    private static double[] validSampleF64(double[] values, boolean[] validity) {
        int[] rows = AlpEncodingEncoder.sampleValidRows(validity, MAX_SAMPLE, SAMPLE_BLOCK);
        if (rows.length == 0) {
            return new double[]{0.0};
        }
        double[] sample = new double[rows.length];
        for (int i = 0; i < rows.length; i++) {
            sample[i] = values[rows[i]];
        }
        return sample;
    }

    /// See [#validSampleF64(double[], boolean[])].
    private static float[] validSampleF32(float[] values, boolean[] validity) {
        int[] rows = AlpEncodingEncoder.sampleValidRows(validity, MAX_SAMPLE, SAMPLE_BLOCK);
        if (rows.length == 0) {
            return new float[]{0.0f};
        }
        float[] sample = new float[rows.length];
        for (int i = 0; i < rows.length; i++) {
            sample[i] = values[rows[i]];
        }
        return sample;
    }

    /// Rust's `SamplePlan::subsample` (`alp` crate): the whole input when it has at most
    /// [#MAX_SAMPLE] values (no run starts: the caller uses it as is), else [#MAX_SAMPLE] values as evenly spread
    /// [#SAMPLE_BLOCK]-value runs.
    private static int[] sampleStarts(int n) {
        if (n <= MAX_SAMPLE) {
            return new int[0];
        }
        int blocks = MAX_SAMPLE / SAMPLE_BLOCK;
        int spacing = (n - SAMPLE_BLOCK) / (blocks - 1);
        int[] starts = new int[blocks];
        for (int i = 0; i < blocks; i++) {
            starts[i] = i * spacing;
        }
        return starts;
    }

    private static double[] sampleF64(double[] values) {
        int[] starts = sampleStarts(values.length);
        if (starts.length == 0) {
            return values;
        }
        double[] sample = new double[starts.length * SAMPLE_BLOCK];
        for (int i = 0; i < starts.length; i++) {
            System.arraycopy(values, starts[i], sample, i * SAMPLE_BLOCK, SAMPLE_BLOCK);
        }
        return sample;
    }

    private static float[] sampleF32(float[] values) {
        int[] starts = sampleStarts(values.length);
        if (starts.length == 0) {
            return values;
        }
        float[] sample = new float[starts.length * SAMPLE_BLOCK];
        for (int i = 0; i < starts.length; i++) {
            System.arraycopy(values, starts[i], sample, i * SAMPLE_BLOCK, SAMPLE_BLOCK);
        }
        return sample;
    }

    private static Dictionary64 findBestDictionaryF64(double[] values, int sampleLen) {
        double bestEstSize = Double.MAX_VALUE;
        int bestRightBw = 48;
        short[] bestDict = new short[]{0};
        LongIntMap counts = new LongIntMap(sampleLen);
        short[] distinct = new short[Math.max(sampleLen, 1)];

        for (int p = 1; p <= MAX_CUT; p++) {
            int rightBw = 64 - p;
            counts.clear();
            int distinctLen = 0;
            for (int i = 0; i < sampleLen; i++) {
                long bits = Double.doubleToRawLongBits(values[i]);
                int leftU16 = (int) (bits >>> rightBw) & 0xFFFF;
                if (counts.increment(leftU16) == 1) {
                    distinct[distinctLen++] = (short) leftU16;
                }
            }
            short[] dict = topKByCount(counts, distinct, distinctLen);
            int excCount = countExceptionsF64(values, sampleLen, dict, rightBw);
            int maxCode = dict.length - 1;
            int leftBw = maxCode == 0 ? 1 : (Integer.SIZE - Integer.numberOfLeadingZeros(maxCode));
            double estSize = rightBw + leftBw + (double) (excCount * 32) / sampleLen;
            if (estSize < bestEstSize) {
                bestEstSize = estSize;
                bestRightBw = rightBw;
                bestDict = dict;
            }
        }
        return new Dictionary64(bestDict, bestRightBw);
    }

    private static int countExceptionsF64(double[] values, int sampleLen, short[] dict, int rightBw) {
        int count = 0;
        for (int i = 0; i < sampleLen; i++) {
            long bits = Double.doubleToRawLongBits(values[i]);
            short leftU16 = (short) (bits >>> rightBw);
            if (indexOf(dict, leftU16) < 0) {
                count++;
            }
        }
        return count;
    }

    private static EncodeResult encodeF32(float[] values, boolean[] validity, EncodeContext ctx) {
        int n = values.length;
        if (n == 0) {
            return emptyResult(DTypes.U32, ctx);
        }

        // Same sample plan as encodeF64.
        boolean masked = AlpEncodingEncoder.masked(validity);
        float[] sample = masked ? validSampleF32(values, validity) : sampleF32(values);
        int sampleLen = sample.length;
        Dictionary32 best = findBestDictionaryF32(sample, sampleLen);

        int rightMask = -1 >>> (32 - best.rightBitWidth);

        short[] leftCodes = new short[n];
        int[] rightParts = new int[n];
        Exceptions exceptions = new Exceptions();

        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (masked && !validity[i]) {
                // Rust's split_parts_masked: a null row is zero parts, never an exception
                continue;
            }
            float v = values[i];
            int bits = Float.floatToRawIntBits(v);
            short leftU16 = (short) (bits >>> best.rightBitWidth);
            rightParts[i] = bits & rightMask;
            int code = indexOf(best.dict, leftU16);
            if (code >= 0) {
                leftCodes[i] = (short) code;
            } else {
                leftCodes[i] = 0;
                exceptions.add(i, leftU16);
            }
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }

        return buildEncodeResult(
            best.dict, best.rightBitWidth, leftCodes, validity, rightParts,
            DTypes.U32, exceptions, scalarF32(min), scalarF32(max), ctx);
    }

    private static Dictionary32 findBestDictionaryF32(float[] values, int sampleLen) {
        double bestEstSize = Double.MAX_VALUE;
        int bestRightBw = 16;
        short[] bestDict = new short[]{0};
        LongIntMap counts = new LongIntMap(sampleLen);
        short[] distinct = new short[Math.max(sampleLen, 1)];

        for (int p = 1; p <= MAX_CUT; p++) {
            int rightBw = 32 - p;
            counts.clear();
            int distinctLen = 0;
            for (int i = 0; i < sampleLen; i++) {
                int bits = Float.floatToRawIntBits(values[i]);
                int leftU16 = (bits >>> rightBw) & 0xFFFF;
                if (counts.increment(leftU16) == 1) {
                    distinct[distinctLen++] = (short) leftU16;
                }
            }
            short[] dict = topKByCount(counts, distinct, distinctLen);
            int excCount = countExceptionsF32(values, sampleLen, dict, rightBw);
            int maxCode = dict.length - 1;
            int leftBw = maxCode == 0 ? 1 : (Integer.SIZE - Integer.numberOfLeadingZeros(maxCode));
            double estSize = rightBw + leftBw + (double) (excCount * 32) / sampleLen;
            if (estSize < bestEstSize) {
                bestEstSize = estSize;
                bestRightBw = rightBw;
                bestDict = dict;
            }
        }
        return new Dictionary32(bestDict, bestRightBw);
    }

    private static int countExceptionsF32(float[] values, int sampleLen, short[] dict, int rightBw) {
        int count = 0;
        for (int i = 0; i < sampleLen; i++) {
            int bits = Float.floatToRawIntBits(values[i]);
            short leftU16 = (short) (bits >>> rightBw);
            if (indexOf(dict, leftU16) < 0) {
                count++;
            }
        }
        return count;
    }

    /// Rust's `select_dictionary`: most frequent first, ties by ascending (unsigned) pattern, so the
    /// dictionary is decided by the data and not by hash order.
    private static short[] topKByCount(LongIntMap counts, short[] distinct, int distinctLen) {
        int dictSize = Math.min(distinctLen, MAX_DICT_SIZE);
        short[] dict = new short[dictSize];
        for (int k = 0; k < dictSize; k++) {
            int best = k;
            int bestCount = counts.get(distinct[k] & 0xFFFF);
            for (int i = k + 1; i < distinctLen; i++) {
                int c = counts.get(distinct[i] & 0xFFFF);
                if (c > bestCount || (c == bestCount && (distinct[i] & 0xFFFF) < (distinct[best] & 0xFFFF))) {
                    best = i;
                    bestCount = c;
                }
            }
            short t = distinct[k];
            distinct[k] = distinct[best];
            distinct[best] = t;
            dict[k] = distinct[k];
        }
        return dict;
    }

    /// Linear scan: the dictionary holds at most [#MAX_DICT_SIZE] entries, so this beats a boxed map lookup per row.
    private static int indexOf(short[] dict, short value) {
        for (int i = 0; i < dict.length; i++) {
            if (dict[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static EncodeResult buildEncodeResult(
        short[] dict, int rightBitWidth,
        short[] leftCodes, boolean[] validity, Object rightPartsData, DType rightDtype,
        Exceptions exceptions, ProtoScalarValue statsMin, ProtoScalarValue statsMax, EncodeContext ctx) {

        // Rust packs both parts at the dictionary's widths (`bitpack_encode_unchecked` in
        // `encode_generic`), never at narrower ones a histogram would find: the left codes at the
        // width of the largest code, at least 1 bit (`alp` crate `bit_width`), the right parts at
        // the right bit width. A narrower pack measured ALP-RD smaller than Rust measures it.
        Object left = validity == null ? leftCodes : new NullableData(leftCodes, validity);
        int leftBitWidth = Math.max(1, Integer.SIZE - Integer.numberOfLeadingZeros(dict.length - 1));
        EncodeResult leftResult = BitpackedEncodingEncoder.encodeAtWidth(DTypes.U16, left, leftBitWidth, ctx);
        EncodeResult rightResult = BitpackedEncodingEncoder.encodeAtWidth(rightDtype, rightPartsData, rightBitWidth,
                ctx);

        List<EncodedBuffer> allBuffers = new ArrayList<>(leftResult.encodedBuffers());
        int leftBufCount = allBuffers.size();
        allBuffers.addAll(rightResult.encodedBuffers());

        EncodeNode leftNode = EncodeNode.remapBufferIndices(leftResult.rootNode(), 0);
        EncodeNode rightNode = EncodeNode.remapBufferIndices(rightResult.rootNode(), leftBufCount);

        List<Integer> dictList = new ArrayList<>(dict.length);
        for (short d : dict) {
            dictList.add(d & 0xFFFF);
        }

        EncodeNode[] children;
        ProtoPatchesMetadata patchesMeta = null;
        if (exceptions.size == 0) {
            children = new EncodeNode[]{leftNode, rightNode};
        } else {
            long[] excPosArr = Arrays.copyOf(exceptions.positions, exceptions.size);
            short[] excValsArr = Arrays.copyOf(exceptions.values, exceptions.size);

            // Rust 0.95's encode_generic records each 1024-row chunk's first exception
            // (patch_chunk_offsets, #11644), and compress_patches narrows the indices and those
            // offsets and leaves none of it bit-packed. Bit-packing pads to 1024-value blocks,
            // which inflates the handful of exceptions of a small sample and biases the cascade
            // away from ALP-RD.
            PatchBuffers patchBuffers = PatchBuffers.of(excPosArr, leftCodes.length, ctx);
            EncodeNode[] patchNodes = patchBuffers.append(excValsArr, PType.U16, allBuffers, ctx);
            patchesMeta = patchBuffers.meta(exceptions.size);
            children = new EncodeNode[]{leftNode, rightNode, patchNodes[0], patchNodes[1], patchNodes[2]};
        }

        byte[] metaBytes = new ProtoALPRDMetadata(
                rightBitWidth,
                dict.length,
                dictList,
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(PType.U16.ordinal()),
                patchesMeta
        ).encode();
        EncodeNode root = new EncodeNode(
            EncodingId.VORTEX_ALPRD, MemorySegment.ofArray(metaBytes), children, new int[]{});
        return new EncodeResult(root, List.copyOf(allBuffers), statsMin, statsMax);
    }

    /// The rows whose left bits missed the dictionary, kept in primitive arrays: boxing a `Long` and
    /// a `Short` per exception showed up in the profile on noisy doubles, where most rows miss.
    private static final class Exceptions {
        long[] positions = new long[16];
        short[] values = new short[16];
        int size;

        void add(long position, short value) {
            if (size == positions.length) {
                positions = Arrays.copyOf(positions, size * 2);
                values = Arrays.copyOf(values, size * 2);
            }
            positions[size] = position;
            values[size] = value;
            size++;
        }
    }

    private static ProtoScalarValue scalarF64(double v) {
        return ProtoScalarValue.ofF64Value(v);
    }

    private static ProtoScalarValue scalarF32(float v) {
        return ProtoScalarValue.ofF32Value(v);
    }

    private static EncodeResult emptyResult(DType rightDtype, EncodeContext ctx) {
        EncodingEncoder bp = ctx.lookupEncoder(EncodingId.FASTLANES_BITPACKED);
        EncodeResult leftResult = bp.encode(DTypes.U16, new short[0], ctx);
        EncodeResult rightResult = bp.encode(rightDtype,
            rightDtype.equals(DTypes.U32) ? new int[0] : new long[0], ctx);

        List<EncodedBuffer> allBuffers = new ArrayList<>(leftResult.encodedBuffers());
        int leftBufCount = allBuffers.size();
        allBuffers.addAll(rightResult.encodedBuffers());

        EncodeNode leftNode = EncodeNode.remapBufferIndices(leftResult.rootNode(), 0);
        EncodeNode rightNode = EncodeNode.remapBufferIndices(rightResult.rootNode(), leftBufCount);

        // A 16-bit left part, as findBestDictionary* starts from: Rust rejects a right_bit_width
        // that is not below the float's width, so f32 cannot take f64's 48.
        byte[] metaBytes = new ProtoALPRDMetadata(
                rightDtype.equals(DTypes.U32) ? Float.SIZE - Short.SIZE : Double.SIZE - Short.SIZE,
                0,
                List.of(),
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(PType.U16.ordinal()),
                null).encode();

        EncodeNode root = new EncodeNode(
            EncodingId.VORTEX_ALPRD, MemorySegment.ofArray(metaBytes),
            new EncodeNode[]{leftNode, rightNode}, new int[]{});
        return new EncodeResult(root, List.copyOf(allBuffers), null, null);
    }

    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    private record Dictionary64(short[] dict, int rightBitWidth) {
    }

    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    private record Dictionary32(short[] dict, int rightBitWidth) {
    }
}
