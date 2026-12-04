package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.LayoutId;
import io.github.dfa1.vortex.core.io.MemorySize;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.fbs.FbsBinary;
import io.github.dfa1.vortex.core.fbs.FbsBool;
import io.github.dfa1.vortex.core.fbs.FbsDecimal;
import io.github.dfa1.vortex.core.fbs.FbsExtension;
import io.github.dfa1.vortex.core.fbs.FbsFixedSizeList;
import io.github.dfa1.vortex.core.fbs.FbsMap;
import io.github.dfa1.vortex.core.fbs.FbsPostscript;
import io.github.dfa1.vortex.core.fbs.FbsPrimitive;
import io.github.dfa1.vortex.core.fbs.FbsStruct;
import io.github.dfa1.vortex.core.fbs.FbsType;
import io.github.dfa1.vortex.core.fbs.FbsUtf8;
import io.github.dfa1.vortex.core.fbs.FbsVariant;
import io.github.dfa1.vortex.reader.extension.ExtensionMetadataParser;
import io.github.dfa1.vortex.reader.layout.Layout;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

final class PostscriptParser {

    /// Hard cap on per-layout metadata size. The FlatBuffer runtime returns an unbounded slice
    /// from `metadataAsSegment()`; a crafted file can claim a multi-gigabyte metadata
    /// blob and force later allocators into pathological behavior. 4 MiB is well above any
    /// real encoding's metadata footprint (the largest is FSST's symbol table at ~32 KiB).
    static final MemorySize MAX_LAYOUT_METADATA_BYTES = MemorySize.ofMiB(4);

    private PostscriptParser() {
    }

    static ParsedFile parse(MemorySegment postscriptSeg, MemorySegment fileSegment, long fileSize) {
        var ps = FbsPostscript.getRootAsFbsPostscript(postscriptSeg);

        var footerSeg = ps.footer();
        if (footerSeg == null) {
            throw new VortexException("postscript missing footer segment");
        }
        var layoutSeg = ps.layout();
        if (layoutSeg == null) {
            throw new VortexException("postscript missing layout segment");
        }
        var dtypeSeg = ps.dtype();

        checkBlobBounds("footer", footerSeg.offset(), footerSeg.length(), fileSize);
        checkBlobBounds("layout", layoutSeg.offset(), layoutSeg.length(), fileSize);
        if (dtypeSeg != null && dtypeSeg.length() > 0) {
            checkBlobBounds("dtype", dtypeSeg.offset(), dtypeSeg.length(), fileSize);
        }

        MemorySegment footerBuf = slice(fileSegment, footerSeg.offset(), footerSeg.length());
        MemorySegment layoutBuf = slice(fileSegment, layoutSeg.offset(), layoutSeg.length());
        MemorySegment dtypeBuf = (dtypeSeg != null && dtypeSeg.length() > 0)
                                      ? slice(fileSegment, dtypeSeg.offset(), dtypeSeg.length())
                                      : null;

        ParsedFile parsed = parseBlobs(footerBuf, layoutBuf, dtypeBuf);
        validateSegmentSpecs(parsed.footer().segmentSpecs(), fileSize);
        return parsed;
    }

    /// Rejects [SegmentSpec] entries whose declared range is not entirely contained in the
    /// memory-mapped file. Without this check, every scan-time `fileSegment.asSlice(offset,
    /// length)` on these specs would throw [IndexOutOfBoundsException], breaking the
    /// "malformed input → [VortexException]" contract.
    static void validateSegmentSpecs(List<SegmentSpec> specs, long fileSize) {
        for (int i = 0; i < specs.size(); i++) {
            SegmentSpec s = specs.get(i);
            long offset = s.offset();
            long length = s.length();
            // Overflow-safe containment in [0, fileSize], same shape as IoBounds.checkRange. An
            // `offset > fileSize` clause would be redundant: with length >= 0 already guaranteed,
            // offset > fileSize forces length > fileSize - offset, so the final clause covers it.
            if (offset < 0 || length < 0 || length > fileSize - offset) {
                throw new VortexException(
                        "footer segmentSpecs[" + i + "] out of bounds: offset=" + offset
                                + " length=" + length + " fileSize=" + fileSize);
            }
        }
    }

