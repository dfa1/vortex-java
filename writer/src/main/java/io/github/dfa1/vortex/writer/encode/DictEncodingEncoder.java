package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.LongIntMap;
import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.io.PTypeIO;
import io.github.dfa1.vortex.core.proto.ProtoDictMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.core.proto.ProtoVarBinMetadata;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Write-only encoder for `vortex.dict`.
public final class DictEncodingEncoder implements EncodingEncoder {

    /// Barred anywhere below a dict's codes, as Rust's pull rules (`ancestor_exclusions` in
    /// `vortex-btrblocks/src/schemes/integer/`) bar them under every dictionary scheme's codes:
    /// `vortex.dict` because a dictionary of codes is just another indirection, `vortex.sequence`
    /// because codes have no monotone structure (issue #410), `fastlanes.for` because codes start
    /// at 0, and `vortex.zigzag` because codes are never negative (#809). `fastlanes.delta` bars
    /// itself only directly on the codes (`DeltaEncodingEncoder`), as Rust 0.97 does.
    private static final Set<EncodingId> CODES_EXCLUDED = Set.of(EncodingId.VORTEX_DICT,
            EncodingId.VORTEX_SEQUENCE, EncodingId.FASTLANES_FOR, EncodingId.VORTEX_ZIGZAG);

    /// Rust's dictionary schemes, one per kind of values, all writing `vortex.dict`. A dictionary's
    /// values bar only their own scheme below them, as Rust bars a scheme anywhere in its own chain
    /// (`is_excluded`'s self-exclusion): an FSST pool below a string dictionary may still
    /// dictionary-encode its integer lengths.
    private static final EncodingId STRING_DICT = EncodingId.parse("vortex.string.dict");
    private static final EncodingId BINARY_DICT = EncodingId.parse("vortex.binary.dict");
    private static final EncodingId INT_DICT = EncodingId.parse("vortex.int.dict");
    private static final EncodingId FLOAT_DICT = EncodingId.parse("vortex.float.dict");
    private static final EncodingId DECIMAL_DICT = EncodingId.parse("vortex.decimal.dict");

    /// A dictionary encoder for every primitive and string dtype.
    public DictEncodingEncoder() {
    }

    /// The exclusion key of Rust's dictionary scheme for values of `dtype`.
    private static EncodingId schemeId(DType dtype) {
        return switch (dtype) {
            case DType.Utf8 _ -> STRING_DICT;
            case DType.Binary _ -> BINARY_DICT;
            case DType.Decimal _ -> DECIMAL_DICT;
            case DType.Primitive p when p.ptype().isFloating() -> FLOAT_DICT;
            default -> INT_DICT;
        };
    }

    /// The schemes a dictionary of `dtype` bars below its values: its own; run-end and RLE, as
    /// Rust's pull rules bar them under every dictionary's values, which are distinct and so have
    /// no runs (#809); and for floats also Rust 0.96's `IntDictScheme` (`builtins/dict/float.rs`),
    /// since the values reach integers through ALP already deduplicated.
    ///
    /// @param dtype the values' dtype
    /// @return the exclusion keys of the values slot
    static Set<EncodingId> valuesExcluded(DType dtype) {
        EncodingId own = schemeId(dtype);
        if (own == FLOAT_DICT) {
            return Set.of(FLOAT_DICT, INT_DICT, EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE);
        }
        return Set.of(own, EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE);
    }

    /// Whether a dictionary of `dtype` is barred: `vortex.dict` itself, or the one Rust scheme for
    /// that kind of values, which a dictionary above it bars.
    ///
    /// @param dtype    the values' dtype
    /// @param excluded the excluded ids of the context
    /// @return `true` when no dictionary may encode the values
    static boolean dictExcluded(DType dtype, Set<EncodingId> excluded) {
        return excluded.contains(EncodingId.VORTEX_DICT) || excluded.contains(schemeId(dtype));
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_DICT;
    }

    @Override
    public boolean accepts(DType dtype) {
        if (dtype instanceof DType.Primitive) {
            return true;
        }
        return dtype instanceof DType.Utf8;
    }

    /// A nullable primitive keeps its validity on the codes, as Rust's dict schemes do; nullable
    /// text makes null one more, invalid, values entry ([#encodeNullableUtf8]).
    @Override
    public boolean acceptsNullable(DType dtype) {
        return accepts(dtype);
    }

