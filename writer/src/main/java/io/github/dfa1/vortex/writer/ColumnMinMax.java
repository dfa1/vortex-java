package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.encode.ComparableValues;
import io.github.dfa1.vortex.writer.encode.MinMax;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.PrimitiveEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.VarBinEncodingEncoder;


/// A segment's `{min, max}`, computed from its logical values whatever encoding wrote it: the stats a
/// flat segment's root node carries.
final class ColumnMinMax {

    private ColumnMinMax() {
    }

    /// The serialized `{min, max}` pair for `data` of logical type `dtype`, or `null` when the
    /// column has no recordable min/max. This is the generic fallback every column gets regardless of which
    /// [io.github.dfa1.vortex.writer.encode.EncodingEncoder] wrote it — mirroring the Rust
    /// reference, which computes stats through one generic reduction for every encoding rather
    /// than trusting each encoding to report its own (see [ComparableValues]'s Rust-parity note).
    /// `VortexWriter#writeSegment` (private) only calls this when the winning encoder's own
    /// [io.github.dfa1.vortex.writer.encode.EncodeResult] didn't already supply stats -- an
    /// encoder MAY still report a cheaper override (e.g. `vortex.constant` already knows its one
    /// value is both the min and the max, no scan needed), but never MUST.
    ///
    /// A nullable primitive column is first compacted to its valid-only elements via
    /// [PrimitiveArrays#compact] -- an invalid slot's placeholder (commonly `0`) would otherwise corrupt the reported extremes
    /// (the #381 bug this fix generalizes). A nullable Utf8 column needs no such compaction:
    /// [VarBinEncodingEncoder#minMaxStats] already skips `null` array entries itself.
    ///
    /// @param dtype the segment's logical type
    /// @param data  the segment's input data, possibly [NullableData]- or [ComparableValues]-wrapped
    /// @return a `{min, max}` pair, or `null` when `dtype` has no recordable min/max
    static MinMax of(DType dtype, Object data) {
        if (data instanceof ComparableValues cv) {
            return PrimitiveEncodingEncoder.minMaxStats(cv.ptype(), cv.values());
        }
        return switch (dtype) {
            case DType.Primitive p -> PrimitiveEncodingEncoder.minMaxStats(p.ptype(), compactIfNullable(p.ptype(), data));
            case DType.Extension ext when ext.storageDType() instanceof DType.Primitive p ->
                    PrimitiveEncodingEncoder.minMaxStats(p.ptype(), compactIfNullable(p.ptype(), data));
            case DType.Utf8 _ -> {
                Object values = data instanceof NullableData nd ? nd.values() : data;
                yield VarBinEncodingEncoder.textMinMax(dtype, values);
            }
            default -> null;
        };
    }

    private static Object compactIfNullable(PType ptype, Object data) {
        if (!(data instanceof NullableData(Object values, boolean[] validity))) {
            return data;
        }
        return PrimitiveArrays.compact(ptype, values, validity);
    }
}