    static void checkBlobBounds(String name, long offset, long length, long fileSize) {
        // Overflow-safe containment in [0, fileSize], keeping the blob-named message that
        // IoBounds.checkRange's generic text would lose. Two clauses checkRange carries are
        // omitted because they are unreachable here: every caller passes a u32-masked
        // PostscriptSegment.length() (always >= 0, so no `length < 0` check), which in turn makes
        // an `offset > fileSize` check redundant — it is already implied by the final comparison.
        if (offset < 0 || length > fileSize - offset) {
            throw new VortexException(
                    "postscript " + name + " blob out of bounds: offset=" + offset
                            + " length=" + length + " fileSize=" + fileSize);
        }
    }

    static ParsedFile parseBlobs(MemorySegment footerBuf, MemorySegment layoutBuf, MemorySegment dtypeBuf) {
        try {
            var fbsFooter = io.github.dfa1.vortex.core.fbs.FbsFooter.getRootAsFbsFooter(footerBuf);
            var fbsLayout = io.github.dfa1.vortex.core.fbs.FbsLayout.getRootAsFbsLayout(layoutBuf);

            Footer footer = convertFooter(fbsFooter);
            Layout layout = convertLayout(fbsLayout, footer.layoutSpecs());

            // Rust opens a file without an embedded dtype only when the caller supplies one
            // (VortexOpenOptions::with_dtype); Java has no such option, so such a file is unreadable.
            if (dtypeBuf == null || dtypeBuf.byteSize() == 0) {
                throw new VortexException("Vortex file doesn't embed a DType");
            }
            DType dtype = convertDType(io.github.dfa1.vortex.core.fbs.FbsDType.getRootAsFbsDType(dtypeBuf));
            checkLayoutDTypes(layout, dtype);
            checkRowCounts(layout);

            return new ParsedFile(footer, dtype, layout);
        } catch (VortexException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VortexException("malformed footer/layout/dtype blob", e);
        }
    }

    /// Rejects at open a layout its dtype does not fit, as Rust does while deserializing the layout
    /// tree with each node's dtype. A struct layout needs one child per field, plus a leading
    /// validity child when the struct is nullable (`Layout::<Struct>::validate_children`): left to
    /// the scan, a mismatch indexed the field list by layout child and escaped as a raw JDK
    /// exception. A dict layout needs two children and metadata Rust 0.96 accepts
    /// ([Layout#dictCodesDType(DType)]). The dtype follows a struct's fields,
    /// a chunked layout's chunks, a zoned layout's data and a dict layout's values.
    private static void checkLayoutDTypes(Layout layout, DType dtype) {
        if (layout.isChunked()) {
            for (Layout chunk : layout.children()) {
                checkLayoutDTypes(chunk, dtype);
            }
        } else if (layout.isZoned() && !layout.children().isEmpty()) {
            checkLayoutDTypes(layout.children().getFirst(), dtype);
        } else if (layout.isDict()) {
            if (layout.children().size() != 2) {
                throw new VortexException("vortex.dict layout has " + layout.children().size()
                        + " children but needs 2");
            }
            layout.dictCodesDType(dtype);
            checkLayoutDTypes(layout.children().getFirst(), dtype);
        } else if (layout.isStruct() && dtype instanceof DType.Struct struct) {
            int validity = struct.nullable() ? 1 : 0;
            int expected = struct.fieldTypes().size() + validity;
            if (layout.children().size() != expected) {
                throw new VortexException("vortex.struct layout has " + layout.children().size()
                        + " children but its struct dtype needs " + expected);
            }
            for (int i = 0; i < struct.fieldTypes().size(); i++) {
                checkLayoutDTypes(layout.children().get(validity + i), struct.fieldTypes().get(i));
            }
        }
    }

