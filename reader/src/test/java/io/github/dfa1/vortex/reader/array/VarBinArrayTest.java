package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.PType;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VarBinArrayTest {

    private static final DType UTF8 = DTypes.UTF8;

    private static VarBinOffsetArray of(String... values) {
        byte[] allBytes = String.join("", values).getBytes(StandardCharsets.UTF_8);
        MemorySegment bytes = MemorySegment.ofArray(allBytes);

        int[] offs = new int[values.length + 1];
        for (int i = 0; i < values.length; i++) {
            offs[i + 1] = offs[i] + values[i].getBytes(StandardCharsets.UTF_8).length;
        }
        ByteBuffer bb = ByteBuffer.allocate(offs.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int o : offs) {
            bb.putInt(o);
        }
        MemorySegment offsetsSeg = MemorySegment.ofArray(bb.array());
        return new VarBinOffsetArray(UTF8, values.length, bytes, offsetsSeg, PType.I32);
    }

    /// `U32` offsets reach past 2 GiB once the data buffer does, as in Rust-written files (#633).
    @Nested
    class U32Offsets {

        @Test
        @SuppressWarnings("restricted") // reinterpret sizes a segment over no memory; never read
        void getByteLength_offsetsPastTwoGibibytes_readUnsigned() {
            // Given — offsets straddling 2^31; only the data buffer's size is read, so it is a
            // 3 GiB view over no memory rather than an allocation (reading its bytes would crash
            // the JVM: keep this to getByteLength)
            long start = Integer.MAX_VALUE - 9L;
            long end = Integer.MAX_VALUE + 11L;
            ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt((int) start).putInt((int) end);
            MemorySegment bytes = MemorySegment.NULL.reinterpret(3L << 30);
            var sut = new VarBinOffsetArray(DTypes.BINARY, 1, bytes, MemorySegment.ofArray(bb.array()), PType.U32);

            // When
            int result = sut.getByteLength(0);

            // Then
            assertThat(result).isEqualTo(20);
        }

        @Test
        void getByteLength_unsignedOffsetPastTheDataBuffer_throwsVortexException() {
            // Given — 0xFFFFFFF0 used to read as negative; unsigned it is ~4 GiB, past a 16-byte buffer
            ByteBuffer bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(0).putInt(0xFFFF_FFF0).putInt(0xFFFF_FFF0);
            MemorySegment bytes = MemorySegment.ofArray(new byte[16]);
            var sut = new VarBinOffsetArray(DTypes.BINARY, 2, bytes, MemorySegment.ofArray(bb.array()), PType.U32);

            // When / Then — the row read and the row-range slice both reject it
            assertThatThrownBy(() -> sut.getByteLength(0))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("out of range");
            assertThatThrownBy(() -> sut.limited(1))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("out of range");
        }
    }

    /// Rust narrows varbin offsets to the smallest integer holding the data buffer's length, so a
    /// Rust-written file carries u8/u16 offsets; read at 64 bits they came back as garbage (#721).
    @Nested
    class OffsetWidths {

        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"U8", "I8", "U16", "I16", "U32", "I32", "U64", "I64"})
        void everyIntegerWidth_readsItsOffsets(PType ptype) {
            // Given — "ab", "", "cde" over offsets 0, 2, 2, 5 at the width of `ptype`
            MemorySegment offsets = MemorySegment.ofArray(new byte[4 * ptype.byteSize()]);
            long[] values = {0, 2, 2, 5};
            for (int i = 0; i < values.length; i++) {
                for (int b = 0; b < ptype.byteSize(); b++) {
                    offsets.set(java.lang.foreign.ValueLayout.JAVA_BYTE, (long) i * ptype.byteSize() + b,
                            (byte) (values[i] >>> (8 * b)));
                }
            }
            var sut = new VarBinOffsetArray(UTF8, 3, MemorySegment.ofArray("abcde".getBytes(StandardCharsets.UTF_8)),
                    offsets, ptype);
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(List.of(sut.getString(0), sut.getString(1), sut.getString(2))).containsExactly("ab", "", "cde");
            assertThat(lengths).containsExactly(2, 0, 3);
            assertThat(sut.limited(2).getString(1)).isEmpty();
        }

        @Test
        void u8OffsetPast127_readsUnsigned() {
            // Given — 200 bytes, the second offset 0xC8 negative as a signed byte
            var sut = new VarBinOffsetArray(DTypes.BINARY, 1, MemorySegment.ofArray(new byte[200]),
                    MemorySegment.ofArray(new byte[]{0, (byte) 200}), PType.U8);

            // When
            int result = sut.getByteLength(0);

            // Then
            assertThat(result).isEqualTo(200);
        }

        @Test
        void floatOffsets_throwVortexException() {
            // Given / When / Then — the offsets ptype comes from untrusted metadata
            assertThatThrownBy(() -> new VarBinOffsetArray(DTypes.BINARY, 0, MemorySegment.NULL,
                    MemorySegment.ofArray(new byte[4]), PType.F32))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("F32");
        }
    }

    @Nested
    class Regular {

        @Test
        void length_returnsElementCount() {
            // Given
            VarBinArray sut = of("a", "bb", "ccc");

            // When / Then
            assertThat(sut.length()).isEqualTo(3L);
        }

        @Test
        void dtype_returnsConstructedDtype() {
            // Given
            VarBinArray sut = of("x");

            // When / Then
            assertThat(sut.dtype()).isEqualTo(UTF8);
        }

        @Test
        void getBytes_returnsCorrectBytes() {
            // Given
            VarBinArray sut = of("hello", "world");

            // When / Then
            assertThat(sut.getString(0)).isEqualTo("hello");
            assertThat(sut.getString(1)).isEqualTo("world");
        }

        @Test
        void getByteLength_returnsCorrectLengths() {
            // Given
            VarBinArray sut = of("hi", "there", "!");

            // When / Then
            assertThat(sut.getByteLength(0)).isEqualTo(2);
            assertThat(sut.getByteLength(1)).isEqualTo(5);
            assertThat(sut.getByteLength(2)).isEqualTo(1);
        }

        @Test
        void forEachByteLength_visitsAllLengths() {
            // Given
            VarBinArray sut = of("ab", "c", "def");
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).containsExactly(2, 1, 3);
        }

        @Test
        void getBytes_emptyString_returnsEmptyArray() {
            // Given
            VarBinArray sut = of("", "x", "");

            // When / Then
            assertThat(sut.getBytes(0)).isEmpty();
            assertThat(sut.getByteLength(0)).isZero();
            assertThat(sut.getByteLength(2)).isZero();
        }

        @Test
        void empty_zeroElements() {
            // Given
            VarBinArray sut = of();

            // When / Then
            assertThat(sut.length()).isZero();
        }

        @Test
        void offsetsPtype_returnsOffsetType() {
            // Given
            VarBinOffsetArray sut = of("a");

            // When / Then
            assertThat(sut.offsetsPtype()).isNotNull();
        }
    }

    @Nested
    class Dict {

        private static VarBinArray ofDict(String[] dictValues, int[] codes) {
            byte[] allBytes = String.join("", dictValues).getBytes(StandardCharsets.UTF_8);
            MemorySegment dictValBytes = MemorySegment.ofArray(allBytes);

            int[] offs = new int[dictValues.length + 1];
            for (int i = 0; i < dictValues.length; i++) {
                offs[i + 1] = offs[i] + dictValues[i].getBytes(StandardCharsets.UTF_8).length;
            }
            MemorySegment dictValOffsets = leInts(offs);

            MemorySegment dictCodes = leInts(codes);

            return VarBinArray.ofDict(UTF8, codes.length,
                    dictValBytes, dictValOffsets, PType.I32,
                    dictCodes, PType.I32);
        }

        private static MemorySegment leInts(int[] values) {
            ByteBuffer bb = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int v : values) {
                bb.putInt(v);
            }
            return MemorySegment.ofArray(bb.array());
        }

        @Test
        void getBytes_resolvesViaDict() {
            // Given — dict=["foo","bar"], codes=[1,0,1]
            VarBinArray sut = ofDict(new String[]{"foo", "bar"}, new int[]{1, 0, 1});

            // When / Then
            assertThat(sut.getString(0)).isEqualTo("bar");
            assertThat(sut.getString(1)).isEqualTo("foo");
            assertThat(sut.getString(2)).isEqualTo("bar");
        }

        /// #551: rows sharing a code share one decoded `String`, so a low-cardinality column
        /// decodes once per dictionary entry instead of once per row.
        @Test
        void getString_sameCode_returnsSameInstance() {
            // Given — rows 0 and 2 both carry code 1
            VarBinArray sut = ofDict(new String[]{"foo", "bar"}, new int[]{1, 0, 1});

            // When
            String result = sut.getString(2);

            // Then
            assertThat(result).isSameAs(sut.getString(0)).isEqualTo("bar");
        }

        /// The cache is bounded by the row count too, so a dictionary larger than the rows (a
        /// shared dictionary over a small chunk) leaves the high codes uncached. Those must still
        /// decode correctly, as a fresh `String` per call.
        @Test
        void getString_codePastCacheBound_decodesPerCall() {
            // Given — 3 entries but 2 rows, so only codes 0 and 1 are cacheable; both rows use code 2
            VarBinArray sut = ofDict(new String[]{"a", "bb", "ccc"}, new int[]{2, 2});

            // When
            String result = sut.getString(1);

            // Then
            assertThat(result).isEqualTo("ccc").isNotSameAs(sut.getString(0));
        }

        /// A code past the dictionary must still fail as malformed input (ADR 0003): the cache
        /// must never turn an out-of-range code into an `ArrayIndexOutOfBoundsException`.
        @Test
        void getString_codeOutsideDictionary_throwsVortexException() {
            // Given — 2 entries, row 1 carries code 5
            VarBinArray sut = ofDict(new String[]{"a", "b"}, new int[]{0, 5, 1});

            // When / Then
            assertThatThrownBy(() -> sut.getString(1))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("out of range");
        }

        @Test
        void getByteLength_resolvesViaDict() {
            // Given — dict=["hi","there"], codes=[0,1,0]
            VarBinArray sut = ofDict(new String[]{"hi", "there"}, new int[]{0, 1, 0});

            // When / Then
            assertThat(sut.getByteLength(0)).isEqualTo(2);
            assertThat(sut.getByteLength(1)).isEqualTo(5);
            assertThat(sut.getByteLength(2)).isEqualTo(2);
        }

        @Test
        void forEachByteLength_resolvesViaDict() {
            // Given
            VarBinArray sut = ofDict(new String[]{"a", "bbb"}, new int[]{1, 0, 1});
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).containsExactly(3, 1, 3);
        }

        /// Exercises the tabulated fast path of `forEachByteLength` (#243, #925) for each
        /// integer codes ptype: the code-ptype switch in `forEachTabulatedByteLength` must
        /// handle U8, U16, U32, I32, I64, and U64 codes without regressing to the per-row
        /// general path. Catches regressions where a new codes ptype is added to the decoder
        /// but not to the fast-path switch.
        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"U8", "U16", "U32", "I32", "I64", "U64"})
        void forEachByteLength_i32Offsets_codesAtNativeWidth(PType codesPtype) {
            // Given — dict=["foo","bar"] with I32 offsets, codes=[1,0,1] at the given ptype
            MemorySegment dictValBytes = MemorySegment.ofArray("foobar".getBytes(StandardCharsets.UTF_8));
            MemorySegment offsets = packOffsets(new int[]{0, 3, 6}, PType.I32);
            MemorySegment codes = packCodes(new long[]{1, 0, 1}, codesPtype);
            VarBinArray sut = VarBinArray.ofDict(UTF8, 3, dictValBytes, offsets, PType.I32, codes, codesPtype);
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).containsExactly(3, 3, 3);
        }

        /// A wide code must not be truncated into the length table (#925): `2^32 + 1` would
        /// alias entry 1 if narrowed to `int` before the range check.
        @ParameterizedTest
        @ValueSource(longs = {(1L << 32) + 1, -1L, Long.MIN_VALUE})
        void forEachByteLength_i64CodeOutsideDictionary_throwsVortexException(long code) {
            // Given — dict=["foo","bar"], row 1 carries the out-of-range I64 code
            MemorySegment dictValBytes = MemorySegment.ofArray("foobar".getBytes(StandardCharsets.UTF_8));
            MemorySegment offsets = packOffsets(new int[]{0, 3, 6}, PType.I32);
            MemorySegment codes = packCodes(new long[]{0, code, 1}, PType.I64);
            VarBinArray sut = VarBinArray.ofDict(UTF8, 3, dictValBytes, offsets, PType.I32, codes, PType.I64);

            // When / Then
            assertThatThrownBy(() -> sut.forEachByteLength(l -> {}))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("at row 1 out of range for 3 value offsets");
        }

        /// A negative I32 code, or a U32 code of `2^31` or more (negative once read as an
        /// `int`), is out of the dictionary and must fail as malformed input.
        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"I32", "U32"})
        void forEachByteLength_negativeIntCode_throwsVortexException(PType codesPtype) {
            // Given — dict=["foo","bar"], row 0 carries 0xFFFFFFFF
            MemorySegment dictValBytes = MemorySegment.ofArray("foobar".getBytes(StandardCharsets.UTF_8));
            MemorySegment offsets = packOffsets(new int[]{0, 3, 6}, PType.I32);
            MemorySegment codes = packCodes(new long[]{0xFFFF_FFFFL, 0}, codesPtype);
            VarBinArray sut = VarBinArray.ofDict(UTF8, 2, dictValBytes, offsets, PType.I32, codes, codesPtype);

            // When / Then
            assertThatThrownBy(() -> sut.forEachByteLength(l -> {}))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("at row 0 out of range");
        }

        /// A dictionary larger than the rows (one shared over a small chunk) is walked per row
        /// instead of tabulated, and must give the same lengths.
        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"I32", "I64"})
        void forEachByteLength_dictionaryLargerThanRows_resolvesViaDict(PType offsetsPtype) {
            // Given — 4 entries, 2 rows
            VarBinArray sut = ofDictWithOffsets(new String[]{"a", "bb", "ccc", "dddd"}, offsetsPtype,
                    new int[]{3, 1});
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).containsExactly(4, 2);
        }

        /// A codes buffer shorter than the row count must fail as malformed input on both the
        /// tabulated and the per-row path.
        @ParameterizedTest
        @ValueSource(ints = {1, 3})
        void forEachByteLength_truncatedCodes_throwsVortexException(int dictSize) {
            // Given — 3 rows declared, 2 U8 codes on the wire, dictSize one-byte entries
            int[] offs = new int[dictSize + 1];
            Arrays.setAll(offs, k -> k);
            MemorySegment offsets = packOffsets(offs, PType.I32);
            MemorySegment codes = MemorySegment.ofArray(new byte[2]);
            VarBinArray sut = VarBinArray.ofDict(UTF8, 3, MemorySegment.ofArray(new byte[dictSize]), offsets,
                    PType.I32, codes, PType.U8);

            // When / Then
            assertThatThrownBy(() -> sut.forEachByteLength(l -> {}))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("holds fewer than 3");
        }

        @Test
        void forEachByteLength_emptyDictionaryNoRows_callsNothing() {
            // Given — no entries (a lone zero offset), no rows
            MemorySegment offsets = packOffsets(new int[]{0}, PType.I32);
            VarBinArray sut = VarBinArray.ofDict(UTF8, 0, MemorySegment.ofArray(new byte[0]), offsets,
                    PType.I32, MemorySegment.ofArray(new byte[0]), PType.U8);
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).isEmpty();
        }

        /// Unsupported codes ptype (e.g. F32) in the tabulated fast path must throw
        /// [VortexException] rather than produce corrupt output or an unchecked exception.
        @Test
        void forEachByteLength_i32Offsets_unsupportedCodesPtype_throws() {
            // Given — codes declared as F32 (not a valid dict-codes ptype)
            MemorySegment dictValBytes = MemorySegment.ofArray("abc".getBytes(StandardCharsets.UTF_8));
            MemorySegment offsets = packOffsets(new int[]{0, 3}, PType.I32);
            MemorySegment codes = MemorySegment.ofArray(new byte[4]);
            VarBinArray sut = VarBinArray.ofDict(UTF8, 1, dictValBytes, offsets, PType.I32, codes, PType.F32);

            // When / Then
            assertThatThrownBy(() -> sut.forEachByteLength(l -> {}))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("unsupported codes ptype");
        }

        /// Exercises the wide-offset general path of `forEachByteLength` (#243): 64-bit value
        /// offsets take the per-row `dictReadOff` branch rather than the I32 fast path.
        @Test
        void forEachByteLength_i64Offsets_resolvesViaDict() {
            // Given — dict=["hi","there"] with I64 offsets, codes=[0,1,0,1]
            VarBinArray sut = ofDictWithOffsets(new String[]{"hi", "there"}, PType.I64,
                    new int[]{0, 1, 0, 1});
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).containsExactly(2, 5, 2, 5);
        }

        /// The dict-value offsets can arrive at any integer width: FSST-decompressed
        /// values carry I32 offsets, legacy dicts use I64, and narrow sequence-encoded
        /// offsets keep their U8/U16 ptype. `dictReadOff` must read each at its true
        /// stride — reading a 4-byte-stride buffer as 8 bytes was the #215 crash.
        @ParameterizedTest
        @EnumSource(value = PType.class, names = {"U8", "I8", "U16", "I16", "I32", "U32", "I64", "U64"})
        void getString_resolvesOffsetsAtTrueWidth(PType offsetsPtype) {
            // Given — dict=["foo","bar"] with offsets [0,3,6] packed at this ptype's width,
            // codes=[1,0,1]. Small offsets fit every width including U8/I8, exercising the
            // exact narrow-ptype shape from uci-magic-gamma-telescope's FSST dict.
            VarBinArray sut = ofDictWithOffsets(new String[]{"foo", "bar"}, offsetsPtype, new int[]{1, 0, 1});

            // When
            String[] result = {sut.getString(0), sut.getString(1), sut.getString(2)};

            // Then
            assertThat(result).containsExactly("bar", "foo", "bar");
            assertThat(sut.getByteLength(0)).isEqualTo(3);
        }

        /// The #215 shape exactly: an I32-width offsets buffer (4-byte stride) mislabeled
        /// with an 8-byte ptype. The read must fail loudly with a helpful [VortexException],
        /// never a bare `IndexOutOfBoundsException` (ADR 0003 bounds discipline).
        @Test
        void getString_widthOvershootsBuffer_throwsVortexException() {
            // Given — 3 offsets packed as I32 (12-byte buffer) but the carrier claims I64.
            // Reading index 1 as 8 bytes needs offset 8..16 against a 12-byte segment.
            MemorySegment dictValBytes = MemorySegment.ofArray("foobar".getBytes(StandardCharsets.UTF_8));
            MemorySegment offsetsI32Width = leInts(new int[]{0, 3, 6});
            MemorySegment codes = leInts(new int[]{1});
            VarBinArray sut = VarBinArray.ofDict(UTF8, 1,
                    dictValBytes, offsetsI32Width, PType.I64, codes, PType.I32);

            // When / Then
            assertThatThrownBy(() -> sut.getString(0))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("out of range");
        }

        private static VarBinArray ofDictWithOffsets(String[] dictValues, PType offsetsPtype, int[] codes) {
            byte[] allBytes = String.join("", dictValues).getBytes(StandardCharsets.UTF_8);
            MemorySegment dictValBytes = MemorySegment.ofArray(allBytes);

            int[] offs = new int[dictValues.length + 1];
            for (int i = 0; i < dictValues.length; i++) {
                offs[i + 1] = offs[i] + dictValues[i].getBytes(StandardCharsets.UTF_8).length;
            }
            MemorySegment dictValOffsets = packOffsets(offs, offsetsPtype);
            MemorySegment dictCodes = leInts(codes);
            return VarBinArray.ofDict(UTF8, codes.length,
                    dictValBytes, dictValOffsets, offsetsPtype, dictCodes, PType.I32);
        }

        private static MemorySegment packCodes(long[] codes, PType ptype) {
            int width = ptype.byteSize();
            ByteBuffer bb = ByteBuffer.allocate(codes.length * width).order(ByteOrder.LITTLE_ENDIAN);
            for (long c : codes) {
                switch (width) {
                    case 1 -> bb.put((byte) c);
                    case 2 -> bb.putShort((short) c);
                    case 4 -> bb.putInt((int) c);
                    default -> bb.putLong(c);
                }
            }
            return MemorySegment.ofArray(bb.array());
        }

        private static MemorySegment packOffsets(int[] offs, PType ptype) {
            int width = ptype.byteSize();
            ByteBuffer bb = ByteBuffer.allocate(offs.length * width).order(ByteOrder.LITTLE_ENDIAN);
            for (int o : offs) {
                switch (width) {
                    case 1 -> bb.put((byte) o);
                    case 2 -> bb.putShort((short) o);
                    case 4 -> bb.putInt(o);
                    default -> bb.putLong(o);
                }
            }
            return MemorySegment.ofArray(bb.array());
        }

    }

    @Nested
    class CompareUnsigned {

        // "é" is 0xC3 0xA9 in UTF-8: negative as a Java byte, so a signed comparison ranks it below 'z'
        private static final String[] VALUES = {"abc", "ab", "abcd", "abé", "", "b"};

        static List<VarBinArray> arrays() {
            int[] codes = {0, 1, 2, 3, 4, 5};
            return List.of(of(VALUES), Dict.ofDict(VALUES, codes),
                    new VarBinSlicedArray(UTF8, VALUES.length, of("x", "abc", "ab", "abcd", "abé", "", "b"), 1));
        }

        @ParameterizedTest
        @MethodSource("arrays")
        void compareUnsigned_agreesWithArraysCompareUnsignedOfGetBytes(VarBinArray sut) {
            // Given — every row against every value: equal, prefix, extension, and a first difference at
            // a byte above 0x7F
            List<Integer> expected = new ArrayList<>();
            List<Integer> result = new ArrayList<>();

            // When
            for (long i = 0; i < sut.length(); i++) {
                for (String other : VALUES) {
                    byte[] otherBytes = other.getBytes(StandardCharsets.UTF_8);
                    result.add(Integer.signum(sut.compareUnsigned(i, otherBytes)));
                    expected.add(Integer.signum(Arrays.compareUnsigned(sut.getBytes(i), otherBytes)));
                }
            }

            // Then
            assertThat(result).isEqualTo(expected);
        }

        @Test
        void compareUnsigned_offsetsPastTheData_throwVortexException() {
            // Given — row 0 claims bytes [0, 99) of a 3-byte buffer
            VarBinArray sut = new VarBinOffsetArray(UTF8, 1, MemorySegment.ofArray("abc".getBytes(StandardCharsets.UTF_8)),
                    MemorySegment.ofArray(new byte[]{0, 0, 0, 0, 99, 0, 0, 0}), PType.I32);

            // When / Then
            assertThatThrownBy(() -> sut.compareUnsigned(0, new byte[]{'a'}))
                    .isInstanceOf(VortexException.class);
        }
    }

    @Nested
    class Constant {

        @Test
        void getString_returnsSameValueForEveryRow() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 5, "hi".getBytes(StandardCharsets.UTF_8));

            // When / Then
            assertThat(sut.getString(0)).isEqualTo("hi");
            assertThat(sut.getString(4)).isEqualTo("hi");
        }

        /// #551: a single-value dictionary collapses to this array, so every row must share one
        /// decoded `String` rather than copy and decode the value per row.
        @Test
        void getString_everyRow_returnsSameInstance() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 3, "café".getBytes(StandardCharsets.UTF_8));

            // When
            String result = sut.getString(2);

            // Then
            assertThat(result).isSameAs(sut.getString(0)).isEqualTo("café");
        }

        @Test
        void getByteLength_returnsConstantLength() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 3, "abc".getBytes(StandardCharsets.UTF_8));

            // When / Then
            assertThat(sut.getByteLength(0)).isEqualTo(3);
            assertThat(sut.getByteLength(2)).isEqualTo(3);
        }

        @Test
        void forEachByteLength_visitsLengthOncePerRow() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 4, "xy".getBytes(StandardCharsets.UTF_8));
            List<Integer> lengths = new ArrayList<>();

            // When
            sut.forEachByteLength(lengths::add);

            // Then
            assertThat(lengths).containsExactly(2, 2, 2, 2);
        }

        /// [VarBinArray#getBytes(long)]'s contract is a copy per call; a shared backing array
        /// broadcast across every row must not let one row's mutation leak into another's.
        @Test
        void getBytes_returnsIndependentCopyEachCall() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 2, "z".getBytes(StandardCharsets.UTF_8));

            // When
            byte[] first = sut.getBytes(0);
            first[0] = (byte) 'Q';

            // Then — mutating the returned copy must not corrupt subsequent reads
            assertThat(sut.getBytes(1)).isEqualTo("z".getBytes(StandardCharsets.UTF_8));
        }

        @Test
        void getString_outOfBoundsIndex_throws() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 2, "v".getBytes(StandardCharsets.UTF_8));

            // When / Then
            assertThatThrownBy(() -> sut.getString(2)).isInstanceOf(IndexOutOfBoundsException.class);
        }

        /// The zero-length constant is the shape `vortex.sparse` produces for a patch-free range
        /// (#340) — `n` empty strings. Every accessor must handle an empty backing array rather
        /// than assume at least one byte.
        @Test
        void emptyValue_readsAsEmptyStringOnEveryRow() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 3, new byte[0]);

            // When / Then
            assertThat(sut.getString(0)).isEmpty();
            assertThat(sut.getBytes(2)).isEmpty();
            assertThat(sut.getByteLength(1)).isZero();
        }

        @Test
        void limited_returnsShorterConstant() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 10, "k".getBytes(StandardCharsets.UTF_8));

            // When
            VarBinArray result = sut.limited(3);

            // Then
            assertThat(result.length()).isEqualTo(3);
            assertThat(result.getString(2)).isEqualTo("k");
        }

        @Test
        void limited_rowsAtOrAboveLength_returnsSameInstance() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 5, "m".getBytes(StandardCharsets.UTF_8));

            // When
            VarBinArray result = sut.limited(5);

            // Then
            assertThat(result).isSameAs(sut);
        }

        @Test
        void bytesSegment_isNull_noContiguousBufferBacksABroadcast() {
            // Given
            VarBinConstantArray sut = new VarBinConstantArray(UTF8, 2, "n".getBytes(StandardCharsets.UTF_8));

            // When / Then
            assertThat(sut.bytesSegment()).isSameAs(MemorySegment.NULL);
            assertThat(sut.segmentIfPresent()).isEmpty();
        }

        /// The general "any VarBinArray -> VarBinOffsetArray" path other decoders (RunEnd's string
        /// expansion, dict/sparse child normalization) rely on must still work for a broadcast
        /// constant, walking it via the typed accessors rather than `bytesSegment()`.
        @Test
        void toOffsetMode_materializesBroadcastIntoRealOffsets() {
            // Given
            VarBinArray sut = new VarBinConstantArray(UTF8, 3, "hey".getBytes(StandardCharsets.UTF_8));

            // When
            VarBinOffsetArray result = VarBinArray.toOffsetMode(sut, Arena.ofAuto());

            // Then
            assertThat(result.length()).isEqualTo(3);
            assertThat(result.getString(0)).isEqualTo("hey");
            assertThat(result.getString(1)).isEqualTo("hey");
            assertThat(result.getString(2)).isEqualTo("hey");
        }
    }
}
