package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.fbs.FbsArraySpec;
import io.github.dfa1.vortex.core.fbs.FbsBuilder;
import io.github.dfa1.vortex.core.fbs.FbsDType;
import io.github.dfa1.vortex.core.fbs.FbsExtension;
import io.github.dfa1.vortex.core.fbs.FbsFixedSizeList;
import io.github.dfa1.vortex.core.fbs.FbsFooter;
import io.github.dfa1.vortex.core.fbs.FbsLayout;
import io.github.dfa1.vortex.core.fbs.FbsLayoutSpec;
import io.github.dfa1.vortex.core.fbs.FbsList;
import io.github.dfa1.vortex.core.fbs.FbsMap;
import io.github.dfa1.vortex.core.fbs.FbsNull;
import io.github.dfa1.vortex.core.fbs.FbsPType;
import io.github.dfa1.vortex.core.fbs.FbsPrimitive;
import io.github.dfa1.vortex.core.fbs.FbsStruct;
import io.github.dfa1.vortex.core.fbs.FbsType;
import io.github.dfa1.vortex.core.fbs.FbsUnion;
import io.github.dfa1.vortex.core.fbs.FbsUtf8;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Drives the struct- and map-dtype guards in `PostscriptParser.convertDType` with crafted dtype
/// FlatBuffers through the package-private [PostscriptParser#parseBlobs] — no file needed.
///
/// The duplicate-name and arity-desync inputs are files the reference writer refuses to produce
/// ("StructLayout must have unique field names") or that no writer produces at all, so they only
/// arrive crafted or corrupt — untrusted input must fail as [VortexException], never flow into
/// the name-keyed Chunk maps where a duplicate silently drops a column. Blank names are
/// wire-legal and accepted on both read and write paths. Control characters are rejected on
/// both paths (they break CSV/JSON/SQL downstream); the read path wraps the error as a
/// [VortexException] with field-index context rather than leaking a raw IllegalArgumentException.
class PostscriptParserDTypeGuardsTest {

    @Test
    void convertDType_duplicateStructFieldNames_throwsVortexException() {
        // Given — a dtype blob whose root struct declares two fields named "dup"
        MemorySegment dtype = structDType(new String[]{"dup", "dup"}, 2);

        // When / Then — footer/layout fixtures hoisted so only the subject call is in the lambda
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("duplicate field name: dup");
    }

    @Test
    void convertDType_structNamesDtypesArityMismatch_throwsVortexException() {
        // Given — a dtype blob declaring two field names but only one field type
        MemorySegment dtype = structDType(new String[]{"a", "b"}, 1);

        // When / Then — footer/layout fixtures hoisted so only the subject call is in the lambda
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("names/dtypes length mismatch");
    }

    @Test
    void convertDType_structWithoutNamesVector_throwsVortexException() {
        // Given — a struct with no names vector at all, which Rust refuses (StructFields::from_fb)
        // while it accepts an empty one; read as 0 fields, it failed the scan as a raw
        // ArrayIndexOutOfBoundsException (a fuzzer finding)
        MemorySegment dtype = structDType(false, true);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("failed to parse struct names");
    }

    @Test
    void convertDType_structWithoutDtypesVector_throwsVortexException() {
        // Given — the same for the dtypes vector
        MemorySegment dtype = structDType(true, false);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("failed to parse struct dtypes");
    }

    @Test
    void convertDType_structWithEmptyVectors_isAZeroFieldStruct() {
        // Given — both vectors present but empty: Rust's legal 0-field struct
        MemorySegment dtype = structDType(true, true);

        // When
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(footer, layout, dtype);

        // Then
        assertThat(result.dtype()).isEqualTo(new DType.Struct(List.of(), List.of(), false));
    }

