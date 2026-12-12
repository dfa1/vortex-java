package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.compute.Utf8Order;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.simd.SimdOperationsSupport;
import io.github.dfa1.vortex.writer.encode.ComparableValues;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.RowCount;
import io.github.dfa1.vortex.writer.encode.StructData;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/// Per-column `vortex.zoned` statistics, one zone per [#ZONE_LEN] rows of the column regardless of
/// how the rows arrive in `writeChunk` batches — Rust's `ZonedStrategy` over its 8192-row
/// repartition. A batch's last partial zone is carried over and completed by the next batch.
///
/// The aggregate set per dtype is Rust 0.86.1's `default_zoned_aggregate_fns`, as recorded by
/// vortex-jni: `bounded_max`/`bounded_min` (64 bytes) for Utf8/Binary; `max`/`min` (skipping NaN)
/// plus `nan_count` for floats; `max`/`min` for the other orderable types; `null_count` always.
final class ZoneAccumulator {

    /// Rust's `ZonedLayoutOptions::default().block_size`.
    static final int ZONE_LEN = 8192;

    /// Rust's `default_bounded_stat_max_bytes()`.
    static final int BOUNDED_MAX_BYTES = 64;

    /// How a column's values are compared, by its storage dtype. `FIXED_BYTES` is a fixed-size list
    /// of non-null `u8` (a uuid's storage), which Rust's min/max compares byte by byte.
    enum Kind { INT, F16, FLOAT, BOOL, DECIMAL, UTF8, BINARY, FIXED_BYTES, NULL_COUNT_ONLY }

    /// A slice's extremes over its valid values (floats skipping NaN), as [#extremes] finds them.
    ///
    /// @param min   the smallest value: a `Long` (integer bits), `Double` (F16 and floats),
    ///              `Boolean`, `BigDecimal` or `byte[]` (UTF-8 or binary, untruncated); `null`
    ///              when no value is valid
    /// @param max   the largest value, likewise
    /// @param nulls the number of null rows
    /// @param nans  the number of NaN values
    record Extremes(Object min, Object max, long nulls, long nans) {
    }

    private final DType dtype;
    private final Kind kind;
    private final PType ptype;
    private final int fixedSize;
    // A partial zone (< ZONE_LEN rows) left over from the previous batch, or null.
    private Object carry;
    private final List<Object> mins = new ArrayList<>();
    private final List<Object> maxs = new ArrayList<>();
    private final List<Boolean> maxUnknown = new ArrayList<>();
    private final List<Long> nullCounts = new ArrayList<>();
    private final List<Long> nanCounts = new ArrayList<>();
    // whether a zone's legacy min or max was cut to its 64-byte bound
    private final List<Boolean> minTruncated = new ArrayList<>();
    private final List<Boolean> maxTruncated = new ArrayList<>();

    ZoneAccumulator(DType dtype) {
        this.dtype = dtype;
        DType storage = dtype instanceof DType.Extension ext ? ext.storageDType() : dtype;
        this.ptype = storage instanceof DType.Primitive p ? p.ptype() : null;
        this.fixedSize = storage instanceof DType.FixedSizeList f ? f.fixedSize() : 0;
        this.kind = kindOf(storage);
    }

    /// The [Kind] of a column whose storage dtype is `storage`.
    static Kind kindOf(DType storage) {
        return switch (storage) {
            case DType.Primitive p when p.ptype() == PType.F16 -> Kind.F16;
            case DType.Primitive p when p.ptype().isFloating() -> Kind.FLOAT;
            case DType.Primitive _ -> Kind.INT;
            case DType.Bool _ -> Kind.BOOL;
            case DType.Decimal _ -> Kind.DECIMAL;
            case DType.Utf8 _ -> Kind.UTF8;
            case DType.Binary _ -> Kind.BINARY;
            case DType.FixedSizeList(DType.Primitive(PType elementType, boolean nullable), int _, boolean _)
                    when elementType == PType.U8 && !nullable -> Kind.FIXED_BYTES;
            default -> Kind.NULL_COUNT_ONLY;
        };
    }

