package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoDecimalBytePartsV2Metadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.DecimalArray;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DecimalBytePartsV2EncodingDecoderTest {

    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(
            new DecimalBytePartsV2EncodingDecoder(), new PrimitiveEncodingDecoder());
    private static final DType.Decimal DECIMAL_38 = new DType.Decimal((byte) 38, (byte) 2, false);
    private static final DType.Decimal DECIMAL_76 = new DType.Decimal((byte) 76, (byte) 0, false);

    private final DecimalBytePartsV2EncodingDecoder sut = new DecimalBytePartsV2EncodingDecoder();

    /// A lower part is unsigned: `-1` as an `i64` MSP and the all-ones lower part make
    /// `-1 * 2^64 + (2^64 - 1) = -1`, which reading the lower part as signed would get wrong.
    @Test
    void decode_oneLowerPart_readsItUnsigned() {
        // Given — rows -0.01 and 2^64 + 5 (as unscaled), at scale 2
        DecodeContext ctx = ctx(DECIMAL_38, PType.I64, new long[]{-1L, 1L}, List.of(PType.U64),
                List.of(new long[]{-1L, 5L}));

        // When
        DecimalArray result = (DecimalArray) sut.decode(ctx);

        // Then
        assertThat(result.getDecimal(0)).isEqualTo(new BigDecimal("-0.01"));
        assertThat(result.getDecimal(1)).isEqualTo(new BigDecimal(BigInteger.ONE.shiftLeft(64).add(BigInteger.valueOf(5)), 2));
    }

    @Test
    void decode_threeLowerParts_placesEachAtItsWindow() {
        // Given — msp 1, lower parts 2, 3, 4: 2^192 + 2 * 2^128 + 3 * 2^64 + 4
        DecodeContext ctx = ctx(DECIMAL_76, PType.I64, new long[]{1L}, List.of(PType.U64, PType.U64, PType.U64),
                List.of(new long[]{2L}, new long[]{3L}, new long[]{4L}));

        // When
        DecimalArray result = (DecimalArray) sut.decode(ctx);

        // Then
        BigInteger expected = BigInteger.ONE.shiftLeft(192).add(BigInteger.TWO.shiftLeft(128))
                .add(BigInteger.valueOf(3).shiftLeft(64)).add(BigInteger.valueOf(4));
        assertThat(result.getDecimal(0)).isEqualTo(new BigDecimal(expected, 0));
    }

    @Test
    void decode_noLowerPart_isRejected() {
        // Given — Rust writes v1 when there are no lower parts
        DecodeContext ctx = ctx(DECIMAL_38, PType.I64, new long[]{1L}, List.of(), List.of());

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("1 to 3 lower parts, got 0");
    }

    @Test
    void decode_moreLowerPartsThanThePrecisionAllows_isRejected() {
        // Given — a decimal(38) value fits an i128: one lower part at most
        DecodeContext ctx = ctx(DECIMAL_38, PType.I64, new long[]{1L}, List.of(PType.U64, PType.U64),
                List.of(new long[]{2L}, new long[]{3L}));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("at most 1 lower parts, got 2");
    }

    @Test
    void decode_signedLowerPart_isRejected() {
        // Given
        DecodeContext ctx = ctx(DECIMAL_38, PType.I64, new long[]{1L}, List.of(PType.I64), List.of(new long[]{2L}));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("lower part 0 ptype must be U64");
    }

    @Test
    void decode_unsignedMsp_isRejected() {
        // Given
        DecodeContext ctx = ctx(DECIMAL_38, PType.U64, new long[]{1L}, List.of(PType.U64), List.of(new long[]{2L}));

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("MSP must have a signed integer dtype");
    }

    @Test
    void decode_missingLowerPartChild_isRejected() {
        // Given — the metadata declares a lower part the node does not carry
        DecodeContext ctx = ctx(DECIMAL_38, PType.I64, new long[]{1L}, List.of(PType.U64), List.of());

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("got 1 children for 1 lower parts");
    }

    /// A v2 node over 8-byte `vortex.primitive` children: the msp, then one child per entry of
    /// `lowerParts`; `lowerPtypes` is what the metadata declares.
    private static DecodeContext ctx(DType.Decimal dtype, PType mspPtype, long[] msp, List<PType> lowerPtypes,
                                     List<long[]> lowerParts) {
        List<MemorySegment> buffers = new ArrayList<>();
        List<ArrayNode> children = new ArrayList<>();
        buffers.add(longs(msp));
        children.add(new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0}));
        for (long[] part : lowerParts) {
            children.add(new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{buffers.size()}));
            buffers.add(longs(part));
        }
        MemorySegment meta = MemorySegment.ofArray(new ProtoDecimalBytePartsV2Metadata(
                ProtoPType.fromValue(mspPtype.ordinal()), lowerPtypes.stream().map(PType::ordinal).toList()).encode());
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_DECIMAL_BYTE_PARTS_V2, meta,
                children.toArray(ArrayNode[]::new), new int[0]);
        return new DecodeContext(node, dtype, msp.length, buffers.toArray(MemorySegment[]::new), REGISTRY,
                Arena.ofAuto());
    }

    private static MemorySegment longs(long[] values) {
        MemorySegment seg = Arena.ofAuto().allocate(Math.max(values.length * 8L, 8), 8);
        for (int i = 0; i < values.length; i++) {
            seg.setAtIndex(ValueLayout.JAVA_LONG_UNALIGNED, i, values[i]);
        }
        return seg;
    }
}
