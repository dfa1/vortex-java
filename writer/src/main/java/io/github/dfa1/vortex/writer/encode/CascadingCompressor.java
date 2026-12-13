package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.jfr.CandidateEvent;
import io.github.dfa1.vortex.core.jfr.CompressEvent;
import io.github.dfa1.vortex.core.jfr.WinnerEvent;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoListMetadata;
import io.github.dfa1.vortex.core.proto.ProtoListViewMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;

import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.function.IntToLongFunction;
import java.util.function.Supplier;

/// Cascading compressor: evaluates multiple encodings on a sample and picks the one
/// producing the smallest output. With `allowedCascading > 0`, also recurses
/// into open child slots (e.g. ALP → Bitpacked for F64 columns).
///
/// Encodings that override [EncodingEncoder#encodeCascade] expose intermediate
/// representations as open children; encodings that use the default are terminal.
/// At depth 0 only terminal encodings are considered.
public final class CascadingCompressor {

    // a list's offsets: signed 64-bit, the width `vortex.list` records in its metadata
    private static final DType OFFSETS = DTypes.I64;

    private static final EncodingEncoder CANONICAL_PRIMITIVE = new PrimitiveEncodingEncoder();
    private static final EncodingEncoder CANONICAL_VARBINVIEW = new VarBinViewEncodingEncoder();
    private static final EncodingEncoder CANONICAL_BOOL = new BoolEncodingEncoder();
    /// Bytes of a `vortex.constant` bool: Rust keeps a bool array whose packed bits are no larger.
    static final int CONSTANT_BOOL_BYTES = 2;
    private static final EncodingEncoder CANONICAL_VARBIN = new VarBinEncodingEncoder();
    private static final EncodingEncoder CANONICAL_DECIMAL = new DecimalEncodingEncoder();
    private static final EncodingEncoder CANONICAL_EXTENSION = new ExtEncodingEncoder();
    private static final EncodingEncoder CANONICAL_NULL = new NullEncodingEncoder();

    private final List<EncodingEncoder> encodings;

    /// Constructs a `CascadingCompressor` with the given candidate encoders.
    ///
    /// @param encodings candidate encoders evaluated during compression
    public CascadingCompressor(List<EncodingEncoder> encodings) {
        this.encodings = List.copyOf(encodings);
    }

    /// Rows per sample stride: Rust's `SAMPLE_SIZE`.
    private static final int SAMPLE_STRIDE = 64;

    /// Rust's `SAMPLE_SIZE * SAMPLE_COUNT`: an input of at most this many rows is not subsampled.
    private static final int WHOLE_INPUT_ROWS = 1024;

    /// Rows in each chunk of a long array's sample, one FastLanes chunk: Rust's `SAMPLE_CHUNK_LEN`.
    private static final int SAMPLE_CHUNK_LEN = 1024;

    /// The fewest chunks a sample takes as aligned chunks: Rust's `MIN_SAMPLE_CHUNKS`.
    private static final int MIN_SAMPLE_CHUNKS = 8;

    /// Strides are taken in multiples of this many: Rust rounds its sample count up to a multiple
    /// of 16 (`next_multiple_of(.., 16)`), so `16 * SAMPLE_STRIDE` keeps every sample a multiple of
    /// 1024 rows.
    private static final int STRIDE_MULTIPLE = 16;

    /// Rust's `sample_count_approx_one_percent` scaled by `ctx`: about `sampleFraction` of `n` in
    /// [#SAMPLE_STRIDE]-row strides, the stride count rounded up to [#STRIDE_MULTIPLE] and at least
    /// `minSampleSize` rows. The sample is then always a multiple of 1024 rows, as in Rust. Taking
    /// exactly 1% instead (2622 of 262144 rows) penalized FastLanes bit-packing, which pads to
    /// 1024-value blocks: on such a sample 7-bit codes measured larger than raw bytes and lost,
    /// though they win on the full chunk (#458).
    static int sampleSize(int n, EncodeContext ctx) {
        long strides = (long) (n * ctx.sampleFraction()) / SAMPLE_STRIDE;
        strides = (strides + STRIDE_MULTIPLE - 1) / STRIDE_MULTIPLE * STRIDE_MULTIPLE;
        strides = Math.max(strides, Math.max(1, ctx.minSampleSize() / SAMPLE_STRIDE));
        return (int) Math.min(strides * SAMPLE_STRIDE, n);
    }