    /// Adds one batch of the column, as handed to the column's encoder.
    ///
    /// @param batch the batch's values, [NullableData]-wrapped when the column is nullable
    /// @param rows the batch's row count
    void add(Object batch, long rows) {
        // Only validity matters for a null-count-only column, whose carriers (lists, structs, …)
        // are not plain arrays: reduce it to a validity-only array so slicing stays uniform.
        Object data = prepared(kind, batch, (int) rows);
        Object values = data instanceof NullableData nd ? nd.values() : data;
        boolean[] validity = data instanceof NullableData nd ? nd.validity() : null;
        int n = (int) rows;
        int off = 0;
        if (carry != null) {
            // Complete the carried-over zone with this batch's head, then continue in place.
            int carried = RowCount.of(carry);
            int take = Math.min(ZONE_LEN - carried, n);
            Object joined = concat(carry, slice(values, validity, 0, take));
            off = take;
            carry = null;
            if (carried + take == ZONE_LEN) {
                zone(joined, 0, ZONE_LEN);
            } else {
                carry = joined;
                return;
            }
        }
        while (n - off >= ZONE_LEN) {
            zone(data, off, ZONE_LEN);
            off += ZONE_LEN;
        }
        if (off < n) {
            carry = slice(values, validity, off, n - off);
        }
    }

    /// Closes the final partial zone, if any.
    void finish() {
        if (carry != null) {
            zone(carry, 0, RowCount.of(carry));
            carry = null;
        }
    }

    int zoneCount() {
        return nullCounts.size();
    }

    // ── table ──────────────────────────────────────────────────────────────

    /// The ordered aggregate ids this column records, as written in the layout metadata.
    List<String> aggregateIds() {
        return switch (kind) {
            case UTF8, BINARY -> List.of("vortex.bounded_max", "vortex.bounded_min", "vortex.null_count");
            case F16, FLOAT -> List.of("vortex.max", "vortex.min", "vortex.nan_count", "vortex.null_count");
            case INT, BOOL, DECIMAL, FIXED_BYTES -> List.of("vortex.max", "vortex.min", "vortex.null_count");
            case NULL_COUNT_ONLY -> List.of("vortex.null_count");
        };
    }