    /// Rejects at open a layout whose children's row counts disagree with its own, as Rust's layout
    /// `deserialize` does: a chunked layout's children add up to it, a struct's children and a
    /// `vortex.zoned` layout's data child equal it, and so do a dict layout's codes. Left to the
    /// scan, a flat claiming 2^40 rows under a 1,100-row chunked layout sized its decode from the
    /// claim: a bit-by-bit loop that never ended, or a petabyte allocation (fuzz findings).
    private static void checkRowCounts(Layout layout) {
        List<Layout> children = layout.children();
        if (layout.isChunked()) {
            long sum = 0;
            for (Layout child : children) {
                sum = sumRows(sum, child.rowCount());
            }
            if (sum != layout.rowCount()) {
                throw new VortexException("Chunked child row counts do not add up to parent row count: "
                        + sum + " != " + layout.rowCount());
            }
        } else if (layout.isStruct()) {
            for (int i = 0; i < children.size(); i++) {
                requireRows(children.get(i), layout.rowCount(), "Struct child " + i);
            }
        } else if (layout.layoutId() == LayoutId.ZONED && !children.isEmpty()) {
            requireRows(children.getFirst(), layout.rowCount(), "Zoned data child");
        } else if (layout.isDict() && children.size() == 2) {
            requireRows(children.get(1), layout.rowCount(), "Dictionary codes");
        }
        for (Layout child : children) {
            checkRowCounts(child);
        }
    }

    private static long sumRows(long sum, long rows) {
        try {
            return Math.addExact(sum, rows);
        } catch (ArithmeticException e) {
            throw new VortexException("Chunked child row counts overflow", e);
        }
    }

    private static void requireRows(Layout child, long expected, String what) {
        if (child.rowCount() != expected) {
            throw new VortexException(what + " row count " + child.rowCount() + " does not match parent " + expected);
        }
    }

    private static MemorySegment slice(MemorySegment seg, long offset, long length) {
        return IoBounds.slice(seg, offset, length);
    }

    /// Parses one array-spec wire string to its [EncodingId] at the footer boundary. A blank id
    /// is untrusted-input corruption; [EncodingId#parse] would reject it with an
    /// [IllegalArgumentException], so surface it as a [VortexException] with the spec index.
    ///
    /// @param raw   the wire string from the array spec dictionary
    /// @param index the array spec index, for the error message
    /// @return the typed [EncodingId]
    private static EncodingId parseEncodingSpec(String raw, int index) {
        if (raw.isBlank()) {
            throw new VortexException("blank encoding id at array spec index " + index);
        }
        return EncodingId.parse(raw);
    }

    /// Parses one layout-spec wire string to its [LayoutId] at the footer boundary. A blank id
    /// is untrusted-input corruption; [LayoutId#parse] would reject it with an
    /// [IllegalArgumentException], so surface it as a [VortexException] with the spec index.
    ///
    /// @param raw   the wire string from the layout spec dictionary
    /// @param index the layout spec index, for the error message
    /// @return the typed [LayoutId]
    private static LayoutId parseLayoutSpec(String raw, int index) {
        if (raw.isBlank()) {
            throw new VortexException("blank layout id at layout spec index " + index);
        }
        return LayoutId.parse(raw);
    }

    static Footer convertFooter(io.github.dfa1.vortex.core.fbs.FbsFooter f) {
        var arraySpecs = new ArrayList<EncodingId>(f.arraySpecsLength());
        for (int i = 0; i < f.arraySpecsLength(); i++) {
            arraySpecs.add(parseEncodingSpec(f.arraySpecs(i).id(), i));
        }

        var layoutSpecs = new ArrayList<LayoutId>(f.layoutSpecsLength());
        for (int i = 0; i < f.layoutSpecsLength(); i++) {
            layoutSpecs.add(parseLayoutSpec(f.layoutSpecs(i).id(), i));
        }

        var segmentSpecs = new ArrayList<SegmentSpec>(f.segmentSpecsLength());
        for (int i = 0; i < f.segmentSpecsLength(); i++) {
            var s = f.segmentSpecs(i);
            segmentSpecs.add(new SegmentSpec(
                    s.offset(), s.length(),
                    (byte) s.alignmentExponent(),
                    CompressionScheme.of(s.compression())));
        }

        var compressionSpecs = new ArrayList<CompressionScheme>(f.compressionSpecsLength());
        for (int i = 0; i < f.compressionSpecsLength(); i++) {
            compressionSpecs.add(CompressionScheme.of(f.compressionSpecs(i).scheme()));
        }

        return new Footer(
                List.copyOf(arraySpecs), List.copyOf(layoutSpecs),
                List.copyOf(segmentSpecs), List.copyOf(compressionSpecs));
    }