    /// Build a stratified sample: pick [#SAMPLE_STRIDE]-row contiguous strides at random
    /// offsets, concatenated. Preserves local run structure (so RunEnd/RLE can win)
    /// while covering breadth (so cardinality-based encoders see realistic distinct counts).
    /// Falls back to first-N when the data is short enough for one stride to span it.
    static Object stratifiedSample(Object data, int sampleSize, long seed) {
        return switch (data) {
            case StructData(var fieldArrays) -> {
                List<Object> sliced = fieldArrays.stream()
                        .map(f -> stratifiedSample(f, sampleSize, seed)).toList();
                yield new StructData(sliced);
            }
            case FixedSizeListData(var elements, var outerLen) -> {
                int size = (int) (RowCount.of(elements) / Math.max(1, outerLen));
                yield new FixedSizeListData(sampleRows(elements, size, (int) outerLen, sampleSize, seed), sampleSize);
            }
            case NullableData(var values, var validity) -> new NullableData(
                    stratifiedSample(values, sampleSize, seed), (boolean[]) stratifiedSample(validity, sampleSize, seed));
            case boolean[] a -> {
                boolean[] out = new boolean[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case byte[] a -> {
                byte[] out = new byte[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case short[] a -> {
                short[] out = new short[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case int[] a -> {
                int[] out = new int[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case long[] a -> {
                long[] out = new long[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case float[] a -> {
                float[] out = new float[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case double[] a -> {
                double[] out = new double[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case String[] a -> {
                String[] out = new String[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case BigDecimal[] a -> {
                BigDecimal[] out = new BigDecimal[sampleSize];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            case byte[][] a -> {
                byte[][] out = new byte[sampleSize][];
                forEachStride(a.length, sampleSize, seed, (srcOff, dstOff, len) ->
                        System.arraycopy(a, srcOff, out, dstOff, len));
                yield out;
            }
            default -> throw new IllegalArgumentException("unsupported data type: " + data.getClass());
        };
    }

    /// [#stratifiedSample(Object, int, long)] of a list's elements: the strides of `rows` rows, each
    /// row `size` elements.
    private static Object sampleRows(Object elements, int size, int rows, int sampleSize, long seed) {
        if (elements instanceof NullableData(var values, var validity)) {
            return new NullableData(sampleRows(values, size, rows, sampleSize, seed),
                    (boolean[]) sampleRows(validity, size, rows, sampleSize, seed));
        }
        Object out = java.lang.reflect.Array.newInstance(elements.getClass().getComponentType(), sampleSize * size);
        forEachStride(rows, sampleSize, seed, (srcOff, dstOff, len) ->
                System.arraycopy(elements, srcOff * size, out, dstOff * size, len * size));
        return out;
    }

    @FunctionalInterface
    private interface StrideCopy {
        void copy(int srcOff, int dstOff, int len);
    }

    /// Rust-style partitioned stratified sample (vortex-compressor::sample::stratified_slices):
    /// divide [0, n) into `strideCount` contiguous partitions, draw one random contiguous
    /// slice from each. Strides cannot overlap or cluster — every region is represented.
    ///
    /// The draw is Rust's, bit for bit ([SampleRng]), including the draw for a partition with no
    /// slack: the sample picks the winner on borderline arrays, so it has to be the same sample.
    private static void forEachStride(int n, int sampleSize, long seed, StrideCopy copier) {
        int dstOff = 0;
        for (int[] slice : compressionSlices(n, sampleSize, seed)) {
            int len = slice[1] - slice[0];
            copier.copy(slice[0], dstOff, len);
            dstOff += len;
        }
    }

    /// Rust 0.95's `sample_rows`: once the sample spans at least [#MIN_SAMPLE_CHUNKS] FastLanes
    /// chunks, it takes them whole and aligned, one from each equal partition of the array's full
    /// chunks (`sample_aligned_chunks`), so a sampled chunk holds the rows the FastLanes encodings
    /// would encode together. Shorter samples, or arrays with no more full chunks than that, take
    /// [#SAMPLE_STRIDE]-row strides from across the array.
    ///
    /// @param n          the array's length
    /// @param sampleSize the rows the sample holds, [#sampleSize(int, EncodeContext)]
    /// @param seed       the sampling seed
    /// @return `{start, end}` pairs, half-open, in order
    static List<int[]> compressionSlices(int n, int sampleSize, long seed) {
        int chunkCount = sampleSize / SAMPLE_CHUNK_LEN;
        List<int[]> aligned = chunkCount < MIN_SAMPLE_CHUNKS ? null : alignedChunkSlices(n, chunkCount, seed);
        if (aligned == null) {
            return slices(n, sampleSize, Math.max(1, sampleSize / SAMPLE_STRIDE), seed);
        }
        return aligned;
    }

    /// Rust's `sample_aligned_chunks` with FastLanes chunks: `chunkCount` whole 1024-row chunks,
    /// one drawn from each equal partition of the array's full chunks.
    ///
    /// @param n          the array's length
    /// @param chunkCount the chunks to take
    /// @param seed       the sampling seed
    /// @return `{start, end}` pairs, half-open, in order, or `null` when the array has no more
    ///         full chunks than that (Rust's `None`, the caller then uses the whole array)
    static List<int[]> alignedChunkSlices(int n, int chunkCount, long seed) {
        int fullChunks = n / SAMPLE_CHUNK_LEN;
        if (fullChunks <= chunkCount) {
            return null;
        }
        SampleRng rng = new SampleRng(seed);
        int remainder = fullChunks % chunkCount;
        int shortStep = fullChunks / chunkCount;
        List<int[]> out = new ArrayList<>(chunkCount);
        for (int p = 0; p < chunkCount; p++) {
            int start = p * shortStep + Math.min(p, remainder);
            int len = p < remainder ? shortStep + 1 : shortStep;
            int chunk = rng.nextIntInclusive(start, start + len - 1);
            out.add(new int[]{chunk * SAMPLE_CHUNK_LEN, (chunk + 1) * SAMPLE_CHUNK_LEN});
        }
        return out;
    }

    /// Rust's `sample_slices`: `count` slices of `sliceLen` rows, one from each of `count` equal
    /// partitions of `[0, n)`, or the whole array when they would cover it.
    ///
    /// @param n        the array's length
    /// @param sliceLen rows per slice
    /// @param count    the number of slices
    /// @param seed     the sampling seed
    /// @return `{start, end}` pairs, half-open, in order
    static List<int[]> sampleSlices(int n, int sliceLen, int count, long seed) {
        long total = (long) sliceLen * count;
        if (total >= n) {
            return List.of(new int[]{0, n});
        }
        return slices(n, (int) total, count, seed);
    }

    /// `stratified_slices` without its whole-array shortcut: `sampleSize` rows spread over
    /// `count` partitions, each partition's share drawn at a random offset in it.
    private static List<int[]> slices(int n, int sampleSize, int count, long seed) {
        SampleRng rng = new SampleRng(seed);
        int partRemainder = n % count;
        int partShortStep = n / count;
        int partLongStep = partShortStep + 1;
        int sampleRemainder = sampleSize % count;
        int sampleShortStep = sampleSize / count;
        int sampleLongStep = sampleShortStep + 1;
        List<int[]> out = new ArrayList<>(count);
        for (int s = 0; s < count; s++) {
            int partStart = s * partShortStep + Math.min(s, partRemainder);
            int partLen = s < partRemainder ? partLongStep : partShortStep;
            int sampleLen = s < sampleRemainder ? sampleLongStep : sampleShortStep;
            int maxStart = Math.max(0, partLen - sampleLen);
            int srcOff = partStart + rng.nextIntInclusive(0, maxStart);
            out.add(new int[]{srcOff, srcOff + sampleLen});
        }
        return out;
    }

    private static long primitiveBytes(DType dtype, int n) {
        if (!(dtype instanceof DType.Primitive p)) {
            return (long) n * 8;
        }
        return (long) n * p.ptype().byteSize();
    }

    /// Rust's `exact_uncompressed_size` of a primitive array: the values, plus a packed bitmap
    /// when some row is null (`validity_uncompressed_size_in_bytes`, nothing when all are valid).
    private static long uncompressedBytes(DType dtype, Object data) {
        int n = RowCount.of(data);
        long values = primitiveBytes(dtype, n);
        if (data instanceof NullableData nullable && nullable.nullCount() > 0) {
            return values + (n + 7) / 8;
        }
        return values;
    }

    /// Rust's `exact_uncompressed_size` of the `sampleSize` rows a trial encodes, the baseline
    /// every scheme must beat: the values, plus a plain bitmap when the sample holds a null. A
    /// scheme competes with the canonical array, not with the values and their validity
    /// compressed, so bit-packing a nullable dictionary pool beats it by its bitmap's bytes.
    private static long canonicalBytes(DType dtype, Object data, int sampleSize, long seed) {
        if (!(data instanceof NullableData nullable) || nullable.nullCount() == 0) {
            return primitiveBytes(dtype, sampleSize);
        }
        Object sample = sampleSize < nullable.length() ? stratifiedSample(data, sampleSize, seed) : data;
        return uncompressedBytes(dtype, sample);
    }

    /// Whether `enc` is excluded for `dtype`: by its encoding id, or, for `vortex.dict`, by the Rust
    /// dictionary scheme of that kind of values ([DictEncodingEncoder#dictExcluded]).
    private static boolean barred(EncodingEncoder enc, DType dtype, Set<EncodingId> excluded) {
        return excluded.contains(enc.encodingId())
                || enc.encodingId().equals(EncodingId.VORTEX_DICT) && DictEncodingEncoder.dictExcluded(dtype, excluded);
    }

    /// Whether `enc` may compete for `data`: it accepts the dtype, is not excluded, and, for a
    /// nullable primitive, keeps the validity itself, as every Rust scheme does on its array.
    private static boolean eligible(EncodingEncoder enc, DType dtype, Object data, EncodeContext ctx) {
        if (!enc.accepts(dtype) || barred(enc, dtype, ctx.excluded())) {
            return false;
        }
        // Rust's canonical text is `vortex.varbinview`, the baseline every scheme must beat, and
        // its `VarBinScheme` re-encodes binary only
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            EncodingId id = enc.encodingId();
            if (id.equals(EncodingId.VORTEX_VARBINVIEW) || id.equals(EncodingId.VORTEX_VARBIN) && dtype instanceof DType.Utf8) {
                return false;
            }
        }
        return !(data instanceof NullableData) || enc.acceptsNullable(dtype);
    }

    /// Whether a nullable column of `dtype` keeps its validity in the encoding that stores its
    /// values, as every Rust array does, rather than in a `vortex.masked` wrapper (#604): every
    /// primitive does.
    ///
    /// @param dtype the column's dtype
    /// @return `true` for a primitive
    public static boolean keepsValidity(DType dtype) {
        return dtype instanceof DType.Primitive;
    }

    /// Whether a nullable column of `dtype` carries its validity as a child of its own encoding, as
    /// Rust's `StructArray`, `ListArray`, `FixedSizeListArray`, `MapArray` (in its entries),
    /// `BoolArray` and `DecimalArray` do, rather than in a `vortex.masked` wrapper (#648, #646,
    /// #854), and as its text encodings do (FSST on its codes, OnPair, VarBinView, a dictionary's
    /// null entry).
    ///
    /// @param dtype the column's dtype
    /// @return `true` for a struct, a list, a fixed-size list, a map, a bool, a decimal, utf8 or binary
    public static boolean carriesValidity(DType dtype) {
        return dtype instanceof DType.Struct || dtype instanceof DType.List || dtype instanceof DType.Map
                || dtype instanceof DType.FixedSizeList || dtype instanceof DType.Bool
                || dtype instanceof DType.Decimal
                || dtype instanceof DType.Utf8 || dtype instanceof DType.Binary;
    }

    /// Entry point: encode `data` using the best cascading strategy.
    ///
    /// Cascade parameters (depth, sampling, exclusions) are taken from `ctx`.
    /// Use [EncodeContext#ofDepth(int, Arena, WriteRegistry)]
    /// to build a context with cascade depth set.
    ///
    /// @param dtype the logical type of the data to encode
    /// @param data  input data in the format expected by the candidate encodings
    /// @param ctx   encoding context supplying the arena, encoder map, and cascade parameters
    /// @return the [EncodeResult] produced by the winning encoding
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        // A NullableData is Rust's validity bitmap: the writer drops a batch's validity without a
        // null where it enters (NullableData#withoutAllValid, Rust's Validity::AllValid). A bitmap
        // whose rows are all valid, a slice of one with nulls elsewhere, is dropped as Rust's
        // resolve_validity drops it, once the constant(true) it compresses to is smaller: from 17
        // rows on (#856). A bool keeps it to the end, out of reach of the bool schemes, which take a
        // non-nullable array only; an extension's storage is that array too.
        if (data instanceof NullableData nullable && !(dtype instanceof DType.Bool)
                && (keepsValidity(dtype) || carriesValidity(dtype) || dtype instanceof DType.Extension)
                && BitmapCompressor.isAllValid(nullable.validity(), ctx)) {
            return encodeWithCtx(dtype, nullable.values(), ctx);
        }
        return encodeWithCtx(dtype, data, ctx);
    }

    private EncodeResult encodeWithCtx(DType dtype, Object data, EncodeContext ctx) {
        return encodeWithCtx(dtype, data, ctx, true);
    }

    /// @param traced whether to record a `Compress` event; `false` for the retry of an array whose
    ///               first attempt, already inside one, did not apply
    private EncodeResult encodeWithCtx(DType dtype, Object data, EncodeContext ctx, boolean traced) {
        var event = new CompressEvent();
        event.begin();
        // a primitive's stats are shared by the competition and its node stats: Rust caches them on the
        // array, and reads min and max from there instead of scanning again
        ArrayAndStats input = null;
        if (dtype instanceof DType.Primitive) {
            input = withStats(dtype, data, ctx);
        }
        EncodeResult result = encodeArray(dtype, data, ctx, input);
        if (traced && !ctx.sample()) {
            CompressorEvents.compress(event, ctx, dtype, data, result);
        }
        NodeStats own = result.rootNode().stats();
        if (ctx.sample() || own != null && !own.isEmpty()) {
            return result;
        }
        return new EncodeResult(result.rootNode().withStats(nodeStats(dtype, data, result.rootNode().encodingId(), input)),
                result.encodedBuffers(), result.statsMin(), result.statsMax());
    }

    /// The stats Rust keeps on the node of an array it compressed, here a child of the segment's root
    /// as much as the root itself ([CachedNodeStats]).
    ///
    /// @param dtype the array's dtype
    /// @param data  the array
    /// @param root  the encoding the array was compressed to
    /// @param input the array's stats if it has any, whose min and max are reused when the competition
    ///              already computed them
    /// @return the stats the node carries
    private static NodeStats nodeStats(DType dtype, Object data, EncodingId root, ArrayAndStats input) {
        if (dtype instanceof DType.Bool) {
            if (!root.equals(EncodingId.VORTEX_BOOL) || !(data instanceof boolean[] bools)) {
                return NodeStats.NONE;
            }
            return CachedNodeStats.ofBool(bools.length, SimdOperationsSupport.preferred().allEqual(bools));
        }
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            if (!root.equals(EncodingId.VORTEX_VARBINVIEW)) {
                return NodeStats.NONE;
            }
            long nulls = data instanceof NullableData nullable ? nullable.nullCount() : 0L;
            return CachedNodeStats.ofView(nulls, viewBytes(data, Integer.MAX_VALUE, 0L));
        }
        if (!(dtype instanceof DType.Primitive)) {
            return NodeStats.NONE;
        }
        long nullCount = data instanceof NullableData nullable ? nullable.nullCount() : 0L;
        PType ptype = ((DType.Primitive) dtype).ptype();
        if (nullCount == 0 && root.equals(EncodingId.VORTEX_PRIMITIVE) && RowCount.of(data) > 0) {
            Object values = data instanceof NullableData nullable ? nullable.validValues() : data;
            if (SimdOperationsSupport.preferred().allEqual(values, ptype)) {
                return CachedNodeStats.ofUncompressedConstant();
            }
        }
        MinMax bounds = null;
        if (ptype.isInteger()) {
            bounds = integerBounds((DType.Primitive) dtype, data, input);
        }
        return CachedNodeStats.of(dtype, root, bounds == null ? null : bounds.min(), bounds == null ? null : bounds.max(),
                RowCount.of(data), nullCount);
    }

    /// The bounds of an integer array's valid values: from the stats the competition computed when it
    /// did, else by scanning for them.
    static MinMax integerBounds(DType.Primitive dtype, Object data, ArrayAndStats input) {
        ArrayStats computed = null;
        if (input != null) {
            computed = input.statsIfComputed();
        }
        // no values (empty, or every row null) is the EMPTY stats, and has no bounds to reuse
        if (computed != null && computed.valueCount() > 0) {
            return PrimitiveEncodingEncoder.integerMinMax(dtype.ptype(), computed.min(), computed.max());
        }
        return ZoneMapStats.of(dtype, data);
    }

    private EncodeResult encodeArray(DType dtype, Object data, EncodeContext ctx, ArrayAndStats input) {
        if (dtype instanceof DType.Bool && data instanceof NullableData nullable) {
            return encodeNullableBool(nullable, ctx);
        }
        if (dtype instanceof DType.FixedSizeList && data instanceof NullableData nullable) {
            return encodeNullableFixedSizeList(dtype, nullable, ctx);
        }
        if (keepsValidity(dtype) && data instanceof NullableData nullable) {
            return encodeNullablePrimitive(dtype, nullable, ctx, input);
        }
        // An all-null decimal is one null constant, before any scheme, as for a primitive.
        if (dtype instanceof DType.Decimal && data instanceof NullableData nullable
                && MaskedEncodingEncoder.isNullConstant(nullable.validity(), ctx)) {
            return MaskedEncodingEncoder.nullConstant();
        }
        if (dtype instanceof DType.Decimal decimal) {
            Optional<EncodeResult> constant = decimalConstant(decimal, data, ctx);
            if (constant.isPresent()) {
                return constant.get();
            }
        }
        if (dtype instanceof DType.Struct structDtype) {
            return data instanceof NullableData(StructData fields, boolean[] validity)
                    ? encodeStruct(structDtype, fields, validity, ctx)
                    : encodeStruct(structDtype, (StructData) data, null, ctx);
        }

        // A list column carries ListData, or ListViewData when the caller picked list-view storage;
        // only the former is a vortex.list the cascade can compress.
        if (dtype instanceof DType.List listDtype) {
            if (data instanceof ListData list) {
                return encodeList(listDtype, list, null, ctx);
            }
            if (data instanceof NullableData(ListData list, boolean[] validity)) {
                return encodeList(listDtype, list, validity, ctx);
            }
            if (data instanceof ListViewData view) {
                return encodeListView(listDtype, view, null, ctx);
            }
            if (data instanceof NullableData(ListViewData view, boolean[] validity)) {
                return encodeListView(listDtype, view, validity, ctx);
            }
        }
        // Rust's compress_fsl_dense: the elements compressed like a column of their own (#855), the
        // node FixedSizeListEncodingEncoder builds.
        // ponytail: Rust first takes a chunk of one list as a constant when smaller; not here
        if (dtype instanceof DType.FixedSizeList fsl && data instanceof FixedSizeListData list) {
            EncodeResult elements = encodeChild(fsl.elementType(), list.elements(), ctx);
            EncodeNode root = new EncodeNode(EncodingId.VORTEX_FIXED_SIZE_LIST, MemorySegment.ofArray(new byte[0]),
                    new EncodeNode[]{elements.rootNode()}, new int[0]);
            return new EncodeResult(root, elements.encodedBuffers(), null, null);
        }
        // Rust's compress_map_array: the entries list view is compressed as one, never turned
        // into a list, and the map keeps its validity in it
        if (dtype instanceof DType.Map map) {
            DType.List entries = new DType.List(map.entriesDtype(), map.nullable());
            EncodeResult result;
            if (data instanceof NullableData(ListViewData view, boolean[] validity)) {
                result = encodeListViewArray(entries, view, validity, ctx);
            } else if (data instanceof ListViewData view) {
                result = encodeListViewArray(entries, view, null, ctx);
            } else {
                throw new VortexException(EncodingId.VORTEX_MAP, "expected ListViewData, got "
                        + (data == null ? "null" : data.getClass().getName()));
            }
            EncodeNode root = new EncodeNode(EncodingId.VORTEX_MAP, null, new EncodeNode[]{result.rootNode()},
                    new int[0]);
            return new EncodeResult(root, result.encodedBuffers(), null, null);
        }

        // Utf8/Binary: same sample-and-measure competition as Primitive below (Dict/VarBin
        // compete on Utf8 too; FSST, VarBinView, and Zstd compete on both — all genuinely measured)
        // rather than the extension-type first-match dispatch. No stats are computed —
        // DictEncodingEncoder.expectedRatio() already defers to this path for Utf8 rather than
        // consuming them, Binary isn't a Dict candidate at all — and there is no cheap analytic
        // "no compression" baseline the way primitiveBytes is for fixed-width types, so the
        // competition simply keeps whichever accepting encoder measures smallest
        // (VarBinEncodingEncoder unconditionally accepts both, so a winner always exists in
        // practice).
        if (dtype instanceof DType.Utf8 || dtype instanceof DType.Binary) {
            if (data instanceof NullableData nullable) {
                Optional<EncodeResult> constant = nullableTextConstant(dtype, nullable, ctx);
                if (constant.isPresent()) {
                    return constant.get();
                }
            }
            return competeAndEncode(dtype, new ArrayAndStats(dtype, data, StatsOptions.defaults()), ctx,
                    sampleSize -> viewBytes(data, sampleSize, ctx.sampleSeed()));
        }

        // Remaining non-primitives (extension types, List, ...): find the accepting encoding and
        // splice through it so its cascaded children (e.g. datetimeparts → days/seconds/
        // subseconds) are recursively compressed rather than stored as raw primitives. Honor the
        // excluded set so spliceResult's notApplicable retry can rotate to the next accepting
        // encoding (e.g. DateTimePartsEncoding → ExtEncoding for a date, or an all-null chunk).
        if (dtype instanceof DType.Extension ext) {
            EncodingId scheme = findPrimitiveEncoding(dtype, ctx.excluded()).encodingId();
            if (!scheme.equals(EncodingId.VORTEX_EXT) && constantStorage(ext, data, ctx)) {
                // Rust's constant check takes a constant before any scheme and, when the constant
                // is not smaller (a one-row zone table), leaves the array to its storage: no
                // vortex.datetimeparts competes (#849). vortex.ext takes the plain timestamps,
                // not the Parquet importer's pre-split carrier.
                Object storageData = data instanceof DateTimePartsData parts ? parts.timestamps() : data;
                return withoutExtAroundConstant(encodeExtension(dtype, storageData, ctx.withExcluded(scheme)));
            }
            return withoutExtAroundConstant(encodeExtension(dtype, data, ctx));
        }
        if (dtype instanceof DType.Decimal decimal) {
            return encodeDecimal(decimal, data, ctx);
        }
        if (dtype instanceof DType.Bool && data instanceof boolean[] bools) {
            return encodeBool(bools, ctx);
        }
        if (!(dtype instanceof DType.Primitive)) {
            return spliceResult(findPrimitiveEncoding(dtype, data, ctx.excluded()), dtype, data, ctx);
        }

        return competeAndEncode(dtype, input, ctx, sampleSize -> canonicalBytes(dtype, data, sampleSize, ctx.sampleSeed()));
    }

    /// A bool array is a `vortex.constant` when it is one value and that is smaller: Rust's
    /// constant check only wins when the constant is smaller than the packed bits, which it is from
    /// 17 rows (3 bytes) on, so a zone table's three flags, or a few rows, stay bool. Otherwise
    /// Rust's bool schemes compete, run-end and sparse by their estimates, as for a validity bitmap
    /// (#828: `choose_and_compress` keeps the winner only when smaller, as `compress_bitmap` does).
    private EncodeResult encodeBool(boolean[] bools, EncodeContext ctx) {
        boolean constantPays = (bools.length + 7) / 8 > CONSTANT_BOOL_BYTES;
        if (constantPays && !ctx.sample() && !ctx.excluded().contains(EncodingId.VORTEX_CONSTANT)
                && SimdOperationsSupport.preferred().allEqual(bools)) {
            return new ConstantEncodingEncoder().encode(DTypes.BOOL, bools, ctx);
        }
        if (ctx.allowedCascading() <= 0 || !boolSchemesAllowed(ctx)) {
            return CANONICAL_BOOL.encode(DTypes.BOOL, bools, ctx);
        }
        return BitmapCompressor.compress(bools, ctx);
    }

    /// Whether the candidate set allows Rust's bool schemes: Rust's builder drops a scheme whose
    /// output is not allowed, and a [io.github.dfa1.vortex.writer.ColumnEncoding] or a custom
    /// encoder list is the whole candidate set. Run-end and sparse (whose patch values are a
    /// constant) are offered together, as the default set always has both.
    private static boolean boolSchemesAllowed(EncodeContext ctx) {
        Map<EncodingId, EncodingEncoder> encoders = ctx.registry().encoderMap();
        for (EncodingId id : List.of(EncodingId.VORTEX_RUNEND, EncodingId.VORTEX_SPARSE, EncodingId.VORTEX_CONSTANT)) {
            if (!encoders.containsKey(id) || ctx.excluded().contains(id)) {
                return false;
            }
        }
        return true;
    }

    /// Rust's `choose_and_compress` for a text array with nulls, before any scheme: an all-null
    /// array is a null constant, and one whose valid rows hold one value a `vortex.constant` masked
    /// by the validity when that is smaller than the canonical array, which is kept otherwise
    /// (`compress_as_constant`). Never on a sample. Otherwise the schemes compete, each with the
    /// validity in its own array.
    private static Optional<EncodeResult> nullableTextConstant(DType dtype, NullableData data, EncodeContext ctx) {
        if (MaskedEncodingEncoder.isNullConstant(data.validity(), ctx)) {
            return Optional.of(MaskedEncodingEncoder.nullConstant());
        }
        if (ctx.sample() || ctx.excluded().contains(EncodingId.VORTEX_CONSTANT) || data.length() == data.nullCount()) {
            return Optional.empty();
        }
        Object valid = data.validValues();
        if (!ConstantEncodingEncoder.isConstantText(valid)) {
            return Optional.empty();
        }
        // a short all-valid bitmap (#856) is the bare constant, as Rust's compress_constant gives it
        EncodeResult constant = new ConstantEncodingEncoder().encode(dtype, valid, ctx);
        EncodeResult result = constant;
        if (data.nullCount() > 0) {
            result = MaskedEncodingEncoder.masked(constant, data.validity(), ctx);
        }
        if (totalBytes(result) < viewBytes(data, Integer.MAX_VALUE, 0L)) {
            return Optional.of(result);
        }
        return Optional.of(new VarBinViewEncodingEncoder().encode(dtype, data, ctx));
    }

    /// Rust's constant check for a decimal array, run in the compressor before any scheme and never
    /// on a sample: when every valid value is equal the array is one `vortex.constant`, wrapped in
    /// `vortex.masked` with the validity when some row is null, and kept only if that is smaller than
    /// the plain values (`compress_as_constant`).
    private static Optional<EncodeResult> decimalConstant(DType.Decimal dtype, Object data, EncodeContext ctx) {
        if (ctx.sample() || ctx.excluded().contains(EncodingId.VORTEX_CONSTANT)) {
            return Optional.empty();
        }
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData nullable) {
            validity = nullable.validity();
            values = nullable.values();
        }
        if (!(values instanceof BigDecimal[] decimals)) {
            return Optional.empty();
        }
        BigDecimal[] valid = decimals;
        if (validity != null) {
            valid = new BigDecimal[decimals.length - ((NullableData) data).nullCount()];
            for (int i = 0, j = 0; i < decimals.length; i++) {
                if (validity[i]) {
                    valid[j++] = decimals[i];
                }
            }
        }
        Optional<EncodeResult> constant = ConstantEncodingEncoder.encodeDecimalIfConstant(dtype, valid);
        // the canonical array's bytes, its bitmap counted, as Rust's compress_as_constant compares them
        long canonical = (long) decimals.length * dtype.byteWidth() + (validity == null ? 0 : (decimals.length + 7) / 8);
        if (constant.isEmpty() || totalBytes(constant.get()) >= canonical) {
            return Optional.empty();
        }
        if (validity == null || ((NullableData) data).nullCount() == 0) {
            return constant;
        }
        EncodeResult bool = new BoolEncodingEncoder().encode(DTypes.BOOL, validity, ctx);
        EncodeNode validityNode = EncodeNode.remapBufferIndices(bool.rootNode(), constant.get().encodedBuffers().size());
        List<EncodedBuffer> buffers = new ArrayList<>(constant.get().encodedBuffers());
        buffers.addAll(bool.encodedBuffers());
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_MASKED, null,
                new EncodeNode[]{constant.get().rootNode(), validityNode}, new int[0]);
        return Optional.of(new EncodeResult(root, List.copyOf(buffers), constant.get().statsMin(),
                constant.get().statsMax()));
    }

    /// Rust's `DecimalScheme`: a decimal is split into `vortex.decimal_byte_parts` only when that is
    /// strictly smaller than the plain `vortex.decimal` (its values, plus a packed bitmap when some
    /// row is null). On a few rows, as in a zone-stats table, the parts cost as much as the plain
    /// values and the decimal stays canonical (#646).
    ///
    /// Rust 0.95 has byte parts compete with its `DecimalDictScheme` as the default
    /// (`EstimateVerdict::AlwaysUse` in `choose_best_scheme`): once the dictionary has an estimate,
    /// byte parts are measured on the sample after it and win only with a strictly better ratio.
    /// Without a dictionary estimate they win unmeasured.
    private EncodeResult encodeDecimal(DType.Decimal dtype, Object data, EncodeContext ctx) {
        EncodingEncoder dict = dictionaryFor(dtype, ctx);
        if (dict != null && DictEncodingEncoder.decimalRatio(dtype, data) instanceof Estimate.Ratio(double ratio)
                && !(bytePartsSampleRatio(dtype, data, ctx) > ratio)) {
            EncodeResult result = spliceResult(dict, dtype, data, ctx);
            if (totalBytes(result) < plainDecimalBytes(dtype, data)) {
                return result;
            }
            return CANONICAL_DECIMAL.encode(dtype, data, ctx);
        }
        EncodeResult scheme = encodeDecimalScheme(dtype, data, ctx);
        if (!scheme.rootNode().encodingId().equals(EncodingId.VORTEX_DECIMAL_BYTE_PARTS)) {
            return scheme;
        }
        if (totalBytes(scheme) < plainDecimalBytes(dtype, data)) {
            return scheme;
        }
        return CANONICAL_DECIMAL.encode(dtype, data, ctx);
    }

    private EncodeResult encodeDecimalScheme(DType.Decimal dtype, Object data, EncodeContext ctx) {
        return spliceResult(findPrimitiveEncoding(dtype, data, ctx.excluded()), dtype, data, ctx);
    }

    /// The dictionary a decimal chunk may compete with: none past the cascade or where barred.
    private EncodingEncoder dictionaryFor(DType.Decimal dtype, EncodeContext ctx) {
        if (ctx.finishedCascading() || DictEncodingEncoder.dictExcluded(dtype, ctx.excluded())) {
            return null;
        }
        for (EncodingEncoder enc : encodings) {
            if (enc.encodingId().equals(EncodingId.VORTEX_DICT)) {
                return enc;
            }
        }
        return null;
    }

    /// Byte parts' ratio on the array's sample, as Rust estimates a sampled scheme: the sample's
    /// exact uncompressed size over its encoding's bytes. A sample of only nulls compresses to
    /// nothing, which beats any ratio.
    private double bytePartsSampleRatio(DType.Decimal dtype, Object data, EncodeContext ctx) {
        int n = RowCount.of(data);
        int sampleSize = sampleSize(n, ctx);
        Object sample = sampleSize < n ? stratifiedSample(data, sampleSize, ctx.sampleSeed()) : data;
        if (sample instanceof NullableData nullable && nullable.nullCount() == nullable.length()) {
            return Double.POSITIVE_INFINITY;
        }
        long after = totalBytes(encodeDecimalScheme(dtype, sample, ctx.withSampling()));
        return after == 0 ? Double.POSITIVE_INFINITY : (double) plainDecimalBytes(dtype, sample) / after;
    }

    /// The plain `vortex.decimal`: its values, plus a packed bitmap when some row is null.
    private static long plainDecimalBytes(DType.Decimal dtype, Object data) {
        int n = RowCount.of(data);
        long plain = (long) n * dtype.byteWidth();
        if (data instanceof NullableData nullable && nullable.nullCount() > 0) {
            plain += (n + 7) / 8;
        }
        return plain;
    }

    /// Rust's `is_constant_for_compression` on an extension array: its valid storage values are
    /// all equal. Never on a sample, as a constant sample says nothing of the array.
    private static boolean constantStorage(DType.Extension dtype, Object data, EncodeContext ctx) {
        if (ctx.sample() || ctx.excluded().contains(EncodingId.VORTEX_CONSTANT)
                || !(dtype.storageDType() instanceof DType.Primitive storage)) {
            return false;
        }
        Object values = data instanceof NullableData nullable ? nullable.validValues() : data;
        if (values instanceof DateTimePartsData parts) {
            values = parts.timestamps();
        }
        return RowCount.of(values) > 0 && SimdOperationsSupport.preferred().allEqual(values, storage.ptype());
    }

    /// Rust's `choose_and_compress` checks the extension array itself for a constant before any
    /// scheme (`is_constant_for_compression` compares the storage), so a constant extension column,
    /// masked or not, is a bare `vortex.constant` of the extension dtype, never a `vortex.ext`
    /// around one (#849: a zone table's min of a one-day date column).
    private static EncodeResult withoutExtAroundConstant(EncodeResult result) {
        EncodeNode root = result.rootNode();
        if (!root.encodingId().equals(EncodingId.VORTEX_EXT)) {
            return result;
        }
        EncodeNode storage = root.children()[0];
        boolean constant = storage.encodingId().equals(EncodingId.VORTEX_CONSTANT)
                || (storage.encodingId().equals(EncodingId.VORTEX_MASKED)
                && storage.children()[0].encodingId().equals(EncodingId.VORTEX_CONSTANT));
        if (!constant) {
            return result;
        }
        return new EncodeResult(storage, result.encodedBuffers(), result.statsMin(), result.statsMax());
    }

    /// Rust 0.96's `compress_canonical` for an extension array (`compressor/cascade.rs`): an
    /// extension scheme such as `vortex.datetimeparts` competes on the array's sample against
    /// `ExtensionStorageScheme`, the storage compressed as `vortex.ext`, which must come out
    /// strictly smaller to win; only the winner runs on the full column. On a few rows, as in a
    /// zone-stats table, the split parts cost more than the plain storage (#634). A constant needs
    /// no comparison.
    private EncodeResult encodeExtension(DType dtype, Object data, EncodeContext ctx) {
        EncodingEncoder encoder = findPrimitiveEncoding(dtype, ctx.excluded());
        // without a competing scheme the storage default wins unestimated
        if (encoder.encodingId().equals(EncodingId.VORTEX_EXT) || ctx.excluded().contains(EncodingId.VORTEX_EXT)) {
            return spliceResult(encoder, dtype, data, ctx);
        }
        // the Parquet importer's pre-split carrier holds the plain i64 storage
        Object storageData = data instanceof DateTimePartsData parts ? parts.timestamps() : data;
        int n = RowCount.of(storageData);
        int sampleSize = sampleSize(n, ctx);
        // Rust's one extension scheme, the temporal one, matches timestamps and samples them
        boolean timestamp = ((DType.Extension) dtype).extensionId().equals(ExtensionId.VORTEX_TIMESTAMP);
        boolean sampled = timestamp && !ctx.sample() && sampleSize < n;
        Object sample = sampled ? stratifiedSample(storageData, sampleSize, ctx.sampleSeed()) : data;
        EncodeContext sampleCtx = sampled ? ctx.withSampling() : ctx;
        EncodeResult scheme = spliceResult(encoder, dtype, sample, sampleCtx);
        EncodingId root = scheme.rootNode().encodingId();
        if (root.equals(EncodingId.VORTEX_EXT) || root.equals(EncodingId.VORTEX_CONSTANT)) {
            return sampled ? spliceResult(encoder, dtype, data, ctx) : scheme;
        }
        Object storageSample = sampled ? sample : storageData;
        EncodeResult storage = encodeExtension(dtype, storageSample, sampleCtx.withExcluded(root));
        // a scheme scores only below the canonical size (ratio above 1), and the default must
        // then strictly beat it
        long schemeBytes = totalBytes(scheme);
        if (schemeBytes >= uncompressedBytes(dtype, storageSample) || totalBytes(storage) < schemeBytes) {
            return sampled ? encodeExtension(dtype, storageData, ctx.withExcluded(root)) : storage;
        }
        if (!sampled) {
            return scheme;
        }
        // Rust's `accepted`: a winner picked on the sample keeps its full output only when that
        // comes out below the canonical size, else the storage is compressed instead
        EncodeResult full = spliceResult(encoder, dtype, data, ctx);
        if (totalBytes(full) >= uncompressedBytes(dtype, storageData)) {
            return encodeExtension(dtype, storageData, ctx.withExcluded(root));
        }
        return full;
    }

    /// Bundles `data` with stats under the [StatsOptions] merged from every eligible encoder,
    /// so the one scan, run lazily by the first encoder whose expectedRatio() reads stats,
    /// satisfies every later one (Rust vortex-compressor pattern).
    private ArrayAndStats withStats(DType dtype, Object data, EncodeContext ctx) {
        StatsOptions merged = StatsOptions.defaults();
        for (EncodingEncoder enc : encodings) {
            if (eligible(enc, dtype, data, ctx)) {
                merged = StatsOptions.merge(merged, enc.statsOptions());
            }
        }
        return new ArrayAndStats(dtype, data, merged);
    }

    /// Whether `dtype` goes through the competition ([#competeAndEncode]) rather than a
    /// first-match dispatch — and so whether stats verdicts apply to it.
    private static boolean competes(DType dtype) {
        return dtype instanceof DType.Primitive || dtype instanceof DType.Utf8 || dtype instanceof DType.Binary;
    }

    /// Shared sample-and-measure competition: stats-based skip/always-use sweep, then a
    /// stratified-sample cost measurement across every remaining accepting encoder, picking
    /// whichever measures smallest against `baselineFn`'s reference size.
    ///
    /// @param dtype      the logical type of the data to encode
    /// @param input      the full input data with its lazily computed stats for the
    ///                   [EncodingEncoder#expectedRatio] sweep
    /// @param ctx        encoding context supplying the arena, encoder map, and cascade parameters
    /// @param baselineFn given the sample size, returns the reference size a candidate must
    ///                   beat to win
    /// @return the [EncodeResult] produced by the winning encoding
    private EncodeResult competeAndEncode(
            DType dtype, ArrayAndStats input, EncodeContext ctx, IntToLongFunction baselineFn) {
        Object data = input.data();
        int n = RowCount.of(data);
        int sampleSize = sampleSize(n, ctx);
        Choice choice = chooseBest(dtype, input, ctx, baselineFn.applyAsLong(sampleSize),
                () -> sampleSize < n ? stratifiedSample(data, sampleSize, ctx.sampleSeed()) : data);
        return encodeChoice(choice, dtype, input, ctx);
    }

    /// Runs the winner of a selection on the full data, or the first accepting encoder when no
    /// candidate beat the baseline.
    ///
    /// A primitive winner is kept only when it comes out smaller than the array it encodes, as
    /// Rust's `choose_and_compress` accepts it (`compressor/cascade.rs`): a sample can favor a
    /// scheme the full array does not, such as bit-packing a short array that pads to a whole
    /// 1024-value block. Otherwise the array stays canonical.
    private EncodeResult encodeChoice(Choice choice, DType dtype, ArrayAndStats input, EncodeContext ctx) {
        Object data = input.data();
        EncodingEncoder canonical = findPrimitiveEncoding(dtype, ctx.excluded());
        if (choice.encoder() == null) {
            return spliceResult(canonical, dtype, data, ctx);
        }
        var event = new WinnerEvent();
        event.begin();
        boolean[] notApplicable = new boolean[1];
        // Rust reuses a winner's trial output, and prefers a trial to a winner picked on an
        // estimate that comes out larger (choose_and_compress)
        EncodeResult trial = input.trial();
        EncodeResult result;
        if (trial != null && choice.encoder().encodingId().equals(input.trialScheme())) {
            result = trial;
        } else {
            result = spliceResult(choice.encoder(), dtype, data, ctx, notApplicable);
            if (trial != null && totalBytes(trial) < totalBytes(result)) {
                result = trial;
            }
        }
        boolean accepted = !(dtype instanceof DType.Primitive && choice.encoder() != canonical
                && totalBytes(result) >= uncompressedBytes(dtype, data));
        // a scheme that did not apply was reported where it failed, and the result is another one's
        if (event.shouldCommit() && !notApplicable[0]) {
            double estimatedRatio = Double.NaN;
            if (choice.size() > 0) {
                estimatedRatio = choice.baseline() / choice.size();
            }
            String error = "";
            if (!accepted) {
                error = "not smaller than the uncompressed array";
            }
            CompressorEvents.winner(event, ctx, dtype, data, new CompressorEvents.Outcome(
                    choice.encoder().encodingId(), estimatedRatio, choice.estimated(), totalBytes(result), accepted, error));
        }
        if (!accepted) {
            return spliceResult(canonical, dtype, data, ctx);
        }
        return result;
    }

    /// The size of the canonical text array of the `sampleSize` rows a trial encodes: Rust's
    /// `vortex.varbinview` is a 16-byte view per row plus the bytes of each value too long to be
    /// inlined in it (a null row is empty), plus its validity as Rust's
    /// `validity_uncompressed_size_in_bytes` sizes it: nothing when every row is valid, the 2-byte
    /// `false` constant when none is, else a packed bitmap.
    static long viewBytes(Object data, int sampleSize, long seed) {
        Object sample = sampleSize < RowCount.of(data) ? stratifiedSample(data, sampleSize, seed) : data;
        long validityBytes = 0;
        if (sample instanceof NullableData nullable) {
            int rows = nullable.length();
            int nulls = nullable.nullCount();
            if (nulls == rows) {
                validityBytes = 2;
            } else if (nulls > 0) {
                validityBytes = (rows + 7) / 8;
            }
            sample = nullable.values();
        }
        long total = validityBytes;
        for (byte[] row : VarBinBytes.toByteArrays(sample)) {
            total += 16 + (row.length > 12 ? row.length : 0);
        }
        return total;
    }

    /// The uncompressed size of an array, for the JFR events: the values of a primitive plus its
    /// packed validity, the packed bits of a bool, and `-1` for a dtype with no cheap size (text, struct,
    /// list, extension, decimal): sizing text would copy every row.
    static long inputBytes(DType dtype, Object data) {
        if (dtype instanceof DType.Primitive) {
            return uncompressedBytes(dtype, data);
        }
        if (dtype instanceof DType.Bool) {
            return (RowCount.of(data) + 7L) / 8;
        }
        return -1;
    }

    static long totalBytes(EncodeResult result) {
        long total = 0;
        for (EncodedBuffer buffer : result.encodedBuffers()) {
            total += buffer.data().byteSize();
        }
        return total;
    }

    /// Rust's `choose_and_compress` for a primitive array with nulls: an all-null array is a null
    /// constant and one whose valid rows hold a single value is a constant masked by the validity,
    /// both decided by the compressor before any scheme (`compressor/cascade.rs`). Otherwise the
    /// schemes compete with the validity in their arrays: a sampled scheme is measured with its
    /// validity child, against the values plus a packed bitmap.
    private EncodeResult encodeNullablePrimitive(DType dtype, NullableData data, EncodeContext ctx,
            ArrayAndStats input) {
        int n = data.length();
        if (MaskedEncodingEncoder.isNullConstant(data.validity(), ctx)) {
            return MaskedEncodingEncoder.nullConstant();
        }
        if (n > 0 && ctx.allowedCascading() > 0 && !ctx.sample()
                && !ctx.excluded().contains(EncodingId.VORTEX_CONSTANT)) {
            Object valid = data.validValues();
            PType ptype = ((DType.Primitive) dtype).ptype();
            if (SimdOperationsSupport.preferred().allEqual(valid, ptype)) {
                return MaskedEncodingEncoder.maskedConstant(dtype, data, valid, ctx);
            }
        }
        int sampleSize = sampleSize(n, ctx);
        Object sample = sampleSize < n ? stratifiedSample(data, sampleSize, ctx.sampleSeed()) : data;
        Choice choice = chooseBest(dtype, input, ctx, uncompressedBytes(dtype, sample), () -> sample);
        return encodeChoice(choice, dtype, input, ctx);
    }

    /// A nullable bool as Rust's `compress_leaf` writes it (#854): an all-null one a null constant,
    /// one whose valid rows hold one value a masked constant when that is smaller, and any other a
    /// `vortex.bool` with its validity as a compressed child, as no bool scheme takes a nullable
    /// array.
    ///
    /// One without a null is Rust's all-valid array: a bare constant or a `vortex.bool` without a
    /// validity child, but still out of reach of the bool schemes, which match its nullable dtype
    /// no more than they match one with nulls.
    private EncodeResult encodeNullableBool(NullableData data, EncodeContext ctx) {
        boolean[] validity = data.validity();
        if (MaskedEncodingEncoder.isNullConstant(validity, ctx)) {
            return MaskedEncodingEncoder.nullConstant();
        }
        boolean allValid = data.nullCount() == 0;
        boolean[] valid = (boolean[]) data.validValues();
        if (validity.length > 0 && ctx.allowedCascading() > 0 && !ctx.sample()
                && !ctx.excluded().contains(EncodingId.VORTEX_CONSTANT)
                && SimdOperationsSupport.preferred().allEqual(valid)) {
            EncodeResult constant = new ConstantEncodingEncoder().encode(DTypes.BOOL, valid, ctx);
            // compress_as_constant keeps the canonical array unless the constant is smaller
            if (constant.buffers().getFirst().byteSize() < (validity.length + 7) / 8) {
                return allValid ? constant : MaskedEncodingEncoder.masked(constant, validity, ctx);
            }
        }
        EncodeResult bool = CANONICAL_BOOL.encode(DTypes.BOOL, data.values(), ctx);
        // no bounds over the values under a null, which are filler: the writer's fallback bounds
        // the valid rows, as the masked path did
        bool = new EncodeResult(bool.rootNode(), bool.encodedBuffers(), null, null);
        // an all-valid bitmap from 17 rows on is dropped, a shorter one kept, as Rust resolves it
        return bool.withValidity(validity, ctx);
    }

    /// A nullable fixed-size list keeps its validity as its own last child, as Rust's
    /// `FixedSizeListArray` does (#854); an all-null one is a null constant.
    private EncodeResult encodeNullableFixedSizeList(DType dtype, NullableData data, EncodeContext ctx) {
        if (MaskedEncodingEncoder.isNullConstant(data.validity(), ctx)) {
            return MaskedEncodingEncoder.nullConstant();
        }
        if (sparseListCompetes((DType.FixedSizeList) dtype, ctx)) {
            int nulls = data.nullCount();
            if (nulls > 0 && nulls < data.length()) {
                Optional<EncodeResult> sparse = sparseList((DType.FixedSizeList) dtype, data, nulls, ctx);
                if (sparse.isPresent()) {
                    return sparse.get();
                }
            }
        }
        return denseList(dtype, data, ctx);
    }

    /// Rust's `compress_fsl_dense`: the elements compressed, the validity resolved.
    private EncodeResult denseList(DType dtype, NullableData data, EncodeContext ctx) {
        return encodeWithCtx(dtype.withNullable(false), data.values(), ctx).withValidity(data.validity(), ctx);
    }

    /// Whether Rust's `FixedSizeListSparseScheme` may compete, before counting nulls: never inside a
    /// sample, and only with `vortex.sparse` allowed. It then needs valid and null rows.
    /// ponytail: only lists of primitives (a uuid, a vector) compete; lists of other elements stay
    /// dense, where Rust lets sparse compete on them too
    private static boolean sparseListCompetes(DType.FixedSizeList dtype, EncodeContext ctx) {
        return !ctx.sample() && ctx.allowedCascading() > 0 && dtype.elementType() instanceof DType.Primitive
                && ctx.registry().encoderMap().containsKey(EncodingId.VORTEX_SPARSE)
                && !ctx.excluded().contains(EncodingId.VORTEX_SPARSE);
    }

    /// Rust 0.96's `choose_best_scheme_with_output` for a nullable fixed-size list: the dense default
    /// (`FixedSizeListDenseScheme`, `AlwaysUse`) is scored on the array's sample first, then
    /// `FixedSizeListSparseScheme`'s callback runs with the dense score as its best so far. A score
    /// counts only above a ratio of 1 (0 here is no score), and sparse must strictly beat dense. A
    /// sample of only nulls gives dense no score (`ZeroBytes`), so sparse then scores on its estimate
    /// from the validity. The winner is kept only when its full output is below the canonical size
    /// (`accepted`); otherwise, as when nothing scores, the list is dense.
    private Optional<EncodeResult> sparseList(DType.FixedSizeList dtype, NullableData data, int nulls,
            EncodeContext ctx) {
        int n = data.length();
        int sampleSize = sampleSize(n, ctx);
        NullableData sample = data;
        int sampleNulls = nulls;
        if (sampleSize < n) {
            sample = (NullableData) stratifiedSample(data, sampleSize, ctx.sampleSeed());
            sampleNulls = sample.nullCount();
        }
        long canonical = listBytes(dtype, data, nulls);
        double denseScore = 0;
        double sparseScore = 0;
        if (sampleNulls == sample.length()) {
            // ponytail: Rust sizes the dense list by its buffers, which differs from the canonical
            // size only for nullable elements that are all null; the fallback may flip there
            double rowBytes = (double) canonical / n;
            double sparseBytes = (n - nulls) * (rowBytes + PType.narrowestUnsigned(n).byteSize());
            sparseScore = canonical / sparseBytes;
            candidate(ctx, "estimate", canonical, -1, EncodingId.VORTEX_SPARSE);
        } else {
            EncodeContext sampleCtx = ctx.withSampling();
            long before = listBytes(dtype, sample, sampleNulls);
            long denseAfter = totalBytes(denseList(dtype, sample, sampleCtx));
            denseScore = scored(before, denseAfter);
            candidate(ctx, "measured", before, denseAfter, EncodingId.VORTEX_FIXED_SIZE_LIST);
            // an all-valid sample leaves sparse the array as it is: a ratio of 1, no score
            if (sampleNulls > 0) {
                long sparseAfter = totalBytes(sparseListOf(dtype, sample, sampleNulls, sampleCtx));
                sparseScore = scored(before, sparseAfter);
                candidate(ctx, "measured", before, sparseAfter, EncodingId.VORTEX_SPARSE);
            }
        }
        if (sparseScore <= 1 || sparseScore <= denseScore) {
            return Optional.empty();
        }

        EncodeResult full = sparseListOf(dtype, data, nulls, ctx);
        long after = totalBytes(full);
        boolean accepted = after < canonical;
        CompressorEvents.winner(new WinnerEvent(), ctx, dtype, data, new CompressorEvents.Outcome(
                EncodingId.VORTEX_SPARSE, sparseScore, false, after, accepted,
                accepted ? "" : "not smaller than the canonical list"));
        return accepted ? Optional.of(full) : Optional.empty();
    }

    /// Rust's `EstimateScore` from a sample's sizes: the ratio when it is valid (above 1), else 0.
    private static double scored(long before, long after) {
        if (after == 0 || (double) before / after <= 1) {
            return 0;
        }
        return (double) before / after;
    }

    /// Commits a `Candidate` event for one side of the fixed-size-list contest.
    private static void candidate(EncodeContext ctx, String verdict, long baseline, long sampleBytes, EncodingId scheme) {
        CompressorEvents.candidate(new CandidateEvent(), ctx, new CompressorEvents.Evaluation(
                scheme, verdict, true, baseline, Double.NaN, sampleBytes));
    }

    /// The sparse array of a list: its valid rows and their positions.
    ///
    /// Rust compresses the valid rows as the scheme's child 0, a level down, but that level only
    /// resolves the list's validity: its elements are compressed from a fresh root, at the root's
    /// depth. Every list that reaches here (a column, or a uuid's storage, which `vortex.ext` keeps at
    /// its depth) is at the root's depth, so the rows are compressed at the list's depth, under a
    /// trace edge from the sparse array.
    private EncodeResult sparseListOf(DType.FixedSizeList dtype, NullableData data, int nulls, EncodeContext ctx) {
        int[] valid = data.validIndices(nulls);
        boolean[] allValid = new boolean[valid.length];
        Arrays.fill(allValid, true);
        Object elements = elementRows(((FixedSizeListData) data.values()).elements(), dtype.fixedSize(), valid);
        NullableData rows = new NullableData(new FixedSizeListData(elements, valid.length), allValid);
        EncodeContext valuesCtx = ctx.withTrace(ctx.trace().child(EncodingId.VORTEX_SPARSE, 1));
        EncodeResult values = denseList(dtype, rows, valuesCtx);
        EncodingEncoder sparse = ctx.registry().encoderMap().get(EncodingId.VORTEX_SPARSE);
        return splice(sparse, SparseEncodingEncoder.nullFilledList(dtype, valid, values, ctx), dtype, data, ctx, null);
    }

    /// The given rows of a list's elements, in order.
    private static Object elementRows(Object elements, int size, int[] rows) {
        if (elements instanceof NullableData(var values, var validity)) {
            return new NullableData(elementRows(values, size, rows), (boolean[]) elementRows(validity, size, rows));
        }
        if (!elements.getClass().isArray()) {
            throw new VortexException(EncodingId.VORTEX_FIXED_SIZE_LIST, "unsupported elements: " + elements.getClass());
        }
        Object out = java.lang.reflect.Array.newInstance(elements.getClass().getComponentType(), rows.length * size);
        for (int i = 0; i < rows.length; i++) {
            System.arraycopy(elements, rows[i] * size, out, i * size, size);
        }
        return out;
    }

    /// Rust's `exact_uncompressed_size` of a list of primitives: its elements, plus a bitmap when a
    /// row is null.
    private static long listBytes(DType.FixedSizeList dtype, NullableData data, int nulls) {
        long bytes = uncompressedBytes(dtype.elementType(), ((FixedSizeListData) data.values()).elements());
        if (nulls > 0) {
            bytes += (data.length() + 7) / 8;
        }
        return bytes;
    }

    /// The winner of a selection and the size it was scored at on the sample (or its estimate).
    ///
    /// @param encoder   the winning encoder, or `null` when none beat the baseline
    /// @param size      the winner's sample size in bytes, or the baseline when there is none;
    ///                  unmeasured when `estimated`
    /// @param estimated whether the winner won without being encoded: by [Estimate#ALWAYS_USE] or
    ///                  a stats [Estimate.Ratio], so `size` is not what it encodes to
    /// @param baseline  the uncompressed size the choice was made against
    private record Choice(EncodingEncoder encoder, double size, boolean estimated, long baseline) {
    }

    /// Rust's `choose_best_scheme` (`compressor/select.rs`), for one array.
    ///
    /// The verdict pass runs first, over the array's own stats: SKIP drops a candidate,
    /// ALWAYS_USE wins outright, and a [Estimate.Ratio] competes without encoding anything. Only
    /// the candidates left deferred ([Estimate#COMPLETE]) are trial-encoded, on the sample, which
    /// is built only if one of them needs it. Scores compare as Rust's ratios do (higher wins,
    /// only above 1 counts): a ratio `r` stands for `baseline / r` sample bytes, and a candidate
    /// must come in strictly under the best so far, starting from the baseline.
    ///
    /// @param dtype    the logical type of the array
    /// @param input    the array with its lazily computed stats
    /// @param ctx      the context the array is encoded under
    /// @param baseline the uncompressed size of the sample in bytes
    /// @param sample   the sample deferred candidates are measured on
    /// @return the winner, if any
    private Choice chooseBest(DType dtype, ArrayAndStats input, EncodeContext ctx, long baseline,
                              Supplier<Object> sample) {
        EncodingEncoder best = null;
        double bestSize = baseline;
        boolean bestEstimated = false;
        List<EncodingEncoder> deferred = new ArrayList<>();
        List<EncodingEncoder> callbackEncoders = new ArrayList<>();
        List<TrialEstimate> callbacks = new ArrayList<>();
        for (EncodingEncoder enc : encodings) {
            if (!eligible(enc, dtype, input.data(), ctx)) {
                continue;
            }
            Estimate est = competes(dtype) ? enc.expectedRatio(dtype, input, ctx) : Estimate.COMPLETE;
            if (est == Estimate.SKIP) {
                CompressorEvents.candidate(new CandidateEvent(), ctx, new CompressorEvents.Evaluation(
                        enc.encodingId(), "skip", ctx.sample(), baseline, Double.NaN, -1));
            }
            if (est == Estimate.ALWAYS_USE) {
                CompressorEvents.candidate(new CandidateEvent(), ctx, new CompressorEvents.Evaluation(
                        enc.encodingId(), "always_use", ctx.sample(), baseline, Double.NaN, -1));
                return new Choice(enc, 0, true, baseline);
            }
            if (est instanceof Estimate.Ratio(double ratio)) {
                double size = baseline / ratio;
                CompressorEvents.candidate(new CandidateEvent(), ctx, new CompressorEvents.Evaluation(
                        enc.encodingId(), "estimate", ctx.sample(), baseline, ratio, -1));
                if (size < bestSize) {
                    best = enc;
                    bestSize = size;
                    bestEstimated = true;
                }
            } else if (est == Estimate.COMPLETE) {
                deferred.add(enc);
            } else if (est instanceof TrialEstimate callback) {
                callbackEncoders.add(enc);
                callbacks.add(callback);
            }
        }
        if (deferred.isEmpty() && callbacks.isEmpty()) {
            return new Choice(best, bestSize, bestEstimated, baseline);
        }

        Supplier<Object> measuredSample = memoize(sample);
        // Rust 0.97's uses_whole_input (vortex-data/vortex#12962): an input of at most
        // WHOLE_INPUT_ROWS rows is its own sample, so its trials run in normal mode, children's
        // own sampling included, and only a real subsample is compressed as a sample
        boolean wholeInput = ctx.sample() || RowCount.of(input.data()) <= WHOLE_INPUT_ROWS;
        EncodeContext sampleCtx = wholeInput ? ctx : ctx.withSampling();
        for (EncodingEncoder enc : deferred) {
            Object measured = measuredSample.get();
            var event = new CandidateEvent();
            event.begin();
            CascadeStep step = enc.encodeCascade(dtype, measured, sampleCtx);
            // At depth 0, skip encodings that require cascade
            if (!step.isTerminal() && sampleCtx.allowedCascading() <= 0) {
                CompressorEvents.candidate(event, ctx, new CompressorEvents.Evaluation(
                        enc.encodingId(), "cascade_exhausted", true, baseline, Double.NaN, -1));
                continue;
            }
            long[] childBytes = new long[step.openChildren().size()];
            long size = amortized(measureStep(enc, step, sampleCtx, childBytes), fixedBytes(enc, step, childBytes),
                    RowCount.of(measured), RowCount.of(input.data()));
            CompressorEvents.candidate(event, ctx, new CompressorEvents.Evaluation(
                    enc.encodingId(), "measured", true, baseline, Double.NaN, size));
            if (size < bestSize) {
                best = enc;
                bestSize = size;
                bestEstimated = false;
            }
        }
        // Rust 0.95 runs every sampled estimate before any callback, so a callback sees the best
        // of them and can skip a trial that cannot beat it
        for (int c = 0; c < callbacks.size(); c++) {
            EncodingEncoder enc = callbackEncoders.get(c);
            Double bestRatio = null;
            if (best != null) {
                bestRatio = bestSize == 0 ? Double.POSITIVE_INFINITY : baseline / bestSize;
            }
            ToDoubleFunction<EncodingEncoder> sampled = scheme -> {
                CascadeStep step = scheme.encodeCascade(dtype, measuredSample.get(), sampleCtx);
                if (!step.applicable()) {
                    return Double.NaN;
                }
                long size = measureStep(scheme, step, sampleCtx);
                if (size == 0) {
                    // a whole-input trial's zero bytes are its real output, which nothing beats; a
                    // subsample's only missed the array's values
                    return wholeInput && !ctx.sample() && baseline > 0 ? Double.MAX_VALUE : Double.NaN;
                }
                return (double) baseline / size;
            };
            Estimate est = callbacks.get(c).trial().run(this, dtype, input, ctx, bestRatio, sampled);
            if (est instanceof Estimate.Ratio(double ratio)) {
                double size = baseline / ratio;
                CompressorEvents.candidate(new CandidateEvent(), ctx, new CompressorEvents.Evaluation(
                        enc.encodingId(), "trial", ctx.sample(), baseline, ratio, -1));
                if (size < bestSize) {
                    best = enc;
                    bestSize = size;
                    bestEstimated = true;
                }
            }
        }
        return new Choice(best, bestSize, bestEstimated, baseline);
    }

    private static <T> Supplier<T> memoize(Supplier<T> supplier) {
        List<T> cell = new ArrayList<>(1);
        return () -> {
            if (cell.isEmpty()) {
                cell.add(supplier.get());
            }
            return cell.getFirst();
        };
    }

    /// Encodes `data` with `encoder` as a winner is encoded, its children cascaded: a trial
    /// estimate's complete output.
    ///
    /// @param encoder the scheme to run
    /// @param dtype   the input's dtype
    /// @param data    the input
    /// @param ctx     the encode context
    /// @return the encoded array, another scheme's when `encoder` does not apply
    EncodeResult encodeWith(EncodingEncoder encoder, DType dtype, Object data, EncodeContext ctx) {
        return spliceResult(encoder, dtype, data, ctx);
    }

    /// Derives the context a child slot is filled under: one cascade level deeper, with the slot's
    /// own exclusions unioned in. Both the sample measurement and the real encode go through here,
    /// so a child can never be measured under one exclusion policy and encoded under another.
    /// An extension's storage is the exception: Rust compresses it from a fresh root
    /// (`compress_extension_storage`), and an extension is only ever reached at the depth the
    /// cascade started from, so its storage keeps that depth rather than losing a level to the
    /// `vortex.ext` wrapper (#861).
    private static EncodeContext childContext(EncodeContext ctx, EncodingEncoder parent, ChildSlot slot) {
        EncodeContext next = parent.encodingId().equals(EncodingId.VORTEX_EXT) ? ctx : ctx.withDecrementedDepth();
        return next.withExcluded(slot.excluded())
                .withTrace(ctx.trace().child(parent.encodingId(), slot.parentChildIdx()));
    }

    private long measureStep(EncodingEncoder enc, CascadeStep step, EncodeContext ctx) {
        return measureStep(enc, step, ctx, new long[step.openChildren().size()]);
    }

    /// [#measureStep(EncodingEncoder, CascadeStep, EncodeContext)], recording each open child's
    /// size in `childBytes`, in slot order.
    private long measureStep(EncodingEncoder enc, CascadeStep step, EncodeContext ctx, long[] childBytes) {
        long total = step.ownedBytes();
        List<ChildSlot> slots = step.openChildren();
        for (int i = 0; i < slots.size(); i++) {
            ChildSlot slot = slots.get(i);
            if (slot.childData() instanceof EncodeResult encoded) {
                childBytes[i] = totalBytes(encoded);
            } else {
                childBytes[i] = measureBestChild(slot.childDtype(), slot.childData(), childContext(ctx, enc, slot));
            }
            total += childBytes[i];
        }
        return total;
    }

    /// Rust's `Scheme::fixed_nbytes`: the bytes of a trial that do not grow with its rows, FSST's
    /// symbol table (symbols and their lengths) and OnPair's token dictionary (its bytes and the
    /// offsets child into them). Every other scheme reports none.
    private static long fixedBytes(EncodingEncoder enc, CascadeStep step, long[] childBytes) {
        if (enc.encodingId().equals(EncodingId.VORTEX_FSST)) {
            return step.ownedBuffers().get(0).data().byteSize() + step.ownedBuffers().get(1).data().byteSize();
        }
        if (enc.encodingId().equals(EncodingId.VORTEX_ONPAIR)) {
            long fixed = step.ownedBuffers().getFirst().data().byteSize();
            List<ChildSlot> slots = step.openChildren();
            for (int i = 0; i < slots.size(); i++) {
                if (slots.get(i).parentChildIdx() == 0) {
                    fixed += childBytes[i];
                }
            }
            return fixed;
        }
        return 0;
    }

    /// [#fixedBytes(EncodingEncoder, CascadeStep, long[])] of a finished `result`: the fixed bytes
    /// of its root, as Rust's `FSSTScheme.fixed_nbytes(..).max(OnPairScheme.fixed_nbytes(..))` on
    /// a compressed array.
    static long fixedBytes(EncodeResult result) {
        EncodeNode root = result.rootNode();
        List<EncodedBuffer> buffers = result.encodedBuffers();
        if (root.encodingId().equals(EncodingId.VORTEX_FSST)) {
            return buffers.get(root.bufferIndices()[0]).data().byteSize()
                    + buffers.get(root.bufferIndices()[1]).data().byteSize();
        }
        if (root.encodingId().equals(EncodingId.VORTEX_ONPAIR)) {
            return buffers.get(root.bufferIndices()[0]).data().byteSize() + nodeBytes(root.children()[0], buffers);
        }
        return 0;
    }

    private static long nodeBytes(EncodeNode node, List<EncodedBuffer> buffers) {
        long total = 0;
        for (int index : node.bufferIndices()) {
            total += buffers.get(index).data().byteSize();
        }
        for (EncodeNode child : node.children()) {
            total += nodeBytes(child, buffers);
        }
        return total;
    }

    /// Rust 0.95's `amortize_fixed_nbytes`: a sample pays its `fixed` bytes only at the share its
    /// `sampleLen` rows make up of the array's `fullLen`, rounded up, so a large table is not
    /// ranked by a cost that vanishes at full size. A sample of the whole array pays them in full.
    static long amortized(long total, long fixed, int sampleLen, int fullLen) {
        if (sampleLen >= fullLen) {
            return total;
        }
        long charged = Math.min(fixed, total);
        return total - charged + Math.ceilDiv(charged * sampleLen, (long) fullLen);
    }

    /// Smallest size any candidate encodes the (already sampled) child `data` to: the same
    /// [#chooseBest] selection as a full array, run on the sample itself.
    ///
    /// An empty child is returned before any selection, as Rust's `compress` does
    /// (`compressor/cascade.rs`), so it costs nothing.
    private long measureBestChild(DType dtype, Object data, EncodeContext ctx) {
        int n = RowCount.of(data);
        long baseline = uncompressedBytes(dtype, data);
        if (n == 0) {
            return baseline;
        }
        Choice choice = chooseBest(dtype, withStats(dtype, data, ctx), ctx, baseline, () -> data);
        if (choice.estimated()) {
            // Rust compresses a child for real even on a sample (`compress_child`), so an estimate
            // picks the winner but its cost is what it encodes to, and the child stays canonical
            // when that is not smaller: a FoR ratio says nothing of the 1024-value block its
            // bit-packing pads a short child to
            CascadeStep step = choice.encoder().encodeCascade(dtype, data, ctx);
            return Math.min(baseline, measureStep(choice.encoder(), step, ctx));
        }
        return Math.round(choice.size());
    }

    private EncodeResult spliceResult(EncodingEncoder winner, DType dtype, Object data, EncodeContext ctx) {
        return spliceResult(winner, dtype, data, ctx, null);
    }

    /// @param notApplicable set `[0]` when the winner did not apply to the full array and another
    ///                      encoding was used, if not `null`
    private EncodeResult spliceResult(EncodingEncoder winner, DType dtype, Object data, EncodeContext ctx,
            boolean[] notApplicable) {
        return splice(winner, winner.encodeCascade(dtype, data, ctx), dtype, data, ctx, notApplicable);
    }

    /// Resolves `step`, the cascade step `winner` took on `data`: compresses its open children and
    /// splices them under its root.
    private EncodeResult splice(EncodingEncoder winner, CascadeStep step, DType dtype, Object data, EncodeContext ctx,
            boolean[] notApplicable) {
        if (!step.applicable()) {
            // Winner was selected on a sample that looked applicable (e.g. all-constant prefix),
            // but full data is not. Re-run without this encoding.
            CompressorEvents.winner(new WinnerEvent(), ctx, dtype, data, new CompressorEvents.Outcome(
                    winner.encodingId(), Double.NaN, false, -1, false, "not applicable to the full array"));
            if (notApplicable != null) {
                notApplicable[0] = true;
            }
            return encodeWithCtx(dtype, data, ctx.withExcluded(winner.encodingId()), false);
        }

        if (step.isTerminal()) {
            return new EncodeResult(step.partialRoot(), step.ownedBuffers(), step.statsMin(), step.statsMax());
        }

        List<EncodedBuffer> allBuffers = new ArrayList<>(step.ownedBuffers());
        EncodeNode[] children = step.partialRoot().children().clone();

        for (ChildSlot slot : step.openChildren()) {
            EncodeResult childResult;
            if (slot.childData() instanceof EncodeResult encoded) {
                childResult = encoded;
            } else {
                childResult = encodeWithCtx(slot.childDtype(), slot.childData(), childContext(ctx, winner, slot));
            }

            EncodeNode childRoot = childResult.rootNode();
            if (!slot.setStats().isEmpty()) {
                NodeStats own = childRoot.stats() == null ? NodeStats.NONE : childRoot.stats();
                childRoot = childRoot.withStats(own.overriddenBy(slot.setStats()));
            }
            int bufOffset = allBuffers.size();
            children[slot.parentChildIdx()] = EncodeNode.remapBufferIndices(childRoot, bufOffset);
            allBuffers.addAll(childResult.encodedBuffers());
        }

        EncodeNode root = new EncodeNode(
                step.partialRoot().encodingId(),
                step.partialRoot().metadata(),
                children,
                step.partialRoot().bufferIndices());
        return new EncodeResult(root, List.copyOf(allBuffers), step.statsMin(), step.statsMax());
    }

    /// Encodes a struct, with its row validity as child 0 ahead of the fields when `validity` is
    /// non-null — the `vortex.struct` shape the reader (and Rust) expect for a nullable struct.
    private EncodeResult encodeStruct(DType.Struct dtype, StructData data, boolean[] validity, EncodeContext ctx) {
        List<Object> fields = data.fieldArrays();
        List<DType> fieldTypes = dtype.fieldTypes();
        List<EncodedBuffer> allBuffers = new ArrayList<>();
        int fieldOffset = validity == null ? 0 : 1;
        EncodeNode[] children = new EncodeNode[fields.size() + fieldOffset];
        if (validity != null) {
            EncodeResult validityResult = MaskedEncodingEncoder.encodeValidity(validity, ctx);
            children[0] = validityResult.rootNode();
            allBuffers.addAll(validityResult.encodedBuffers());
        }
        for (int i = 0; i < fields.size(); i++) {
            DType fieldDtype = fieldTypes.get(i);
            Object fieldData = fields.get(i);
            EncodeResult fieldResult = encodeChild(fieldDtype, fieldData, ctx);
            int bufOffset = allBuffers.size();
            children[fieldOffset + i] = EncodeNode.remapBufferIndices(fieldResult.rootNode(), bufOffset);
            allBuffers.addAll(fieldResult.encodedBuffers());
        }
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_STRUCT, null, children, new int[0]);
        return new EncodeResult(root, List.copyOf(allBuffers), null, null);
    }

    /// Encodes a child of a struct or list. A nullable child arrives as `NullableData(values,
    /// validity)`, not the dense array (`String[]`, `byte[][]`, ...) the per-dtype dispatch
    /// expects. A nullable primitive keeps its validity in the encoding that stores its values and
    /// a nullable column of a type [#carriesValidity(DType)] names carries it as a child of its
    /// own, so those recurse; any other nullable child is masked.
    private EncodeResult encodeChild(DType dtype, Object data, EncodeContext ctx) {
        boolean masked = data instanceof NullableData && !(dtype instanceof DType.Extension)
                && !carriesValidity(dtype) && !keepsValidity(dtype);
        if (masked) {
            return new MaskedEncodingEncoder().encode(dtype, data, ctx);
        }
        return encode(dtype, data, ctx);
    }

    /// Encodes a list as `vortex.list`: its elements and its offsets, each compressed by the
    /// cascade like a column of their own, and its row validity as a third child when `validity`
    /// is non-null, the shape the reader (and Rust) expect for a nullable list.
    private EncodeResult encodeList(DType.List dtype, ListData data, boolean[] validity, EncodeContext ctx) {
        List<EncodedBuffer> allBuffers = new ArrayList<>();
        EncodeResult elements = encodeChild(dtype.elementType(), data.elements(), ctx);
        EncodeNode elementsNode = EncodeNode.remapBufferIndices(elements.rootNode(), 0);
        allBuffers.addAll(elements.encodedBuffers());

        long[] offsets = Arrays.copyOf(data.offsets(), (int) data.outerLen() + 1);
        EncodeResult offsetsResult = encode(OFFSETS, offsets, ctx);
        EncodeNode offsetsNode = EncodeNode.remapBufferIndices(offsetsResult.rootNode(), allBuffers.size());
        allBuffers.addAll(offsetsResult.encodedBuffers());

        EncodeNode[] children = new EncodeNode[validity == null ? 2 : 3];
        children[0] = elementsNode;
        children[1] = offsetsNode;
        if (validity != null) {
            EncodeResult validityResult = MaskedEncodingEncoder.encodeValidity(validity, ctx);
            children[2] = EncodeNode.remapBufferIndices(validityResult.rootNode(), allBuffers.size());
            allBuffers.addAll(validityResult.encodedBuffers());
        }
        byte[] metadata = new ProtoListMetadata(offsets[offsets.length - 1],
                ProtoPType.fromValue(PType.I64.ordinal())).encode();
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_LIST, MemorySegment.ofArray(metadata), children,
                new int[0]);
        return new EncodeResult(root, List.copyOf(allBuffers), null, null);
    }

    /// Encodes a list view as Rust's `compress_canonical` does: one whose rows reference no element
    /// as the `vortex.list` Rust converts it to once `compact` trims the elements (an imported
    /// list view is never marked zero-copy to a list, so that is the only conversion), any other
    /// as a `vortex.listview`.
    ///
    /// ponytail: Rust's `compact` also trims unreferenced elements around the referenced ones and
    /// rebases the offsets; a list view with such elements keeps them here (another `elements_len`).
    private EncodeResult encodeListView(DType.List dtype, ListViewData data, boolean[] validity, EncodeContext ctx) {
        if (referencesNoElement(data)) {
            ListData list = new ListData(data.elements(), new long[(int) data.outerLen() + 1], data.outerLen());
            return encodeList(dtype, list, validity, ctx);
        }
        return encodeListViewArray(dtype, data, validity, ctx);
    }

    /// Rust's `compress_list_view_array`: the elements compressed like a column of their own, the
    /// offsets and the sizes each narrowed to the smallest integer type that holds them and
    /// compressed, and the row validity as a fourth child when `validity` is non-null.
    private EncodeResult encodeListViewArray(DType.List dtype, ListViewData data, boolean[] validity,
                                             EncodeContext ctx) {
        List<EncodedBuffer> allBuffers = new ArrayList<>();
        EncodeResult elements = encodeChild(dtype.elementType(), data.elements(), ctx);
        allBuffers.addAll(elements.encodedBuffers());
        EncodeNode[] children = new EncodeNode[validity == null ? 3 : 4];
        children[0] = elements.rootNode();
        int n = (int) data.outerLen();
        PType offsetsPType = narrowest(data.offsets(), n);
        PType sizesPType = narrowest(data.sizes(), n);
        EncodeResult offsets = encode(new DType.Primitive(offsetsPType, false),
                PrimitiveArrays.fromIntsArray(rows(data.offsets(), n), offsetsPType, EncodingId.VORTEX_LISTVIEW),
                ctx);
        children[1] = EncodeNode.remapBufferIndices(offsets.rootNode(), allBuffers.size());
        allBuffers.addAll(offsets.encodedBuffers());
        EncodeResult sizes = encode(new DType.Primitive(sizesPType, false),
                PrimitiveArrays.fromIntsArray(rows(data.sizes(), n), sizesPType, EncodingId.VORTEX_LISTVIEW),
                ctx);
        children[2] = EncodeNode.remapBufferIndices(sizes.rootNode(), allBuffers.size());
        allBuffers.addAll(sizes.encodedBuffers());
        if (validity != null) {
            EncodeResult validityResult = MaskedEncodingEncoder.encodeValidity(validity, ctx);
            children[3] = EncodeNode.remapBufferIndices(validityResult.rootNode(), allBuffers.size());
            allBuffers.addAll(validityResult.encodedBuffers());
        }
        byte[] metadata = new ProtoListViewMetadata(RowCount.of(data.elements()),
                ProtoPType.fromValue(offsetsPType.ordinal()), ProtoPType.fromValue(sizesPType.ordinal())).encode();
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_LISTVIEW, MemorySegment.ofArray(metadata), children,
                new int[0]);
        return new EncodeResult(root, List.copyOf(allBuffers), null, null);
    }

    /// Whether no row of `data` references an element: Rust's `compact` leaves such a list view
    /// without elements.
    private static boolean referencesNoElement(ListViewData data) {
        int[] sizes = data.sizes();
        for (int i = 0; i < data.outerLen(); i++) {
            if (sizes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /// The first `n` of `values`, without a copy when that is all of them.
    private static int[] rows(int[] values, int n) {
        if (values.length < n) {
            throw new VortexException(EncodingId.VORTEX_LISTVIEW, values.length + " offsets or sizes for " + n + " rows");
        }
        return values.length == n ? values : Arrays.copyOf(values, n);
    }

    /// The narrowest integer type holding the first `n` of `values`, as Rust's
    /// `PrimitiveArray::narrow`, which gives no rows a `u8` buffer.
    private static PType narrowest(int[] values, int n) {
        if (n == 0) {
            return PType.U8;
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            min = Math.min(min, values[i]);
            max = Math.max(max, values[i]);
        }
        return PType.narrowest(min, max);
    }

    private EncodingEncoder findPrimitiveEncoding(DType dtype, Set<EncodingId> excluded) {
        return findPrimitiveEncoding(dtype, null, excluded);
    }

    private EncodingEncoder findPrimitiveEncoding(DType dtype, Object data, Set<EncodingId> excluded) {
        // a nullable decimal reaches only the encodings that keep its validity themselves
        boolean nullableDecimal = dtype instanceof DType.Decimal && data instanceof NullableData;
        for (EncodingEncoder enc : encodings) {
            if (barred(enc, dtype, excluded) || nullableDecimal && !enc.acceptsNullable(dtype)) {
                continue;
            }
            if (enc.encodingId().equals(EncodingId.VORTEX_PRIMITIVE) && enc.accepts(dtype)) {
                return enc;
            }
        }
        if ((dtype instanceof DType.Utf8 || dtype instanceof DType.Binary)
                && !excluded.contains(EncodingId.VORTEX_VARBINVIEW)) {
            return CANONICAL_VARBINVIEW;
        }
        // Fall through to any accepting encoding (still honoring exclusions so that
        // spliceResult's notApplicable retry rotates to the next candidate).
        for (EncodingEncoder enc : encodings) {
            if (barred(enc, dtype, excluded) || nullableDecimal && !enc.acceptsNullable(dtype)) {
                continue;
            }
            if (enc.accepts(dtype)) {
                return enc;
            }
        }
        // Rust keeps the canonical array when no configured scheme applies: canonical encodings
        // are not schemes, so a restricted candidate list never leaves a canonical type unencodable.
        return switch (dtype) {
            case DType.Primitive _ -> CANONICAL_PRIMITIVE;
            case DType.Bool _ -> CANONICAL_BOOL;
            case DType.Utf8 _, DType.Binary _ -> CANONICAL_VARBINVIEW;
            case DType.Decimal _ -> CANONICAL_DECIMAL;
            case DType.Extension _ -> CANONICAL_EXTENSION;
            // Rust's canonical null array, which every write of a null column ends up as
            case DType.Null _ -> CANONICAL_NULL;
            default -> throw new UnsupportedOperationException("no encoder for dtype: " + dtype);
        };
    }
}