    /// `vortex.zoned` layout metadata: version byte `1`, then the protobuf
    /// `ZonedMetadataProto { uint32 zone_len = 1; repeated AggregateFn aggregate_specs = 2; }`
    /// with `vortex.expr.AggregateFn { string id = 1; optional bytes metadata = 2; }` — byte-for-byte
    /// what vortex-jni writes. Rust 0.95's `serialize_proto` always sets the options, so an aggregate
    /// without any (`vortex.null_count`, `vortex.nan_count`) still carries the empty field `12 00`.
    byte[] metadata() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(1);
        out.write(0x08);
        writeVarint(out, ZONE_LEN);
        for (String id : aggregateIds()) {
            byte[] idBytes = id.getBytes(StandardCharsets.UTF_8);
            byte[] options = options(id);
            ByteArrayOutputStream spec = new ByteArrayOutputStream();
            spec.write(0x0a);
            writeVarint(spec, idBytes.length);
            spec.writeBytes(idBytes);
            spec.write(0x12);
            writeVarint(spec, options.length);
            spec.writeBytes(options);
            out.write(0x12);
            writeVarint(out, spec.size());
            out.writeBytes(spec.toByteArray());
        }
        return out.toByteArray();
    }

    private static byte[] options(String id) {
        return switch (id) {
            // NumericalAggregateOpts { skip_nans: true }
            case "vortex.max", "vortex.min" -> new byte[]{0x08, 0x01};
            // BoundedMaxOptions/BoundedMinOptions: max_bytes as u64 LE
            case "vortex.bounded_max", "vortex.bounded_min" -> new byte[]{BOUNDED_MAX_BYTES, 0, 0, 0, 0, 0, 0, 0};
            default -> new byte[0];
        };
    }

    /// The stats-table struct dtype: one nullable field per aggregate, in [#aggregateIds()] order,
    /// each holding that aggregate's Rust partial-state dtype.
    DType.Struct tableDtype() {
        DType value = dtype.withNullable(true);
        List<ColumnName> names = new ArrayList<>();
        List<DType> types = new ArrayList<>();
        for (String id : aggregateIds()) {
            names.add(ColumnName.of(id.substring("vortex.".length())));
            types.add(switch (id) {
                case "vortex.bounded_max" -> new DType.Struct(
                        List.of(ColumnName.of("bound"), ColumnName.of("unknown")),
                        List.of(value, DTypes.BOOL), true);
                case "vortex.max", "vortex.min", "vortex.bounded_min" -> value;
                default -> new DType.Primitive(PType.U64, true);
            });
        }
        return new DType.Struct(List.copyOf(names), List.copyOf(types), false);
    }

    /// The stats-table data, aligned with [#tableDtype()].
    StructData tableData() {
        int zones = zoneCount();
        List<Object> fields = new ArrayList<>();
        for (String id : aggregateIds()) {
            fields.add(switch (id) {
                case "vortex.max" -> valueColumn(maxs);
                case "vortex.min", "vortex.bounded_min" -> valueColumn(mins);
                case "vortex.bounded_max" -> boundedMaxColumn(zones);
                case "vortex.nan_count" -> counts(nanCounts);
                default -> counts(nullCounts);
            });
        }
        return new StructData(fields);
    }

    private static long[] counts(List<Long> counts) {
        return counts.stream().mapToLong(Long::longValue).toArray();
    }

    private Object boundedMaxColumn(int zones) {
        // The state struct is null for a zone with no non-null value; otherwise `unknown` says
        // whether any bound fit, and `bound` holds it when one did.
        boolean[] stateValid = new boolean[zones];
        boolean[] unknown = new boolean[zones];
        List<Object> bounds = new ArrayList<>(zones);
        for (int i = 0; i < zones; i++) {
            boolean hasValue = maxs.get(i) != null || maxUnknown.get(i);
            stateValid[i] = hasValue;
            unknown[i] = maxUnknown.get(i);
            bounds.add(maxs.get(i));
        }
        return withValidity(new StructData(List.of(valueColumn(bounds), unknown)), stateValid);
    }

    /// `values` with its validity, or on its own when every row is valid: Rust builds each stats-table
    /// column with a builder whose validity stays `AllValid` unless a null is appended, so a column
    /// without nulls carries no validity child and is not masked.
    private static Object withValidity(Object values, boolean[] valid) {
        for (boolean v : valid) {
            if (!v) {
                return new NullableData(values, valid);
            }
        }
        return values;
    }

    /// A per-zone value column in the column's own carrier, `null` entries invalid.
    private Object valueColumn(List<Object> perZone) {
        int zones = perZone.size();
        boolean[] valid = new boolean[zones];
        for (int i = 0; i < zones; i++) {
            valid[i] = perZone.get(i) != null;
        }
        Object values = switch (kind) {
            case INT, F16 -> {
                long[] longs = new long[zones];
                for (int i = 0; i < zones; i++) {
                    longs[i] = valid[i] ? (Long) perZone.get(i) : 0L;
                }
                yield PrimitiveArrays.fromBitsArray(longs, ptype, EncodingId.VORTEX_PRIMITIVE);
            }
            case FLOAT -> {
                if (ptype == PType.F32) {
                    float[] a = new float[zones];
                    for (int i = 0; i < zones; i++) {
                        a[i] = valid[i] ? ((Double) perZone.get(i)).floatValue() : 0f;
                    }
                    yield a;
                }
                double[] a = new double[zones];
                for (int i = 0; i < zones; i++) {
                    a[i] = valid[i] ? (Double) perZone.get(i) : 0.0;
                }
                yield a;
            }
            case BOOL -> {
                boolean[] a = new boolean[zones];
                for (int i = 0; i < zones; i++) {
                    a[i] = valid[i] && (Boolean) perZone.get(i);
                }
                yield a;
            }
            case DECIMAL -> perZone.toArray(new BigDecimal[0]);
            case UTF8 -> {
                String[] a = new String[zones];
                for (int i = 0; i < zones; i++) {
                    a[i] = valid[i] ? new String((byte[]) perZone.get(i), StandardCharsets.UTF_8) : null;
                }
                yield a;
            }
            case BINARY -> perZone.toArray(new byte[0][]);
            case FIXED_BYTES -> {
                byte[] flat = new byte[zones * fixedSize];
                for (int i = 0; i < zones; i++) {
                    if (valid[i]) {
                        System.arraycopy((byte[]) perZone.get(i), 0, flat, i * fixedSize, fixedSize);
                    }
                }
                yield new FixedSizeListData(flat, zones);
            }
            case NULL_COUNT_ONLY -> throw new IllegalStateException("no value column for " + dtype);
        };
        return withValidity(values, valid);
    }

    // ── legacy vortex.stats table ──────────────────────────────────────────

    /// Rust's `Stat` ordinals, the legacy table's bit positions and field order.
    private static final int STAT_MAX = 3;
    private static final int STAT_MIN = 4;
    private static final int STAT_NULL_COUNT = 6;
    private static final int STAT_NAN_COUNT = 8;

    /// The legacy table's stats, in `Stat` order: Rust 0.96's `LegacyStatsAccumulator` records max,
    /// min, null count and, for floats, NaN count over the same zones as `vortex.zoned`, and drops a
    /// stat that is null in every zone (`as_array`).
    private List<Integer> legacyStats() {
        List<Integer> stats = new ArrayList<>();
        if (kind != Kind.NULL_COUNT_ONLY && maxs.stream().anyMatch(Objects::nonNull)) {
            stats.add(STAT_MAX);
        }
        if (kind != Kind.NULL_COUNT_ONLY && mins.stream().anyMatch(Objects::nonNull)) {
            stats.add(STAT_MIN);
        }
        stats.add(STAT_NULL_COUNT);
        // Rust's NanCount has a dtype for a float primitive only, not an extension over one
        if (dtype instanceof DType.Primitive p && p.ptype().isFloating()) {
            stats.add(STAT_NAN_COUNT);
        }
        return stats;
    }

    /// `vortex.stats` layout metadata as Rust 0.96 writes it: the zone length as a `u32` LE, then a
    /// two-byte bitset of the recorded stats.
    byte[] legacyMetadata() {
        int bits = 0;
        for (int stat : legacyStats()) {
            bits |= 1 << stat;
        }
        return ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(ZONE_LEN).putShort((short) bits).array();
    }

    /// The legacy stats-table dtype: each of [#legacyStats()]'s fields, a min or max followed by its
    /// non-nullable `_is_truncated` flag; the counts are nullable `u64`.
    DType.Struct legacyTableDtype() {
        List<ColumnName> names = new ArrayList<>();
        List<DType> types = new ArrayList<>();
        DType value = dtype.withNullable(true);
        for (int stat : legacyStats()) {
            switch (stat) {
                case STAT_MAX -> {
                    names.add(ColumnName.of("max"));
                    types.add(value);
                    names.add(ColumnName.of("max_is_truncated"));
                    types.add(DTypes.BOOL);
                }
                case STAT_MIN -> {
                    names.add(ColumnName.of("min"));
                    types.add(value);
                    names.add(ColumnName.of("min_is_truncated"));
                    types.add(DTypes.BOOL);
                }
                case STAT_NULL_COUNT -> {
                    names.add(ColumnName.of("null_count"));
                    types.add(new DType.Primitive(PType.U64, true));
                }
                default -> {
                    names.add(ColumnName.of("nan_count"));
                    types.add(new DType.Primitive(PType.U64, true));
                }
            }
        }
        return new DType.Struct(List.copyOf(names), List.copyOf(types), false);
    }

    /// The legacy stats-table data, aligned with [#legacyTableDtype()]. A value missing for a zone
    /// (all null, or a string max with no 64-byte bound) is null, its flag `false`.
    StructData legacyTableData() {
        List<Object> fields = new ArrayList<>();
        for (int stat : legacyStats()) {
            switch (stat) {
                case STAT_MAX -> {
                    fields.add(valueColumn(maxs));
                    fields.add(flags(maxTruncated));
                }
                case STAT_MIN -> {
                    fields.add(valueColumn(mins));
                    fields.add(flags(minTruncated));
                }
                case STAT_NULL_COUNT -> fields.add(counts(nullCounts));
                default -> fields.add(counts(nanCounts));
            }
        }
        return new StructData(fields);
    }

    private static boolean[] flags(List<Boolean> values) {
        boolean[] out = new boolean[values.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = values.get(i);
        }
        return out;
    }

    // ── per-zone stats ─────────────────────────────────────────────────────

    /// Records the zone of `len` rows starting at `off` in `data`.
    private void zone(Object data, int off, int len) {
        Extremes extremes = extremes(kind, ptype, data, off, len);
        Object min = extremes.min();
        Object max = extremes.max();
        boolean unknown = false;
        boolean loCut = false;
        boolean hiCut = false;
        if (min != null && kind == Kind.F16) {
            // The F16 table column is stored as raw half-float bits like the data.
            min = (long) Float.floatToFloat16(((Double) min).floatValue());
            max = (long) Float.floatToFloat16(((Double) max).floatValue());
        } else if (min != null && (kind == Kind.UTF8 || kind == Kind.BINARY)) {
            byte[] lo = (byte[]) min;
            byte[] hi = (byte[]) max;
            min = kind == Kind.UTF8 ? utf8LowerBound(lo) : Arrays.copyOf(lo, Math.min(lo.length, BOUNDED_MAX_BYTES));
            max = kind == Kind.UTF8 ? utf8UpperBound(hi) : binaryUpperBound(hi);
            unknown = max == null;
            loCut = ((byte[]) min).length < lo.length;
            hiCut = max != null && !Arrays.equals((byte[]) max, hi);
        }
        mins.add(min);
        maxs.add(max);
        maxUnknown.add(unknown);
        minTruncated.add(loCut);
        maxTruncated.add(hiCut);
        nullCounts.add(extremes.nulls());
        nanCounts.add(extremes.nans());
    }

    /// The extremes and counts of the `len` rows starting at `off` in `data`, a carrier of `kind`.
    static Extremes extremes(Kind kind, PType ptype, Object data, int off, int len) {
        Object values = data instanceof NullableData nd ? nd.values() : data;
        boolean[] validity = data instanceof NullableData nd ? nd.validity() : null;
        long nulls = 0;
        long nans = 0;
        Object min = null;
        Object max = null;
        // INT, FLOAT and BOOL track their bounds as primitives and box once per zone: boxing on every
        // new bound allocated a Long per row of an ascending column such as a row id.
        switch (kind) {
            case INT -> {
                IntExtremes e = intExtremes(ptype, values, validity, off, len);
                nulls = e.nulls();
                if (e.valid() > 0) {
                    min = e.lo();
                    max = e.hi();
                }
            }
            case F16, FLOAT -> {
                FloatExtremes e = floatExtremes(values, validity, off, len);
                nulls = e.nulls();
                nans = e.nans();
                if (e.valid() > e.nans()) {
                    min = e.lo();
                    max = e.hi();
                }
            }
            case BOOL -> {
                boolean[] a = (boolean[]) values;
                boolean seen = false;
                boolean lo = true;
                boolean hi = false;
                for (int i = 0; i < len; i++) {
                    if (validity != null && !validity[off + i]) {
                        nulls++;
                        continue;
                    }
                    lo &= a[off + i];
                    hi |= a[off + i];
                    seen = true;
                }
                if (seen) {
                    min = lo;
                    max = hi;
                }
            }
            case DECIMAL -> {
                BigDecimal[] a = (BigDecimal[]) values;
                for (int i = 0; i < len; i++) {
                    BigDecimal v = a[off + i];
                    if (v == null || (validity != null && !validity[off + i])) {
                        nulls++;
                        continue;
                    }
                    if (min == null || v.compareTo((BigDecimal) min) < 0) {
                        min = v;
                    }
                    if (max == null || v.compareTo((BigDecimal) max) > 0) {
                        max = v;
                    }
                }
            }
            case FIXED_BYTES -> {
                // the rows compared in place over the flat bytes; only the two winners are copied
                byte[] flat = flatBytes((FixedSizeListData) values);
                int size = rowSize((FixedSizeListData) values);
                int lo = -1;
                int hi = -1;
                for (int i = 0; i < len; i++) {
                    if (validity != null && !validity[off + i]) {
                        nulls++;
                        continue;
                    }
                    int at = (off + i) * size;
                    if (lo < 0 || Arrays.compareUnsigned(flat, at, at + size, flat, lo, lo + size) < 0) {
                        lo = at;
                    }
                    if (hi < 0 || Arrays.compareUnsigned(flat, at, at + size, flat, hi, hi + size) > 0) {
                        hi = at;
                    }
                }
                if (lo >= 0) {
                    min = Arrays.copyOfRange(flat, lo, lo + size);
                    max = Arrays.copyOfRange(flat, hi, hi + size);
                }
            }
            case UTF8, BINARY -> {
                byte[] lo = null;
                byte[] hi = null;
                if (values instanceof String[] strings) {
                    // Compare as UTF-8 order without encoding every value (Rust orders by bytes, not
                    // UTF-16); only the two winners are encoded.
                    String loString = null;
                    String hiString = null;
                    for (int i = 0; i < len; i++) {
                        String v = strings[off + i];
                        if (v == null || (validity != null && !validity[off + i])) {
                            nulls++;
                            continue;
                        }
                        if (loString == null || Utf8Order.compare(v, loString) < 0) {
                            loString = v;
                        }
                        if (hiString == null || Utf8Order.compare(v, hiString) > 0) {
                            hiString = v;
                        }
                    }
                    if (loString != null) {
                        lo = loString.getBytes(StandardCharsets.UTF_8);
                        hi = hiString.getBytes(StandardCharsets.UTF_8);
                    }
                } else {
                    byte[][] binaries = (byte[][]) values;
                    for (int i = 0; i < len; i++) {
                        byte[] v = binaries[off + i];
                        if (v == null || (validity != null && !validity[off + i])) {
                            nulls++;
                            continue;
                        }
                        if (lo == null || Arrays.compareUnsigned(v, lo) < 0) {
                            lo = v;
                        }
                        if (hi == null || Arrays.compareUnsigned(v, hi) > 0) {
                            hi = v;
                        }
                    }
                }
                min = lo;
                max = hi;
            }
            case NULL_COUNT_ONLY -> {
                if (validity != null) {
                    for (int i = 0; i < len; i++) {
                        if (!validity[off + i]) {
                            nulls++;
                        }
                    }
                }
            }
        }
        return new Extremes(min, max, nulls, nans);
    }

    /// An integer slice's bounds over `valid` non-null rows, in the ptype's own order.
    private record IntExtremes(long lo, long hi, long valid, long nulls) {
    }

    /// A floating-point slice's bounds over its non-null, non-NaN rows; `valid` counts the non-null
    /// rows, NaN included.
    private record FloatExtremes(double lo, double hi, long valid, long nulls, long nans) {
    }

    /// The bounds of `len` integers from `off`. A hot loop, two passes per written row (zone and file
    /// statistics), so it stays uniform for C2: the carrier is widened once rather than switched on
    /// per row, unsigned order is signed order with the sign bit flipped, and the bounds are plain
    /// [Math#min(long, long)]/[Math#max(long, long)] seeded with the extremes of the order, the
    /// valid-row count telling an empty slice apart.
    private static IntExtremes intExtremes(PType ptype, Object values, boolean[] validity, int off, int len) {
        long[] longs;
        int base;
        if (values instanceof long[] a) {
            longs = a;
            base = off;
        } else {
            longs = new long[len];
            SimdOperationsSupport.preferred().widenArrayInto(values, off, len, ptype, longs);
            base = 0;
        }
        long flip = ptype.isUnsigned() ? Long.MIN_VALUE : 0L;
        long lo = Long.MAX_VALUE;
        long hi = Long.MIN_VALUE;
        long valid = 0;
        if (validity == null) {
            // four bounds per side: one running bound is a compare-and-select chain per row (measured
            // 1.6x on 8192-row zones); the float loop below gains nothing from lanes and stays single
            long lo1 = Long.MAX_VALUE;
            long lo2 = Long.MAX_VALUE;
            long lo3 = Long.MAX_VALUE;
            long hi1 = Long.MIN_VALUE;
            long hi2 = Long.MIN_VALUE;
            long hi3 = Long.MIN_VALUE;
            int i = 0;
            for (; i + 4 <= len; i += 4) {
                long v0 = longs[base + i] ^ flip;
                long v1 = longs[base + i + 1] ^ flip;
                long v2 = longs[base + i + 2] ^ flip;
                long v3 = longs[base + i + 3] ^ flip;
                lo = Math.min(lo, v0);
                lo1 = Math.min(lo1, v1);
                lo2 = Math.min(lo2, v2);
                lo3 = Math.min(lo3, v3);
                hi = Math.max(hi, v0);
                hi1 = Math.max(hi1, v1);
                hi2 = Math.max(hi2, v2);
                hi3 = Math.max(hi3, v3);
            }
            for (; i < len; i++) {
                long v = longs[base + i] ^ flip;
                lo = Math.min(lo, v);
                hi = Math.max(hi, v);
            }
            lo = Math.min(Math.min(lo, lo1), Math.min(lo2, lo3));
            hi = Math.max(Math.max(hi, hi1), Math.max(hi2, hi3));
            valid = len;
        } else {
            for (int i = 0; i < len; i++) {
                if (validity[off + i]) {
                    long v = longs[base + i] ^ flip;
                    lo = Math.min(lo, v);
                    hi = Math.max(hi, v);
                    valid++;
                }
            }
        }
        return new IntExtremes(lo ^ flip, hi ^ flip, valid, len - valid);
    }

    /// The bounds of `len` floats from `off`, skipping NaN, as [#intExtremes] for integers. The
    /// strict comparisons keep the first of two equal bounds, so `-0.0` and `0.0` resolve to
    /// whichever comes first, and seeding with the infinities changes no result: an infinite value
    /// equals its seed. A `float[]` or half-float `short[]` is widened to `double` once.
    private static FloatExtremes floatExtremes(Object values, boolean[] validity, int off, int len) {
        double[] doubles;
        int base;
        switch (values) {
            case double[] a -> {
                doubles = a;
                base = off;
            }
            case float[] a -> {
                doubles = new double[len];
                for (int i = 0; i < len; i++) {
                    doubles[i] = a[off + i];
                }
                base = 0;
            }
            default -> {
                short[] a = (short[]) values;
                doubles = new double[len];
                for (int i = 0; i < len; i++) {
                    doubles[i] = Float.float16ToFloat(a[off + i]);
                }
                base = 0;
            }
        }
        double lo = Double.POSITIVE_INFINITY;
        double hi = Double.NEGATIVE_INFINITY;
        long nans = 0;
        long valid = 0;
        if (validity == null) {
            for (int i = 0; i < len; i++) {
                double v = doubles[base + i];
                // NaN fails both comparisons, so it never becomes a bound
                nans += v != v ? 1 : 0;
                lo = v < lo ? v : lo;
                hi = v > hi ? v : hi;
            }
            valid = len;
        } else {
            for (int i = 0; i < len; i++) {
                if (validity[off + i]) {
                    double v = doubles[base + i];
                    nans += v != v ? 1 : 0;
                    lo = v < lo ? v : lo;
                    hi = v > hi ? v : hi;
                    valid++;
                }
            }
        }
        return new FloatExtremes(lo, hi, valid, len - valid, nans);
    }


    // ── Rust's scalar truncation (vortex-array/src/scalar/truncation.rs) ───

    /// `BufferString::lower_bound`: the value cut to at most [#BOUNDED_MAX_BYTES] bytes at the last
    /// UTF-8 character boundary — a prefix, so never greater than the value.
    static byte[] utf8LowerBound(byte[] value) {
        if (value.length <= BOUNDED_MAX_BYTES) {
            return value;
        }
        return Arrays.copyOf(value, charBoundary(value, BOUNDED_MAX_BYTES));
    }

    /// `BufferString::upper_bound`: the value cut at a character boundary with its last character
    /// replaced by the next code point of the same UTF-8 width; `null` when there is none (Rust's
    /// `unknown` bound).
    static byte[] utf8UpperBound(byte[] value) {
        if (value.length <= BOUNDED_MAX_BYTES) {
            return value;
        }
        byte[] cut = Arrays.copyOf(value, charBoundary(value, BOUNDED_MAX_BYTES));
        if (cut.length == 0) {
            return null;
        }
        String s = new String(cut, StandardCharsets.UTF_8);
        int last = s.codePointBefore(s.length());
        int lastStart = s.length() - Character.charCount(last);
        int next = last + 1;
        if (next > Character.MAX_CODE_POINT || (next >= Character.MIN_SURROGATE && next <= Character.MAX_SURROGATE)
                || utf8Width(next) != utf8Width(last)) {
            return null;
        }
        return (s.substring(0, lastStart) + Character.toString(next)).getBytes(StandardCharsets.UTF_8);
    }

    /// `ByteBuffer::upper_bound`: the first [#BOUNDED_MAX_BYTES] bytes incremented as a big-endian
    /// number; `null` when every byte overflows.
    static byte[] binaryUpperBound(byte[] value) {
        if (value.length <= BOUNDED_MAX_BYTES) {
            return value;
        }
        byte[] cut = Arrays.copyOf(value, BOUNDED_MAX_BYTES);
        for (int i = cut.length - 1; i >= 0; i--) {
            cut[i]++;
            if (cut[i] != 0) {
                return cut;
            }
        }
        return null;
    }

    /// The largest char boundary at or below `max`, searching `max - 3 ..= max` as Rust does.
    private static int charBoundary(byte[] value, int max) {
        for (int p = max; p >= Math.max(0, max - 3); p--) {
            if (p >= value.length || (value[p] & 0xC0) != 0x80) {
                return p;
            }
        }
        throw new IllegalStateException("no UTF-8 character boundary near byte " + max);
    }

    private static int utf8Width(int codePoint) {
        if (codePoint < 0x80) {
            return 1;
        }
        if (codePoint < 0x800) {
            return 2;
        }
        return codePoint < 0x10000 ? 3 : 4;
    }

    // ── carrier helpers ────────────────────────────────────────────────────

    /// Unwraps a pre-transformed carrier (e.g. the Parquet importer's [ComparableValues]
    /// `DateTimePartsData`) to the original values its stats are taken over.
    static Object comparable(Object batch) {
        if (batch instanceof NullableData(ComparableValues cv, boolean[] validity)) {
            return new NullableData(cv.values(), validity);
        }
        return batch instanceof ComparableValues cv ? cv.values() : batch;
    }

    /// A batch as [#extremes] takes it: only its validity for a column of [Kind#NULL_COUNT_ONLY],
    /// whose carriers (lists, structs, …) are not plain arrays, else its comparable values.
    static Object prepared(Kind kind, Object batch, int rows) {
        if (kind == Kind.NULL_COUNT_ONLY) {
            return validityOnly(batch, rows);
        }
        return comparable(batch);
    }

    /// The bytes a row of `list` holds.
    private static int rowSize(FixedSizeListData list) {
        int rows = RowCount.of(list);
        return rows == 0 ? 0 : flatBytes(list).length / rows;
    }

    /// The elements of a list of non-null bytes: a `byte[]`, or one a caller wrapped with a validity
    /// that holds no null.
    private static byte[] flatBytes(FixedSizeListData list) {
        Object elements = list.elements();
        if (elements instanceof NullableData(var values, var validity)) {
            for (boolean valid : validity) {
                if (!valid) {
                    throw new VortexException(EncodingId.VORTEX_FIXED_SIZE_LIST,
                            "null element in a list of non-nullable bytes");
                }
            }
            elements = values;
        }
        if (!(elements instanceof byte[] bytes)) {
            throw new VortexException(EncodingId.VORTEX_FIXED_SIZE_LIST,
                    "expected byte[] elements, got " + elements.getClass().getSimpleName());
        }
        return bytes;
    }

    static Object validityOnly(Object batch, int rows) {
        boolean[] placeholder = new boolean[rows];
        return batch instanceof NullableData nd ? new NullableData(placeholder, nd.validity()) : placeholder;
    }

    private static Object slice(Object values, boolean[] validity, int off, int len) {
        Object out;
        if (values instanceof FixedSizeListData list) {
            int size = rowSize(list);
            out = new FixedSizeListData(Arrays.copyOfRange(flatBytes(list), off * size, (off + len) * size), len);
        } else {
            out = java.lang.reflect.Array.newInstance(values.getClass().getComponentType(), len);
            System.arraycopy(values, off, out, 0, len);
        }
        return validity == null ? out : new NullableData(out, Arrays.copyOfRange(validity, off, off + len));
    }

    private static Object concat(Object a, Object b) {
        Object av = a instanceof NullableData nd ? nd.values() : a;
        Object bv = b instanceof NullableData nd ? nd.values() : b;
        int al = RowCount.of(av);
        int bl = RowCount.of(bv);
        // the joined rows land in Java arrays, so they must fit an int: fail loudly, never wrap
        int rows = Math.addExact(al, bl);
        Object out;
        if (av instanceof FixedSizeListData listA) {
            byte[] fa = flatBytes(listA);
            byte[] fb = flatBytes((FixedSizeListData) bv);
            byte[] joined = Arrays.copyOf(fa, fa.length + fb.length);
            System.arraycopy(fb, 0, joined, fa.length, fb.length);
            out = new FixedSizeListData(joined, rows);
        } else {
            out = java.lang.reflect.Array.newInstance(av.getClass().getComponentType(), rows);
            System.arraycopy(av, 0, out, 0, al);
            System.arraycopy(bv, 0, out, al, bl);
        }
        if (!(a instanceof NullableData) && !(b instanceof NullableData)) {
            return out;
        }
        boolean[] validity = new boolean[rows];
        copyValidity(a, validity, 0, al);
        copyValidity(b, validity, al, bl);
        return new NullableData(out, validity);
    }

    private static void copyValidity(Object data, boolean[] into, int at, int len) {
        if (data instanceof NullableData nd) {
            System.arraycopy(nd.validity(), 0, into, at, len);
        } else {
            Arrays.fill(into, at, at + len, true);
        }
    }

    private static void writeVarint(ByteArrayOutputStream out, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }
}