    private static Layout convertLayout(io.github.dfa1.vortex.core.fbs.FbsLayout l, List<LayoutId> layoutSpecs) {
        int encIdx = l.encoding();
        if (encIdx < 0 || encIdx >= layoutSpecs.size()) {
            throw new VortexException(
                    "layout encoding index " + encIdx
                            + " out of bounds (layoutSpecs.size=" + layoutSpecs.size() + ")");
        }
        // Already parsed (and blank-guarded) at the footer boundary.
        LayoutId layoutId = layoutSpecs.get(encIdx);

        MemorySegment metadata = l.metadataAsSegment();
        if (metadata != null && metadata.byteSize() > MAX_LAYOUT_METADATA_BYTES.bytes()) {
            throw new VortexException(
                    "layout metadata size " + metadata.byteSize()
                            + " exceeds limit (" + MAX_LAYOUT_METADATA_BYTES.bytes() + ")");
        }

        var children = new ArrayList<Layout>(l.childrenLength());
        for (int i = 0; i < l.childrenLength(); i++) {
            children.add(convertLayout(l.children(i), layoutSpecs));
        }

        var segments = new ArrayList<Integer>(l.segmentsLength());
        for (int i = 0; i < l.segmentsLength(); i++) {
            segments.add((int) l.segments(i));
        }

        return new Layout(layoutId, l.rowCount(), metadata, List.copyOf(children), List.copyOf(segments));
    }

    private static DType convertDType(io.github.dfa1.vortex.core.fbs.FbsDType fbs) {
        // Child dtypes (element_type, storage_dtype, key_type, value_type) are optional fields on
        // the wire, which the generated reader surfaces as null: one check covers every parent.
        if (fbs == null) {
            throw new VortexException("child dtype missing");
        }
        int typeType = fbs.typeType();
        return switch (typeType) {
            case FbsType.FbsNull -> new DType.Null(true);
            case FbsType.FbsBool -> new DType.Bool(fbs.type(new FbsBool()).nullable());
            case FbsType.FbsPrimitive -> {
                var p = fbs.type(new FbsPrimitive());
                yield new DType.Primitive(convertPType(p.ptype()), p.nullable());
            }
            case FbsType.FbsDecimal -> {
                var d = fbs.type(new FbsDecimal());
                // DType.Decimal.of enforces Rust's DecimalDType::try_new bounds as VortexException
                yield DType.Decimal.of(d.precision(), d.scale(), d.nullable());
            }
            case FbsType.FbsUtf8 -> new DType.Utf8(fbs.type(new FbsUtf8()).nullable());
            case FbsType.FbsBinary -> new DType.Binary(fbs.type(new FbsBinary()).nullable());
            case FbsType.FbsStruct -> {
                var s = fbs.type(new FbsStruct());
                // Rust (StructFields::from_fb) requires both vectors; only an empty one is a 0-field struct.
                if (!s.hasNames()) {
                    throw new VortexException("failed to parse struct names from flatbuffer");
                }
                if (!s.hasDtypes()) {
                    throw new VortexException("failed to parse struct dtypes from flatbuffer");
                }
                if (s.namesLength() != s.dtypesLength()) {
                    throw new VortexException("struct names/dtypes length mismatch: "
                            + s.namesLength() + " names, " + s.dtypesLength() + " dtypes");
                }
                var names = new ArrayList<io.github.dfa1.vortex.core.model.ColumnName>(s.namesLength());
                var types = new ArrayList<DType>(s.dtypesLength());
                // Duplicate names (a crafted or corrupt file: the reference writer refuses them)
                // are rejected by the DType.Struct constructor as VortexException.
                for (int i = 0; i < s.namesLength(); i++) {
                    String name = s.names(i);
                    // Blank names are wire-legal and produced by the Rust reference (e.g. an
                    // empty name at field index 0); ColumnName accepts them. Control characters
                    // are rejected on both the read and write paths — wrap as VortexException
                    // here so the caller sees file context rather than a raw IllegalArgumentException.
                    final int fieldIndex = i;
                    io.github.dfa1.vortex.core.model.ColumnName.violation(name).ifPresent(reason -> {
                        throw new io.github.dfa1.vortex.core.error.VortexException(
                                "invalid field name at field index " + fieldIndex + " in file schema: " + reason);
                    });
                    names.add(new io.github.dfa1.vortex.core.model.ColumnName(name));
                }
                for (int i = 0; i < s.dtypesLength(); i++) {
                    types.add(convertDType(s.dtypes(i)));
                }
                yield new DType.Struct(List.copyOf(names), List.copyOf(types), s.nullable());
            }
            case FbsType.FbsList -> {
                var l = fbs.type(new io.github.dfa1.vortex.core.fbs.FbsList());
                yield new DType.List(convertDType(l.elementType()), l.nullable());
            }
            case FbsType.FbsFixedSizeList -> {
                var fsl = fbs.type(new FbsFixedSizeList());
                yield new DType.FixedSizeList(convertDType(fsl.elementType()), (int) fsl.size(), fsl.nullable());
            }
            case FbsType.FbsMap -> {
                var m = fbs.type(new FbsMap());
                DType keyType = convertDType(m.keyType());
                DType valueType = convertDType(m.valueType());
                // A nullable key type is rejected by DType.Map's own constructor, which raises
                // VortexException — the security contract holds without a second check here.
                yield new DType.Map(keyType, valueType, m.keysSorted(), m.nullable());
            }
            case FbsType.FbsExtension -> {
                var e = fbs.type(new FbsExtension());
                DType storage = convertDType(e.storageDtype());
                // Rust requires the field, empty when there is no metadata
                MemorySegment metadata = e.metadataAsSegment();
                if (metadata == null) {
                    throw new VortexException("extension dtype missing metadata");
                }
                ExtensionId id = ExtensionMetadataParser.parseId(e.id());
                yield new DType.Extension(
                        id,
                        storage,
                        ExtensionMetadataParser.parse(id, metadata),
                        storage.nullable());
            }
            case FbsType.FbsVariant -> new DType.Variant(fbs.type(new FbsVariant()).nullable());
            case FbsType.FbsUnion -> {
                var u = fbs.type(new io.github.dfa1.vortex.core.fbs.FbsUnion());
                var names = new ArrayList<io.github.dfa1.vortex.core.model.ColumnName>(u.namesLength());
                for (int i = 0; i < u.namesLength(); i++) {
                    String name = u.names(i);
                    final int variantIndex = i;
                    io.github.dfa1.vortex.core.model.ColumnName.violation(name).ifPresent(reason -> {
                        throw new VortexException("invalid union variant name at index " + variantIndex
                                + " in file schema: " + reason);
                    });
                    names.add(new io.github.dfa1.vortex.core.model.ColumnName(name));
                }
                var types = new ArrayList<DType>(u.dtypesLength());
                for (int i = 0; i < u.dtypesLength(); i++) {
                    types.add(convertDType(u.dtypes(i)));
                }
                var typeIds = new ArrayList<Integer>(u.typeIdsLength());
                for (int i = 0; i < u.typeIdsLength(); i++) {
                    // Unsigned on the wire: FlatBuffers' `byte` is signed, Rust reads it as u8.
                    typeIds.add(u.typeIds(i) & 0xFF);
                }
                // DType.Union validates the shape (lengths, 1..256 variants, distinct ids/names)
                // and throws VortexException, so a crafted schema never escapes as anything else.
                yield new DType.Union(names, types, typeIds, u.nullable());
            }
            default -> throw new VortexException("unsupported DType typeType=" + typeType);
        };
    }

