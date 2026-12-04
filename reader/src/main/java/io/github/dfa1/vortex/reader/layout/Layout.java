package io.github.dfa1.vortex.reader.layout;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.LayoutId;
import io.github.dfa1.vortex.core.model.PType;

import java.lang.foreign.MemorySegment;
import java.util.List;

/// Node in the Vortex layout tree. Describes physical arrangement of data in the file.
///
/// Typical tree shape per column:
/// ```
/// Struct → Zoned(Stats) → Chunked → [Flat, Flat, ...]
/// ```
///
/// @param layoutId typed layout id (e.g. [LayoutId#FLAT])
/// @param rowCount number of logical rows covered by this node
/// @param metadata optional encoding-specific metadata bytes, or `null`
/// @param children child layout nodes (empty for leaf nodes)
/// @param segments indices into the file's segment table for buffers owned by this node
public record Layout(
        LayoutId layoutId,
        long rowCount,
        MemorySegment metadata,
        List<Layout> children,
        List<Integer> segments) {
    /// Returns `true` if this layout is a flat (leaf) layout.
    ///
    /// @return `true` when `layoutId` is [LayoutId#FLAT]
    public boolean isFlat() {
        return layoutId == LayoutId.FLAT;
    }

    /// Returns `true` if this layout is a chunked layout.
    ///
    /// @return `true` when `layoutId` is [LayoutId#CHUNKED]
    public boolean isChunked() {
        return layoutId == LayoutId.CHUNKED;
    }

    /// Returns `true` if this layout is a struct layout.
    ///
    /// @return `true` when `layoutId` is [LayoutId#STRUCT]
    public boolean isStruct() {
        return layoutId == LayoutId.STRUCT;
    }

    /// Returns `true` if this layout is a zone-map layout.
    ///
    /// Both the canonical [LayoutId#ZONED] (`vortex.zoned`) and its legacy alias
    /// [LayoutId#STATS] (`vortex.stats`, which vortex-java currently writes) count as zoned.
    ///
    /// @return `true` when `layoutId` is [LayoutId#ZONED] or [LayoutId#STATS]
    public boolean isZoned() {
        return layoutId == LayoutId.ZONED || layoutId == LayoutId.STATS;
    }

    /// Returns `true` if this layout is a dictionary layout.
    ///
    /// @return `true` when `layoutId` is [LayoutId#DICT]
    public boolean isDict() {
        return layoutId == LayoutId.DICT;
    }

    /// The dtype of this dict layout's codes (its second child) when the layout holds `dtype`,
    /// from its `DictLayoutMetadata`: field 1 `codes_ptype`, field 2 the optional
    /// `is_nullable_codes`, which defaults to the dtype's nullability. Checked as Rust 0.96's
    /// `deserialize` checks it, which the reader does at open for every dict layout: a known,
    /// integer ptype, and nullable codes only under a nullable dtype.
    ///
    /// @param dtype the dtype this dict layout holds
    /// @return the codes dtype
    /// @throws VortexException if the metadata is malformed or breaks either rule
    public DType.Primitive dictCodesDType(DType dtype) {
        long ptypeTag = 0;
        Boolean nullableCodes = null;
        ProtoCursor cursor = new ProtoCursor(metadata, 0, metadata == null ? 0 : metadata.byteSize());
        while (cursor.hasRemaining()) {
            long tag = cursor.readVarint();
            int wireType = (int) (tag & 0x7);
            long field = tag >>> 3;
            if (tag >= 0 && wireType == ProtoCursor.WIRE_VARINT && (field == 1 || field == 2)) {
                long value = cursor.readVarint();
                if (field == 1) {
                    ptypeTag = value;
                } else if (value < 0) {
                    throw new VortexException(EncodingId.VORTEX_DICT, "malformed DictLayoutMetadata");
                } else {
                    nullableCodes = value != 0;
                }
            } else if (tag < 0 || !cursor.skipField(wireType)) {
                throw new VortexException(EncodingId.VORTEX_DICT, "malformed DictLayoutMetadata");
            }
        }
        if (ptypeTag < 0 || ptypeTag > PType.F64.ordinal()) {
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "DictLayoutMetadata codes_ptype must be a known PType, got " + (int) ptypeTag);
        }
        PType codesPType = PType.fromOrdinal((int) ptypeTag);
        if (!codesPType.isInteger()) {
            throw new VortexException(EncodingId.VORTEX_DICT, "DictLayout codes must be integers, got " + codesPType);
        }
        boolean nullable = dtype.nullable();
        if (nullableCodes != null) {
            nullable = nullableCodes;
        }
        if (nullable && !dtype.nullable()) {
            throw new VortexException(EncodingId.VORTEX_DICT,
                    "DictLayout cannot have nullable codes when dtype is non-nullable");
        }
        return new DType.Primitive(codesPType, nullable);
    }
}