    /// Rust's layout `deserialize`: a chunked layout's children add up to its row count, a struct's
    /// children each equal it. A flat claiming 2^40 rows under a 1,100-row chunked layout sized its
    /// decode from the claim and looped or allocated without end (fuzz findings).
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("inconsistentRowCounts")
    void parseBlobs_childRowCountsDisagreeingWithTheParent_throwVortexException(String name, int layoutId,
                                                                               long parentRows, long[] childRows,
                                                                               String message) {
        // Given
        MemorySegment dtype = structDType(new String[]{"a"}, 1);
        MemorySegment footer = flatStructChunkedFooter();
        MemorySegment layout = parentOverFlats(layoutId, parentRows, childRows);

        // When / Then
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining(message);
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> inconsistentRowCounts() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("chunked children short of the parent", 2, 1100L,
                        new long[]{1000L}, "do not add up"),
                org.junit.jupiter.params.provider.Arguments.of("chunked child past the parent", 2, 1100L,
                        new long[]{1100L + (1L << 40)}, "do not add up"),
                org.junit.jupiter.params.provider.Arguments.of("chunked children overflowing", 2, 1L,
                        new long[]{Long.MAX_VALUE, 1L}, "overflow"),
                org.junit.jupiter.params.provider.Arguments.of("struct child past the parent", 1, 5L,
                        new long[]{6L}, "Struct child 0 row count 6 does not match parent 5"));
    }

    @Test
    void parseBlobs_chunkedChildrenAddingUpToTheParent_isAccepted() {
        // Given
        MemorySegment dtype = structDType(new String[]{"a"}, 1);
        MemorySegment footer = flatStructChunkedFooter();
        MemorySegment layout = parentOverFlats(2, 1100L, new long[]{1000L, 100L});

        // When
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(footer, layout, dtype);

        // Then
        assertThat(result.layout().rowCount()).isEqualTo(1100L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 2})
    void parseBlobs_structLayoutChildCountNotFieldCount_throwsVortexException(int children) {
        // Given — a one-field struct dtype over a struct layout with too few or too many children:
        // Rust refuses it while deserializing the layout tree; the scan used to index the field
        // list by layout child and throw ArrayIndexOutOfBoundsException (a fuzzer finding)
        MemorySegment dtype = structDType(new String[]{"a"}, 1);

        // When / Then
        MemorySegment footer = flatAndStructFooter();
        MemorySegment layout = structLayout(children);
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("vortex.struct layout has " + children + " children but its struct dtype needs 1");
    }

    /// Rust 0.96 refuses these dict layouts while deserializing the tree, so Java refuses them at
    /// open: float codes, nullable codes under a non-nullable dtype, a ptype tag past F64 (which
    /// Java read as U8 before), and a third child.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "float codes, '08 09', false, 2, DictLayout codes must be integers",
            "nullable codes, '08 01 10 01', false, 2, cannot have nullable codes when dtype is non-nullable",
            "unknown ptype, '08 0b', false, 2, codes_ptype must be a known PType, got 11",
            "three children, '08 01', false, 3, vortex.dict layout has 3 children but needs 2",
            "truncated tag, '80', false, 2, malformed DictLayoutMetadata",
            "unknown wire type, '0f', false, 2, malformed DictLayoutMetadata",
            "truncated nullable flag, '10 80', false, 2, malformed DictLayoutMetadata"})
    void parseBlobs_malformedDictLayout_throwsVortexException(String name, String metadataHex, boolean nullable,
                                                              int children, String message) {
        // Given
        MemorySegment dtype = primitiveDType(nullable);
        MemorySegment layout = dictLayout(HexFormat.ofDelimiter(" ").parseHex(metadataHex), children);

        // When / Then
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(flatAndDictFooter(), layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining(message);
    }

    /// Rust deserializes the whole tree with each node's dtype, so a dict layout under a chunked
    /// layout, as a column of several dictionaries writes it, is checked like one at the root.
    @Test
    void parseBlobs_malformedDictLayoutUnderChunked_throwsVortexException() {
        // Given
        MemorySegment dtype = primitiveDType(false);
        MemorySegment layout = chunkedOverDictLayout(new byte[]{0x08, 0x09});

        // When / Then
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(flatAndDictFooter(), layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("DictLayout codes must be integers");
    }

    /// Nullable codes are fine under a nullable dtype, and absent `is_nullable_codes` takes the
    /// dtype's nullability.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "nullable codes, '08 01 10 01', true",
            "defaults, '', false"})
    void parseBlobs_wellFormedDictLayout_isAccepted(String name, String metadataHex, boolean nullable) {
        // Given
        MemorySegment dtype = primitiveDType(nullable);
        MemorySegment layout = dictLayout(HexFormat.ofDelimiter(" ").parseHex(metadataHex), 2);

        // When
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(flatAndDictFooter(), layout, dtype);

        // Then
        assertThat(result.layout().children()).hasSize(2);
    }

    @Test
    void parseBlobs_structLayoutOneChildPerField_isAccepted() {
        // Given
        MemorySegment dtype = structDType(new String[]{"a"}, 1);

        // When
        MemorySegment footer = flatAndStructFooter();
        MemorySegment layout = structLayout(1);
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(footer, layout, dtype);

        // Then
        assertThat(result.layout().children()).hasSize(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", " ", "   "})
    void convertDType_blankFieldName_isAccepted(String name) {
        // Given — a file schema carrying a blank field name (wire-legal; the reference
        // implementation produces it, e.g. an empty name at field index 0 in
        // uci-electricityloaddiagrams20112014). The read path must not reject it (#255).
        MemorySegment dtype = structDType(new String[]{name}, 1);

        // When
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(footer, layout, dtype);

        // Then — the blank name round-trips into the parsed struct dtype verbatim
        assertThat(result.dtype()).isInstanceOfSatisfying(DType.Struct.class, struct ->
                assertThat(struct.fieldNames()).containsExactly(new ColumnName(name)));
    }

    @Test
    void convertDType_controlCharacterFieldName_throwsVortexException() {
        // Given — control characters in column names break downstream consumers (CSV/JSON/SQL);
        // ColumnName rejects them on both the read and write paths. The read path wraps the
        // rejection as VortexException with field-index context (#255).
        MemorySegment dtype = structDType(new String[]{"a\nb"}, 1);

        // When / Then — footer/layout fixtures hoisted so only the subject call is in the lambda
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("U+000A");
    }

    @Test
    void convertFooter_blankArraySpec_throwsVortexException() {
        // Given — a footer whose array spec dictionary carries a blank encoding id (a zero-length
        // FlatBuffer string). Parsing now happens once at the footer boundary, so the blank guard
        // that used to live in the per-node decoder is exercised here.
        MemorySegment footer = footerWithArraySpec("");
        MemorySegment layout = flatLayout();
        MemorySegment dtype = structDType(new String[]{"a"}, 1);

        // When / Then
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("blank encoding id at array spec index 0");
    }

    @Test
    void convertDType_customExtensionId_isAccepted() {
        // Given — an extension id this build has no constant for (Rust reads it as a foreign
        // extension over its storage)
        MemorySegment dtype = extensionDType("acme.geopoint");

        // When
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(minimalFooter(), flatLayout(), dtype);

        // Then
        assertThat(result.dtype()).isInstanceOfSatisfying(DType.Extension.class, ext ->
                assertThat(ext.extensionId().id()).isEqualTo("acme.geopoint"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "a\nb"})
    void convertDType_invalidExtensionId_throwsVortexException(String id) {
        // Given — an id ExtensionId.parse rejects with IllegalArgumentException; validating at the
        // schema boundary lets every later ExtensionId.parse of a read dtype run unguarded
        MemorySegment dtype = extensionDType(id);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("invalid extension id");
    }

    @ParameterizedTest(name = "type tag {0}")
    @ValueSource(bytes = {FbsType.FbsBool, FbsType.FbsPrimitive, FbsType.FbsDecimal, FbsType.FbsUtf8,
            FbsType.FbsBinary, FbsType.FbsStruct, FbsType.FbsList, FbsType.FbsExtension,
            FbsType.FbsFixedSizeList, FbsType.FbsVariant, FbsType.FbsUnion, FbsType.FbsMap})
    void convertDType_typeTagWithoutTable_throwsVortexException(byte typeTag) {
        // Given — a dtype that names a type but carries no table for it. FbsVerifier rejects it
        // before convertDType runs, which is why convertDType may dereference fbs.type(...)
        // without a null check (IntelliJ flags those as possible NPEs). Null is excluded: it
        // reads no table.
        var fbb = new FbsBuilder(64);
        fbb.finish(FbsDType.createFbsDType(fbb, typeTag, 0));
        MemorySegment dtype = fbb.dataSegment();

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("inconsistent with its value");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"list", "fixed_size_list", "extension"})
    void convertDType_missingChildDType_throwsVortexException(String kind) {
        // Given — element_type / storage_dtype are optional fields, so a crafted table can omit
        // them. Recursing into the null child used to surface only as parseBlobs' generic
        // "malformed footer/layout/dtype blob" wrap of a NullPointerException.
        var fbb = new FbsBuilder(128);
        int root = switch (kind) {
            case "list" -> FbsDType.createFbsDType(fbb, FbsType.FbsList, FbsList.createFbsList(fbb, 0, false));
            case "fixed_size_list" -> FbsDType.createFbsDType(fbb, FbsType.FbsFixedSizeList,
                    FbsFixedSizeList.createFbsFixedSizeList(fbb, 0, 2, false));
            default -> FbsDType.createFbsDType(fbb, FbsType.FbsExtension, FbsExtension.createFbsExtension(fbb,
                    fbb.createString("acme.geopoint"), 0, FbsExtension.createMetadataVector(fbb, new byte[0])));
        };
        fbb.finish(root);
        MemorySegment dtype = fbb.dataSegment();

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("child dtype missing");
    }

    @Test
    void convertDType_extensionMissingId_throwsVortexException() {
        // Given — FlatBuffers fields are optional on the wire; a crafted extension omits its id
        MemorySegment dtype = extensionDType(null);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("extension dtype missing id");
    }

    @Test
    void convertDType_extensionMissingMetadata_throwsVortexException() {
        // Given — no metadata field at all, which older vortex-java wrote for null metadata. Rust
        // refuses it ("failed to parse extension metadata from flatbuffer"); empty metadata is fine.
        MemorySegment dtype = extensionDType("acme.geopoint", false);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("extension dtype missing metadata");
    }

    @Test
    void convertDType_mapMissingKeyType_throwsVortexException() {
        // Given — a map dtype table with no key_type field. FlatBuffers makes every field
        // optional on the wire, so a crafted table can omit one and the generated reader hands
        // back null; without the guard that null would reach DType.Map as a raw NPE.
        MemorySegment dtype = mapDType(false, true, false);

        // When / Then — footer/layout fixtures hoisted so only the subject call is in the lambda
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("child dtype missing");
    }

    @Test
    void convertDType_mapMissingValueType_throwsVortexException() {
        // Given — the same omission on the other child
        MemorySegment dtype = mapDType(true, false, false);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("child dtype missing");
    }

    @Test
    void convertDType_mapNullableKeyType_throwsVortexException() {
        // Given — a nullable key type, which no writer produces (Rust and this implementation
        // both refuse it): the rejection lives in DType.Map's compact constructor and must
        // surface as VortexException here, not IllegalArgumentException (ADR 0003)
        MemorySegment dtype = mapDType(true, true, true);

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("map key dtype must be non-nullable");
    }

    @Test
    void convertDType_wellFormedMap_isParsed() {
        // Given — the same builder producing a legal map, so the negative cases above are
        // pinned to the omission/nullability and not to a broken fixture
        MemorySegment dtype = mapDType(true, true, false);

        // When
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(footer, layout, dtype);

        // Then
        assertThat(result.dtype()).isEqualTo(new DType.Map(DTypes.UTF8, DTypes.I64, true, false));
    }

    @Test
    void convertDType_union_parsesUnsignedTypeIds() {
        // Given — type id 200 is negative as a FlatBuffers `byte`; Rust reads it as u8
        MemorySegment dtype = unionDType(new String[]{"n", "s"}, new byte[]{0, (byte) 200});

        // When
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        PostscriptParser.ParsedFile result = PostscriptParser.parseBlobs(footer, layout, dtype);

        // Then
        assertThat(result.dtype()).isEqualTo(new DType.Union(List.of(ColumnName.of("n"), ColumnName.of("s")),
                List.of(DTypes.I64, DTypes.UTF8), List.of(0, 200), true));
    }

    @Test
    void convertDType_unionDuplicateTypeIds_throwsVortexException() {
        // Given — a crafted union reusing type id 3: rows could not say which variant they hold
        MemorySegment dtype = unionDType(new String[]{"n", "s"}, new byte[]{3, 3});

        // When / Then
        MemorySegment footer = minimalFooter();
        MemorySegment layout = flatLayout();
        assertThatThrownBy(() -> PostscriptParser.parseBlobs(footer, layout, dtype))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("type_ids must be distinct");
    }

    // ── FlatBuffer builders ─────────────────────────────────────────────────────

    /// Builds a nullable root union dtype blob of an i64 and a utf8 variant.
    private static MemorySegment unionDType(String[] names, byte[] typeIds) {
        var fbb = new FbsBuilder(256);
        int[] typeOffsets = {
                FbsDType.createFbsDType(fbb, FbsType.FbsPrimitive, FbsPrimitive.createFbsPrimitive(fbb, FbsPType.I64, false)),
                FbsDType.createFbsDType(fbb, FbsType.FbsUtf8, FbsUtf8.createFbsUtf8(fbb, false))};
        int[] nameOffsets = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            nameOffsets[i] = fbb.createString(names[i]);
        }
        int union = FbsUnion.createFbsUnion(fbb, FbsUnion.createNamesVector(fbb, nameOffsets),
                FbsUnion.createDtypesVector(fbb, typeOffsets), FbsUnion.createTypeIdsVector(fbb, typeIds), true);
        fbb.finish(FbsDType.createFbsDType(fbb, FbsType.FbsUnion, union));
        return fbb.dataSegment();
    }

    /// Builds a root `map<utf8, i64>` dtype blob, optionally omitting either child field or
    /// declaring the key type nullable.
    private static MemorySegment mapDType(boolean withKeyType, boolean withValueType, boolean nullableKey) {
        var fbb = new FbsBuilder(256);
        int keyOff = FbsDType.createFbsDType(fbb, FbsType.FbsUtf8, FbsUtf8.createFbsUtf8(fbb, nullableKey));
        int valueOff = FbsDType.createFbsDType(fbb, FbsType.FbsPrimitive,
                FbsPrimitive.createFbsPrimitive(fbb, FbsPType.I64, false));
        FbsMap.startFbsMap(fbb);
        if (withKeyType) {
            FbsMap.addKeyType(fbb, keyOff);
        }
        if (withValueType) {
            FbsMap.addValueType(fbb, valueOff);
        }
        FbsMap.addKeysSorted(fbb, true);
        FbsMap.addNullable(fbb, false);
        int map = FbsMap.endFbsMap(fbb);
        int root = FbsDType.createFbsDType(fbb, FbsType.FbsMap, map);
        fbb.finish(root);
        return fbb.dataSegment();
    }


    /// Builds an extension dtype blob over non-nullable I64 storage with empty metadata; a `null`
    /// id omits the field.
    private static MemorySegment extensionDType(String id) {
        return extensionDType(id, true);
    }

    private static MemorySegment extensionDType(String id, boolean withMetadata) {
        var fbb = new FbsBuilder(256);
        int storage = FbsDType.createFbsDType(fbb, FbsType.FbsPrimitive,
                FbsPrimitive.createFbsPrimitive(fbb, FbsPType.I64, false));
        int idOff = id == null ? 0 : fbb.createString(id);
        int metaOff = withMetadata ? FbsExtension.createMetadataVector(fbb, new byte[0]) : 0;
        FbsExtension.startFbsExtension(fbb);
        if (id != null) {
            FbsExtension.addId(fbb, idOff);
        }
        FbsExtension.addStorageDtype(fbb, storage);
        if (withMetadata) {
            FbsExtension.addMetadata(fbb, metaOff);
        }
        int ext = FbsExtension.endFbsExtension(fbb);
        int root = FbsDType.createFbsDType(fbb, FbsType.FbsExtension, ext);
        fbb.finish(root);
        return fbb.dataSegment();
    }

    private static MemorySegment footerWithArraySpec(String arraySpec) {
        var fbb = new FbsBuilder(256);
        int asv = FbsFooter.createArraySpecsVector(fbb, new int[]{
                FbsArraySpec.createFbsArraySpec(fbb, fbb.createString(arraySpec))});
        int lsv = FbsFooter.createLayoutSpecsVector(fbb, new int[]{
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.flat"))});
        FbsFooter.startSegmentSpecsVector(fbb, 0);
        int ssv = fbb.endVector();
        int footOff = FbsFooter.createFbsFooter(fbb, asv, lsv, ssv, 0, 0);
        fbb.finish(footOff);
        return fbb.dataSegment();
    }

    /// Builds a struct dtype blob with the given field names and `dtypeCount` null-typed fields.
    private static MemorySegment structDType(String[] names, int dtypeCount) {
        var fbb = new FbsBuilder(256);
        int[] fieldOffsets = new int[dtypeCount];
        for (int i = 0; i < dtypeCount; i++) {
            int nul = FbsNull.createFbsNull(fbb);
            fieldOffsets[i] = FbsDType.createFbsDType(fbb, FbsType.FbsNull, nul);
        }
        int[] nameOffsets = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            nameOffsets[i] = fbb.createString(names[i]);
        }
        int namesVec = FbsStruct.createNamesVector(fbb, nameOffsets);
        int dtypesVec = FbsStruct.createDtypesVector(fbb, fieldOffsets);
        int struct = FbsStruct.createFbsStruct(fbb, namesVec, dtypesVec, false);
        int root = FbsDType.createFbsDType(fbb, FbsType.FbsStruct, struct);
        fbb.finish(root);
        return fbb.dataSegment();
    }

    /// A 0-field struct dtype whose names/dtypes vectors are written empty or left out entirely
    /// (a zero offset omits the field).
    private static MemorySegment structDType(boolean withNames, boolean withDtypes) {
        var fbb = new FbsBuilder(256);
        int namesVec = withNames ? FbsStruct.createNamesVector(fbb, new int[0]) : 0;
        int dtypesVec = withDtypes ? FbsStruct.createDtypesVector(fbb, new int[0]) : 0;
        int struct = FbsStruct.createFbsStruct(fbb, namesVec, dtypesVec, false);
        int root = FbsDType.createFbsDType(fbb, FbsType.FbsStruct, struct);
        fbb.finish(root);
        return fbb.dataSegment();
    }

    private static MemorySegment minimalFooter() {
        var fbb = new FbsBuilder(256);
        int asv = FbsFooter.createArraySpecsVector(fbb, new int[]{
                FbsArraySpec.createFbsArraySpec(fbb, fbb.createString("vortex.primitive"))});
        int lsv = FbsFooter.createLayoutSpecsVector(fbb, new int[]{
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.flat"))});
        FbsFooter.startSegmentSpecsVector(fbb, 0);
        int ssv = fbb.endVector();
        int footOff = FbsFooter.createFbsFooter(fbb, asv, lsv, ssv, 0, 0);
        fbb.finish(footOff);
        return fbb.dataSegment();
    }

    /// A footer declaring layout ids 0 = `vortex.flat`, 1 = `vortex.struct`.
    private static MemorySegment flatAndStructFooter() {
        var fbb = new FbsBuilder(256);
        int asv = FbsFooter.createArraySpecsVector(fbb, new int[]{
                FbsArraySpec.createFbsArraySpec(fbb, fbb.createString("vortex.primitive"))});
        int lsv = FbsFooter.createLayoutSpecsVector(fbb, new int[]{
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.flat")),
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.struct"))});
        FbsFooter.startSegmentSpecsVector(fbb, 0);
        int ssv = fbb.endVector();
        int footOff = FbsFooter.createFbsFooter(fbb, asv, lsv, ssv, 0, 0);
        fbb.finish(footOff);
        return fbb.dataSegment();
    }

    /// A struct layout (id 1 in [#flatAndStructFooter()]) over `children` flat layouts.
    private static MemorySegment structLayout(int children) {
        var fbb = new FbsBuilder(256);
        int[] flats = new int[children];
        for (int i = 0; i < children; i++) {
            int segV = FbsLayout.createSegmentsVector(fbb, new long[]{0});
            flats[i] = FbsLayout.createFbsLayout(fbb, 0, 1L, 0, 0, segV);
        }
        int childV = FbsLayout.createChildrenVector(fbb, flats);
        int off = FbsLayout.createFbsLayout(fbb, 1, 1L, 0, childV, 0);
        FbsLayout.finishFbsLayoutBuffer(fbb, off);
        return fbb.dataSegment();
    }

    /// A footer declaring layout ids 0 = `vortex.flat`, 1 = `vortex.dict`, 2 = `vortex.chunked`.
    private static MemorySegment flatAndDictFooter() {
        var fbb = new FbsBuilder(256);
        int asv = FbsFooter.createArraySpecsVector(fbb, new int[]{
                FbsArraySpec.createFbsArraySpec(fbb, fbb.createString("vortex.primitive"))});
        int lsv = FbsFooter.createLayoutSpecsVector(fbb, new int[]{
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.flat")),
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.dict")),
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.chunked"))});
        FbsFooter.startSegmentSpecsVector(fbb, 0);
        int ssv = fbb.endVector();
        int footOff = FbsFooter.createFbsFooter(fbb, asv, lsv, ssv, 0, 0);
        fbb.finish(footOff);
        return fbb.dataSegment();
    }

    /// A one-row dict layout (id 1 in [#flatAndDictFooter()]) with `metadata` over `children` flats.
    private static MemorySegment dictLayout(byte[] metadata, int children) {
        var fbb = new FbsBuilder(256);
        int[] flats = new int[children];
        for (int i = 0; i < children; i++) {
            int segV = FbsLayout.createSegmentsVector(fbb, new long[]{0});
            flats[i] = FbsLayout.createFbsLayout(fbb, 0, 1L, 0, 0, segV);
        }
        int childV = FbsLayout.createChildrenVector(fbb, flats);
        int metaV = metadata.length == 0 ? 0 : FbsLayout.createMetadataVector(fbb, metadata);
        int off = FbsLayout.createFbsLayout(fbb, 1, 1L, metaV, childV, 0);
        FbsLayout.finishFbsLayoutBuffer(fbb, off);
        return fbb.dataSegment();
    }

    /// A one-row chunked layout (id 2) over one dict layout with `metadata` and two flats.
    private static MemorySegment chunkedOverDictLayout(byte[] metadata) {
        var fbb = new FbsBuilder(256);
        int[] flats = new int[2];
        for (int i = 0; i < 2; i++) {
            int segV = FbsLayout.createSegmentsVector(fbb, new long[]{0});
            flats[i] = FbsLayout.createFbsLayout(fbb, 0, 1L, 0, 0, segV);
        }
        int dictChildV = FbsLayout.createChildrenVector(fbb, flats);
        int metaV = FbsLayout.createMetadataVector(fbb, metadata);
        int dict = FbsLayout.createFbsLayout(fbb, 1, 1L, metaV, dictChildV, 0);
        int chunkedChildV = FbsLayout.createChildrenVector(fbb, new int[]{dict});
        int off = FbsLayout.createFbsLayout(fbb, 2, 1L, 0, chunkedChildV, 0);
        FbsLayout.finishFbsLayoutBuffer(fbb, off);
        return fbb.dataSegment();
    }

    private static MemorySegment primitiveDType(boolean nullable) {
        var fbb = new FbsBuilder(64);
        int root = FbsDType.createFbsDType(fbb, FbsType.FbsPrimitive,
                FbsPrimitive.createFbsPrimitive(fbb, FbsPType.I32, nullable));
        fbb.finish(root);
        return fbb.dataSegment();
    }

    private static MemorySegment flatLayout() {
        var fbb = new FbsBuilder(128);
        int segV = FbsLayout.createSegmentsVector(fbb, new long[]{0});
        int off = FbsLayout.createFbsLayout(fbb, 0, 1L, 0, 0, segV);
        FbsLayout.finishFbsLayoutBuffer(fbb, off);
        return fbb.dataSegment();
    }

    /// A footer declaring layout ids 0 = `vortex.flat`, 1 = `vortex.struct`, 2 = `vortex.chunked`.
    private static MemorySegment flatStructChunkedFooter() {
        var fbb = new FbsBuilder(256);
        int asv = FbsFooter.createArraySpecsVector(fbb, new int[]{
                FbsArraySpec.createFbsArraySpec(fbb, fbb.createString("vortex.primitive"))});
        int lsv = FbsFooter.createLayoutSpecsVector(fbb, new int[]{
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.flat")),
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.struct")),
                FbsLayoutSpec.createFbsLayoutSpec(fbb, fbb.createString("vortex.chunked"))});
        FbsFooter.startSegmentSpecsVector(fbb, 0);
        int ssv = fbb.endVector();
        int footOff = FbsFooter.createFbsFooter(fbb, asv, lsv, ssv, 0, 0);
        fbb.finish(footOff);
        return fbb.dataSegment();
    }

    /// A layout of id `layoutId` (in [#flatStructChunkedFooter()]) claiming `parentRows` over one
    /// flat per entry of `childRows`, each claiming that many rows.
    private static MemorySegment parentOverFlats(int layoutId, long parentRows, long[] childRows) {
        var fbb = new FbsBuilder(256);
        int[] flats = new int[childRows.length];
        for (int i = 0; i < childRows.length; i++) {
            int segV = FbsLayout.createSegmentsVector(fbb, new long[]{0});
            flats[i] = FbsLayout.createFbsLayout(fbb, 0, childRows[i], 0, 0, segV);
        }
        int childV = FbsLayout.createChildrenVector(fbb, flats);
        int off = FbsLayout.createFbsLayout(fbb, layoutId, parentRows, 0, childV, 0);
        FbsLayout.finishFbsLayoutBuffer(fbb, off);
        return fbb.dataSegment();
    }
}