    @Override
    public StatsOptions statsOptions() {
        return StatsOptions.defaults().withCountDistinct(true);
    }

    @Override
    public Estimate expectedRatio(DType dtype, ArrayAndStats data, EncodeContext ctx) {
        // Rust 0.95's StringDictScheme estimates with a bounded trial of the complete input
        // (bytes_dictionary_estimate), resolved after every sampled scheme
        if (dtype instanceof DType.Utf8) {
            return new TrialEstimate((compressor, utf8, input, trialCtx, bestRatio, sampled) ->
                    StringDictTrial.estimate(this, compressor, utf8, input, trialCtx, bestRatio, sampled));
        }
        if (!(dtype instanceof DType.Primitive p)) {
            return Estimate.COMPLETE;
        }
        ArrayStats stats = data.stats();
        long n = stats.valueCount();
        if (n == 0) {
            return Estimate.SKIP;
        }
        // Rust's IntDictScheme / FloatDictScheme skip rule. A capped scan already proves
        // distinct > n/2 + 1, so it skips too.
        long distinct = stats.distinctCount();
        if (stats.distinctCapped() || distinct > n / 2) {
            return Estimate.SKIP;
        }
        if (p.ptype().isFloating()) {
            // FloatDictScheme defers to the sample: a raw float dict cost would ignore the
            // cascade ALP gets credit for in its own sampled measure.
            return Estimate.COMPLETE;
        }
        return Estimate.ratio(integerDictRatio(p.ptype().bits(), n, distinct, stats.averageRunLength()));
    }