    private static PType convertPType(int fbsPType) {
        return switch (fbsPType) {
            case io.github.dfa1.vortex.core.fbs.FbsPType.U8 -> PType.U8;
            case io.github.dfa1.vortex.core.fbs.FbsPType.U16 -> PType.U16;
            case io.github.dfa1.vortex.core.fbs.FbsPType.U32 -> PType.U32;
            case io.github.dfa1.vortex.core.fbs.FbsPType.U64 -> PType.U64;
            case io.github.dfa1.vortex.core.fbs.FbsPType.I8 -> PType.I8;
            case io.github.dfa1.vortex.core.fbs.FbsPType.I16 -> PType.I16;
            case io.github.dfa1.vortex.core.fbs.FbsPType.I32 -> PType.I32;
            case io.github.dfa1.vortex.core.fbs.FbsPType.I64 -> PType.I64;
            case io.github.dfa1.vortex.core.fbs.FbsPType.F16 -> PType.F16;
            case io.github.dfa1.vortex.core.fbs.FbsPType.F32 -> PType.F32;
            case io.github.dfa1.vortex.core.fbs.FbsPType.F64 -> PType.F64;
            default -> throw new VortexException("unrecognized PType=" + fbsPType);
        };
    }

    record ParsedFile(Footer footer, DType dtype, Layout layout) {
    }
}