    /// Rust's `IntDictScheme` estimate (`vortex-compressor/src/builtins/dict/integer.rs`), in
    /// bits: the values at full width, plus codes either bit-packed or, when the array is runny,
    /// run-length encoded at 32 bits of run bookkeeping per run, whichever is smaller.
    static double integerDictRatio(int bitWidth, long n, long distinct, long averageRunLength) {
        long valuesSize = bitWidth * distinct;
        long codesWidth = (long) Long.SIZE - Long.numberOfLeadingZeros(distinct);
        long runs = n / averageRunLength;
        long codesSize = Math.min(codesWidth * n, (codesWidth + 32) * runs);
        long before = n * bitWidth;
        return (double) before / (valuesSize + codesSize);
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        if (dtype instanceof DType.Utf8) {
            return encodeUtf8(data, ctx);
        }
        DictData d = buildDictData(dtype, data, null);
        PType codePType = d.codePType();
        int codeBytes = codePType.byteSize();

        MemorySegment codesBuf = ctx.arena().allocate((long) d.len() * codeBytes);
        for (int i = 0; i < d.len(); i++) {
            writeCodeToSeg(codesBuf, codePType, i, readCodeFromArr(d.codesArr(), codePType, i));
        }

        // Wire shape must match the Rust reference: DictMetadata proto, children [codes, values]
        // (`DictArray::new_unchecked(codes, values)`). This path used to emit a 1-byte metadata
        // holding just the code ptype with children [values, codes]; our own reader still accepts
        // that (DictEncodingDecoder#decodeLegacyJava) but the Rust reader rejected the file with
        // "failed to decode Protobuf message: invalid tag value: 0" — any primitive column where
        // dict won the cascade was unreadable by vortex-jni.
        MemorySegment meta = MemorySegment.ofArray(dictMetadata(d));
        EncodeNode valuesNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 0);
        EncodeNode codesNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 1);
        EncodeNode rootNode = new EncodeNode(
                EncodingId.VORTEX_DICT, meta,
                new EncodeNode[]{codesNode, valuesNode},
                new int[0]);

        MinMax stats = PrimitiveEncodingEncoder.minMaxStats(((DType.Primitive) dtype).ptype(), data);
        return new EncodeResult(rootNode, List.of(EncodedBuffer.of(d.valuesBuf(), ((DType.Primitive) dtype).ptype()), EncodedBuffer.of(codesBuf, codePType)),
                PrimitiveEncodingEncoder.minOf(stats), PrimitiveEncodingEncoder.maxOf(stats));
    }

    @Override
    public CascadeStep encodeCascade(DType dtype, Object data, EncodeContext ctx) {
        if (dtype instanceof DType.Decimal decimal) {
            return DecimalDict.cascade(decimal, data);
        }
        if (dtype instanceof DType.Utf8 && data instanceof NullableData(Object rows, boolean[] rowValidity)) {
            EncodeResult dict = encodeNullableUtf8(dtype, rows, rowValidity, ctx);
            return CascadeStep.terminal(dict).withStats(ZoneMapStats.of(dtype.withNullable(false), data));
        }
        if (dtype instanceof DType.Utf8) {
            return encodeUtf8Cascade(data);
        }
        boolean[] validity = null;
        Object values = data;
        if (data instanceof NullableData(Object values1, boolean[] validity1)) {
            validity = validity1;
            values = values1;
        }
        DictData d = buildDictData(dtype, values, validity);
        PType codePType = d.codePType();

        // Same [codes, values] wire shape as the terminal path above, with both children left open:
        // Rust's dict schemes compress the codes (child 1) and the values (child 0) through the
        // cascade, so a float pool goes through ALP and bit-packing instead of being written raw.
        // The values child bars this dictionary's own scheme, and a float one also the integer
        // dictionary (`valuesExcluded`).
        MemorySegment meta = MemorySegment.ofArray(dictMetadata(d));
        EncodeNode partialRoot = new EncodeNode(
                EncodingId.VORTEX_DICT, meta,
                new EncodeNode[]{null, null},
                new int[0]);

        // Rust's dict schemes keep a nullable array's validity on the codes and give the values an
        // all-valid one (`builtins/dict/integer.rs`), so only the codes carry a bitmap
        DType codesDtype = new DType.Primitive(codePType, validity != null);
        Object codes = validity == null ? d.codesArr() : new NullableData(d.codesArr(), validity);
        MinMax stats = ZoneMapStats.of(dtype.withNullable(false), data);
        return new CascadeStep(partialRoot, List.of(),
                List.of(new ChildSlot(codesDtype, codes, 0, CODES_EXCLUDED),
                        new ChildSlot(dtype, d.valuesArr(), 1, valuesExcluded(dtype))),
                PrimitiveEncodingEncoder.minOf(stats), PrimitiveEncodingEncoder.maxOf(stats), true);
    }

    /// Cascading Utf8 dict: emit the codes leaf but expose the distinct-values pool as an open Utf8
    /// child slot so the cascade competes FSST/VarBin/Zstd on it (#299) instead of hardcoding raw
    /// varbin. The values slot bars a second string dictionary, Rust's self-exclusion of
    /// `StringDictScheme`.
    ///
    /// @param data the column's values, a `String[]` or UTF-8 `byte[][]`
    /// @return a cascade step whose values child (index 1) is left open for compression
    private static CascadeStep encodeUtf8Cascade(Object data) {
        int n = Array.getLength(data);
        Object[] keys = new Object[n];
        for (int i = 0; i < n; i++) {
            keys[i] = textKey(data, i);
        }
        Map<Object, Integer> valueMap = byFrequency(keys);
        int dictSize = valueMap.size();
        PType codePType = codePType(dictSize);

        // Codes as a typed array (U8->byte[], U16->short[], U32->int[]) so the cascade can bitpack
        // them, rather than emitting a raw vortex.primitive leaf that pays the full U8/U16/U32 width
        // per row (#303). The primitive dict path already exposes its codes this way.
        Object codesArr = buildCodesArray(keys, valueMap, codePType);

        byte[] metaBytes = new ProtoDictMetadata(
                dictSize,
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(codePType.ordinal()),
                null,
                null
        ).encode();

        // Child order matches the terminal encodeUtf8: [codes, values]. Both children are left open
        // so the cascade bitpacks the codes and FSST/VarBin-competes the values pool.
        EncodeNode partialRoot = new EncodeNode(
                EncodingId.VORTEX_DICT, MemorySegment.ofArray(metaBytes),
                new EncodeNode[]{null, null},
                new int[0]);

        Object distinct = textPool(valueMap.keySet(), data instanceof byte[][]);

        // UTF-8 byte order like every other string bound (Rust compares bytes), not String's UTF-16 order
        MinMax stats = VarBinEncodingEncoder.textMinMax(DTypes.UTF8, distinct);
        ProtoScalarValue statsMin = stats != null ? stats.min() : null;
        ProtoScalarValue statsMax = stats != null ? stats.max() : null;

        return new CascadeStep(partialRoot, List.of(),
                List.of(new ChildSlot(new DType.Primitive(codePType, false), codesArr, 0, CODES_EXCLUDED),
                        new ChildSlot(DTypes.UTF8, distinct, 1, valuesExcluded(DTypes.UTF8))),
                statsMin, statsMax, true);
    }

    /// Dictionary-encodes a nullable Utf8 column the way Rust's dict builder does: a null row is
    /// one more dictionary entry, marked invalid in the values pool's own validity, so the codes
    /// stay non-nullable and the column needs no row-level bitmap on top.
    ///
    /// The codes are cascaded like any dict's codes, and the pool, nullable, like any nullable text
    /// with Dict excluded, so it is never wrapped in a second dict.
    ///
    /// @param dtype    the column's nullable Utf8 dtype; also the values pool's dtype, as Rust
    ///                 requires
    /// @param rows     the row values, a `String[]` or UTF-8 `byte[][]` (any element at an invalid
    ///                 row is ignored)
    /// @param validity per-row validity
    /// @param ctx      the encode context of the enclosing masked column
    /// @return the encoded dict
    static EncodeResult encodeNullableUtf8(DType dtype, Object rows, boolean[] validity, EncodeContext ctx) {
        int n = validity.length;
        Object[] keys = new Object[n];
        for (int i = 0; i < n; i++) {
            keys[i] = validity[i] ? textKey(rows, i) : null;
        }
        Map<Object, Integer> valueMap = byFrequency(keys);
        int dictSize = valueMap.size();
        PType codePType = codePType(dictSize);
        Object pool = textPool(valueMap.keySet(), rows instanceof byte[][]);
        boolean[] poolValidity = new boolean[dictSize];
        int p = 0;
        for (Object key : valueMap.keySet()) {
            poolValidity[p++] = key != null;
        }

        EncodeContext childCtx = ctx.withDecrementedDepth();
        EncodeResult codes = new CascadingCompressor(List.copyOf(ctx.registry().encoderMap().values()))
                .encode(new DType.Primitive(codePType, false), buildCodesArray(keys, valueMap, codePType),
                        childCtx.withExcluded(CODES_EXCLUDED).withTrace(ctx.trace().child(EncodingId.VORTEX_DICT, 0)));
        EncodeResult values = new CascadingCompressor(List.copyOf(ctx.registry().encoderMap().values()))
                .encode(dtype, poolData(pool, poolValidity), childCtx.withExcluded(valuesExcluded(dtype))
                        .withTrace(ctx.trace().child(EncodingId.VORTEX_DICT, 1)));

        // is_nullable_codes must be explicit: when it is absent Rust takes the codes' nullability
        // from the (nullable) dtype and would read these non-nullable codes as nullable.
        byte[] metaBytes = new ProtoDictMetadata(
                dictSize,
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(codePType.ordinal()),
                false,
                null
        ).encode();
        int codesBufCount = codes.buffers().size();
        List<EncodedBuffer> buffers = new java.util.ArrayList<>(codesBufCount + values.buffers().size());
        buffers.addAll(codes.encodedBuffers());
        buffers.addAll(values.encodedBuffers());
        EncodeNode root = new EncodeNode(EncodingId.VORTEX_DICT, MemorySegment.ofArray(metaBytes),
                new EncodeNode[]{codes.rootNode(), EncodeNode.remapBufferIndices(values.rootNode(), codesBufCount)},
                new int[0]);
        return new EncodeResult(root, buffers, null, null);
    }

    private static Object buildCodesArray(Object[] keys, Map<Object, Integer> valueMap, PType codePType) {
        int[] codes = new int[keys.length];
        for (int i = 0; i < codes.length; i++) {
            codes[i] = valueMap.get(keys[i]);
        }
        return PrimitiveArrays.fromIntsArray(codes, codePType, EncodingId.VORTEX_DICT);
    }

    /// The hash key of a Utf8 row: the string itself, or the row's UTF-8 bytes wrapped so they hash
    /// and compare by content. A `null` row is a `null` key.
    ///
    /// @param data a `String[]` or the column's UTF-8 `byte[][]`
    /// @param i    the row
    /// @return the row's key
    private static Object textKey(Object data, int i) {
        if (data instanceof byte[][] utf8) {
            return utf8[i] == null ? null : ByteBuffer.wrap(utf8[i]);
        }
        return ((String[]) data)[i];
    }

    /// The distinct values in code order, in the shape the rows came in: `String[]`, or `byte[][]`
    /// when `bytes`.
    ///
    /// @param keys  the dictionary keys in first-seen order, from [#textKey(Object, int)]
    /// @param bytes whether the keys wrap UTF-8 bytes
    /// @return the pool, `null` where a key is `null`
    private static Object textPool(Collection<Object> keys, boolean bytes) {
        if (!bytes) {
            return keys.toArray(new String[0]);
        }
        byte[][] pool = new byte[keys.size()][];
        int i = 0;
        for (Object key : keys) {
            if (key != null) {
                pool[i] = ((ByteBuffer) key).array();
            }
            i++;
        }
        return pool;
    }

    /// One pool entry's UTF-8 bytes.
    private static byte[] utf8Of(Object key) {
        if (key instanceof ByteBuffer bytes) {
            return bytes.array();
        }
        return ((String) key).getBytes(StandardCharsets.UTF_8);
    }

    /// Rust 0.96's `dict_encode_by_frequency` (vortex-data/vortex#12165): each distinct key's code,
    /// by descending count, a tie in first-seen order. A `null` key is the null entry and counts
    /// like any other.
    ///
    /// @param keys the rows' keys
    /// @return key to code, in code order
    private static Map<Object, Integer> byFrequency(Object[] keys) {
        Map<Object, int[]> counts = new LinkedHashMap<>();
        for (Object key : keys) {
            counts.computeIfAbsent(key, _ -> new int[1])[0]++;
        }
        List<Map.Entry<Object, int[]>> entries = new ArrayList<>(counts.entrySet());
        // a stable sort keeps first-seen order among equal counts
        entries.sort((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
        Map<Object, Integer> codes = new LinkedHashMap<>();
        for (Map.Entry<Object, int[]> entry : entries) {
            codes.put(entry.getKey(), codes.size());
        }
        return codes;
    }

    private static EncodeResult encodeUtf8(Object data, EncodeContext ctx) {
        int n = Array.getLength(data);
        Object[] keys = new Object[n];
        for (int i = 0; i < n; i++) {
            keys[i] = textKey(data, i);
        }
        Map<Object, Integer> valueMap = byFrequency(keys);

        int dictSize = valueMap.size();
        PType codePType = codePType(dictSize);
        int codeBytes = codePType.byteSize();

        byte[][] dictByteArrays = new byte[dictSize][];
        int j = 0;
        long totalDictBytes = 0;
        for (Object key : valueMap.keySet()) {
            dictByteArrays[j] = utf8Of(key);
            totalDictBytes += dictByteArrays[j].length;
            j++;
        }

        Arena arena = ctx.arena();
        MemorySegment dictBytesBuf = arena.allocate(totalDictBytes > 0 ? totalDictBytes : 1);
        MemorySegment dictOffsetsBuf = arena.allocate((long) (dictSize + 1) * Long.BYTES, Long.BYTES);

        long pos = 0;
        dictOffsetsBuf.setAtIndex(VortexFormat.LE_LONG, 0, 0L);
        for (int i = 0; i < dictSize; i++) {
            MemorySegment.copy(MemorySegment.ofArray(dictByteArrays[i]), 0, dictBytesBuf, pos, dictByteArrays[i].length);
            pos += dictByteArrays[i].length;
            dictOffsetsBuf.setAtIndex(VortexFormat.LE_LONG, (long) i + 1, pos);
        }

        MemorySegment codesBuf = arena.allocate((long) n * codeBytes);
        for (int i = 0; i < n; i++) {
            writeCodeToSeg(codesBuf, codePType, i, valueMap.get(keys[i]));
        }

        byte[] metaBytes = new ProtoDictMetadata(
                dictSize,
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(codePType.ordinal()),
                null,
                null
        ).encode();

        byte[] varBinMetaBytes = new ProtoVarBinMetadata(
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(PType.I64.ordinal())
        ).encode();

        EncodeNode offsetsNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 1);
        EncodeNode valuesNode = new EncodeNode(EncodingId.VORTEX_VARBIN,
                MemorySegment.ofArray(varBinMetaBytes),
                new EncodeNode[]{offsetsNode},
                new int[]{0});
        EncodeNode codesNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 2);
        EncodeNode root = new EncodeNode(
                EncodingId.VORTEX_DICT, MemorySegment.ofArray(metaBytes),
                new EncodeNode[]{codesNode, valuesNode},
                new int[0]);

        // UTF-8 byte order like every other string bound (Rust compares bytes), not String's UTF-16 order
        MinMax stats = VarBinEncodingEncoder.textMinMax(DTypes.UTF8, textPool(valueMap.keySet(), data instanceof byte[][]));
        ProtoScalarValue statsMin = stats != null ? stats.min() : null;
        ProtoScalarValue statsMax = stats != null ? stats.max() : null;
        return new EncodeResult(root, List.of(EncodedBuffer.bytes(dictBytesBuf), EncodedBuffer.of(dictOffsetsBuf, PType.I64),
                EncodedBuffer.of(codesBuf, codePType)), statsMin, statsMax);
    }

    /// A null row is not a dictionary entry: its code is that of the value in its slot when that
    /// value is in the dictionary, else 0, as Rust's `DictEncoder::encode` looks it up
    /// (`unwrap_or_default`). Its validity keeps the code from being read.
    private static DictData buildDictData(DType dtype, Object data, boolean[] validity) {
        PType ptype = ((DType.Primitive) dtype).ptype();
        int len = Array.getLength(data);

        // Dedup on raw value bits rather than boxed keys. This probed a
        // LinkedHashMap<Object, Integer>, boxing a value per ROW just to look it up - the same
        // cost already removed from DictColumnState#ingestDictChunk. Keys are compared as longs
        // and nothing is boxed: `firstSeenRaw` records each distinct value in first-seen order
        // for the pool, so the map is gone entirely.
        //
        // Float keying stays exactly what a boxed Float/Double map gave: dedup on
        // `floatToIntBits`/`doubleToLongBits` (canonical, so every NaN payload collapses to one
        // entry and -0.0 stays distinct from 0.0, matching Float.equals/Double.equals), while the
        // pool keeps the RAW bits of the first occurrence so the emitted value is unchanged.
        LongIntMap index = new LongIntMap(64);
        int[] codes = new int[len];
        long[] firstSeenRaw = new long[16];
        int dictSize = 0;
        for (int i = 0; i < len; i++) {
            if (validity != null && !validity[i]) {
                continue;
            }
            long raw = rawBits(data, ptype, i);
            int code = index.get(canonicalBits(raw, ptype));
            if (code < 0) {
                code = dictSize;
                index.put(canonicalBits(raw, ptype), code);
                if (dictSize == firstSeenRaw.length) {
                    firstSeenRaw = java.util.Arrays.copyOf(firstSeenRaw, dictSize * 2);
                }
                firstSeenRaw[dictSize] = raw;
                dictSize++;
            }
            codes[i] = code;
        }

        // The codes so far are first-seen; Rust's are the order of its distinct-values map
        int[] rank = DictValueOrder.ranks(ptype, firstSeenRaw, dictSize, codes, validity);
        long[] rustRaw = new long[dictSize];
        for (int c = 0; c < dictSize; c++) {
            rustRaw[rank[c]] = firstSeenRaw[c];
        }
        for (int i = 0; i < len; i++) {
            if (validity == null || validity[i]) {
                codes[i] = rank[codes[i]];
            } else {
                int code = index.get(canonicalBits(rawBits(data, ptype, i), ptype));
                codes[i] = code < 0 ? 0 : rank[code];
            }
        }
        PType codePType = codePType(dictSize);

        Object uniqueArray = buildUniqueArray(ptype, rustRaw, dictSize);
        MemorySegment valuesBuf = PTypeIO.copyArray(ptype, uniqueArray, dictSize);

        Object codesArr = PrimitiveArrays.fromIntsArray(codes, codePType, EncodingId.VORTEX_DICT);
        return new DictData(valuesBuf, uniqueArray, codesArr, codePType, len, dictSize, validity != null);
    }

    private static PType codePType(int dictSize) {
        if (dictSize <= 256) {
            return PType.U8;
        }
        if (dictSize <= 65536) {
            return PType.U16;
        }
        return PType.U32;
    }

    /// Builds the dictionary pool from the distinct values' raw bit patterns, in order.
    ///
    /// @param ptype    the column's primitive type
    /// @param raw      the distinct values' raw bits, indexed by code
    /// @param dictSize number of distinct values
    /// @return a typed primitive array of the distinct values in code order
    private static Object buildUniqueArray(PType ptype, long[] raw, int dictSize) {
        return PrimitiveArrays.fromBitsArray(java.util.Arrays.copyOf(raw, dictSize), ptype, EncodingId.VORTEX_DICT);
    }

    /// Raw bits of element `i`, with no boxing. Floats keep their exact payload here; see
    /// [#canonicalBits] for the form used to compare them.
    ///
    /// @param data  the column's typed primitive array
    /// @param ptype the column's primitive type
    /// @param i     element index
    /// @return the element's raw bit pattern
    private static long rawBits(Object data, PType ptype, int i) {
        return switch (ptype) {
            case I8, U8 -> ((byte[]) data)[i];
            case I16, U16, F16 -> ((short[]) data)[i];
            case I32, U32 -> ((int[]) data)[i];
            case I64, U64 -> ((long[]) data)[i];
            case F32 -> Float.floatToRawIntBits(((float[]) data)[i]) & 0xFFFFFFFFL;
            case F64 -> Double.doubleToRawLongBits(((double[]) data)[i]);
        };
    }

    /// The comparison form of [#rawBits]: identical for integers, and for floats the canonical
    /// bits, so two values dedup exactly when the boxed keys this replaced were `equals`.
    ///
    /// @param raw   a raw bit pattern from [#rawBits]
    /// @param ptype the column's primitive type
    /// @return the bits to compare and hash on
    private static long canonicalBits(long raw, PType ptype) {
        return switch (ptype) {
            case F32 -> Float.floatToIntBits(Float.intBitsToFloat((int) raw)) & 0xFFFFFFFFL;
            case F64 -> Double.doubleToLongBits(Double.longBitsToDouble(raw));
            default -> raw;
        };
    }


    private static void writeCodeToSeg(MemorySegment seg, PType codePType, int idx, int code) {
        switch (codePType) {
            case U8 -> seg.set(ValueLayout.JAVA_BYTE, idx, (byte) code);
            case U16 -> seg.set(VortexFormat.LE_SHORT, (long) idx * 2, (short) code);
            case U32 -> seg.set(VortexFormat.LE_INT, (long) idx * 4, code);
            default -> throw new VortexException(EncodingId.VORTEX_DICT, "unexpected code type: " + codePType);
        }
    }

    private static int readCodeFromArr(Object arr, PType codePType, int i) {
        return switch (codePType) {
            case U8 -> Byte.toUnsignedInt(((byte[]) arr)[i]);
            case U16 -> Short.toUnsignedInt(((short[]) arr)[i]);
            default -> ((int[]) arr)[i];
        };
    }

    /// The `vortex.encodings.DictMetadata` protobuf for a primitive dictionary, matching what the
    /// Rust reader expects and what the Utf8 path already emitted.
    private static byte[] dictMetadata(DictData d) {
        return new ProtoDictMetadata(
                d.dictSize(),
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(d.codePType().ordinal()),
                d.nullableCodes() ? Boolean.TRUE : null,
                null
        ).encode();
    }

    private record DictData(MemorySegment valuesBuf, Object valuesArr, Object codesArr, PType codePType, int len,
                            int dictSize, boolean nullableCodes) {
    }

    /// Rust 0.95's `DecimalDictScheme` estimate: [#integerDictRatio] over the valid values at
    /// their stored width, skipped when none is valid or more than half are distinct.
    ///
    /// @param dtype the decimal dtype
    /// @param data  the decimals, `BigDecimal[]` or a [NullableData] of them
    /// @return the estimated ratio, or [Estimate#SKIP]
    static Estimate decimalRatio(DType.Decimal dtype, Object data) {
        return DecimalDict.ratio(dtype, data);
    }

    /// Rust 0.95's decimal dictionary (`builtins/dict/decimal.rs` over `dict_encode`'s decimal
    /// builder).
    private static final class DecimalDict {

        private DecimalDict() {
        }

        /// Rust's decimal stats count the distinct valid values and the runs of equal valid values,
        /// as the integer stats do.
        static Estimate ratio(DType.Decimal dtype, Object data) {
            Rows rows = Rows.of(data);
            Set<BigInteger> distinct = new HashSet<>();
            long valid = 0;
            long runs = 0;
            BigInteger previous = null;
            for (int i = 0; i < rows.values().length; i++) {
                if (!rows.valid(i)) {
                    continue;
                }
                BigInteger value = rows.values()[i].unscaledValue();
                distinct.add(value);
                if (!value.equals(previous)) {
                    runs++;
                }
                previous = value;
                valid++;
            }
            if (valid == 0 || distinct.size() > valid / 2) {
                return Estimate.SKIP;
            }
            return Estimate.ratio(integerDictRatio(dtype.byteWidth() * 8, valid, distinct.size(), valid / runs));
        }

        /// Rust 0.96's `dictionary_encode` (vortex-data/vortex#12044): the distinct valid values
        /// by descending count, a tie by ascending value, all valid; the codes narrowed to the
        /// dictionary and carrying the validity. A null row's code is that of the zero its slot
        /// holds when zero is in the dictionary, else 0 (`unwrap_or_default`).
        static CascadeStep cascade(DType.Decimal dtype, Object data) {
            Rows rows = Rows.of(data);
            BigDecimal[] values = rows.values();
            Map<BigInteger, int[]> counts = new HashMap<>();
            Map<BigInteger, BigDecimal> byUnscaled = new HashMap<>();
            for (int i = 0; i < values.length; i++) {
                if (rows.valid(i)) {
                    BigInteger unscaled = values[i].unscaledValue();
                    counts.computeIfAbsent(unscaled, _ -> new int[1])[0]++;
                    byUnscaled.putIfAbsent(unscaled, values[i]);
                }
            }
            if (counts.isEmpty()) {
                return CascadeStep.notApplicable();
            }
            List<BigInteger> order = new ArrayList<>(counts.keySet());
            order.sort((a, b) -> {
                int byCount = Integer.compare(counts.get(b)[0], counts.get(a)[0]);
                return byCount != 0 ? byCount : a.compareTo(b);
            });
            Map<BigInteger, Integer> codeOf = new HashMap<>();
            BigDecimal[] dict = new BigDecimal[order.size()];
            for (int c = 0; c < dict.length; c++) {
                codeOf.put(order.get(c), c);
                dict[c] = byUnscaled.get(order.get(c));
            }
            int nullRowCode = codeOf.getOrDefault(BigInteger.ZERO, 0);
            int[] codes = new int[values.length];
            for (int i = 0; i < values.length; i++) {
                codes[i] = rows.valid(i) ? codeOf.get(values[i].unscaledValue()) : nullRowCode;
            }
            boolean nullable = rows.validity() != null;
            PType codePType = PType.narrowestUnsigned(dict.length - 1L);
            byte[] meta = new ProtoDictMetadata(dict.length,
                    io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(codePType.ordinal()),
                    nullable ? Boolean.TRUE : null, null).encode();
            EncodeNode partialRoot = new EncodeNode(EncodingId.VORTEX_DICT, MemorySegment.ofArray(meta),
                    new EncodeNode[]{null, null}, new int[0]);
            MinMax stats = ZoneMapStats.ofDecimal(dtype, dict);
            Object codesArr = PrimitiveArrays.fromIntsArray(codes, codePType, EncodingId.VORTEX_DICT);
            Object codesData = nullable ? new NullableData(codesArr, rows.validity()) : codesArr;
            return new CascadeStep(partialRoot, List.of(),
                    List.of(new ChildSlot(new DType.Primitive(codePType, nullable), codesData, 0, CODES_EXCLUDED),
                            new ChildSlot(dtype, dict, 1, valuesExcluded(dtype))),
                    PrimitiveEncodingEncoder.minOf(stats), PrimitiveEncodingEncoder.maxOf(stats), true);
        }

        /// The decimals and their validity, `null` when every row is valid.
        @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
        private record Rows(BigDecimal[] values, boolean[] validity) {

            static Rows of(Object data) {
                if (data instanceof NullableData(Object values, boolean[] validity)) {
                    return new Rows((BigDecimal[]) values, validity);
                }
                return new Rows((BigDecimal[]) data, null);
            }

            boolean valid(int i) {
                return validity == null || validity[i];
            }
        }
    }

    /// The values pool: with a null entry the pool carries its validity; without one it is plain,
    /// as Rust's dict builder resolves an all-true validity to `Validity::AllValid` (#856).
    private static Object poolData(Object pool, boolean[] poolValidity) {
        for (boolean valid : poolValidity) {
            if (!valid) {
                return new NullableData(pool, poolValidity);
            }
        }
        return pool;
    }
}
