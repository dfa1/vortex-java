package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoWidenMetadata;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WidenEncodingDecoderTest {

    private static final ReadRegistry REGISTRY = TestRegistry.ofDecoders(
            new WidenEncodingDecoder(), new PrimitiveEncodingDecoder());

    private final WidenEncodingDecoder sut = new WidenEncodingDecoder();

    /// The child holds the values at its narrower width; the result is the parent's ptype, so a
    /// consumer reading an `i64` column gets a [LongArray]. A negative `i8` must sign-extend.
    @Test
    void decode_signedChild_signExtendsToTheParentWidth() {
        // Given — i8 values -1, 0, 127 under an i64 parent
        DecodeContext ctx = ctx(DTypes.I64, ProtoWidenMetadata.ofInteger(PType.I8.ordinal()),
                new byte[]{-1, 0, 127}, 3);

        // When
        Array result = sut.decode(ctx);

        // Then
        LongArray longs = (LongArray) result;
        assertThat(result.dtype()).isEqualTo(DTypes.I64);
        assertThat(new long[]{longs.getLong(0), longs.getLong(1), longs.getLong(2)}).containsExactly(-1L, 0L, 127L);
    }

    @Test
    void decode_unsignedChild_zeroExtendsToTheParentWidth() {
        // Given — u8 255 under a u32 parent
        DecodeContext ctx = ctx(DTypes.U32, ProtoWidenMetadata.ofInteger(PType.U8.ordinal()), new byte[]{(byte) 255}, 1);

        // When
        Array result = sut.decode(ctx);

        // Then
        assertThat(((IntArray) result).getInt(0)).isEqualTo(255);
    }

    @Test
    void decode_childOfOtherSignedness_isRejected() {
        // Given — Rust's validate_dtypes: an i64 parent needs a signed child
        DecodeContext ctx = ctx(DTypes.I64, ProtoWidenMetadata.ofInteger(PType.U8.ordinal()), new byte[]{1}, 1);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("signedness");
    }

    @Test
    void decode_childNotNarrower_isRejected() {
        // Given
        DecodeContext ctx = ctx(DTypes.I8, ProtoWidenMetadata.ofInteger(PType.I8.ordinal()), new byte[]{1}, 1);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("narrower than");
    }

    @Test
    void decode_decimalPrecisionUnderAnIntegerParent_isRejected() {
        // Given
        DecodeContext ctx = ctx(DTypes.I64, ProtoWidenMetadata.ofDecimalPrecision(9), new byte[]{1}, 1);

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("does not match the parent dtype");
    }

    @Test
    void decode_noChild_isRejected() {
        // Given
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_WIDEN,
                MemorySegment.ofArray(ProtoWidenMetadata.ofInteger(PType.I8.ordinal()).encode()), new ArrayNode[0], new int[0]);
        DecodeContext ctx = new DecodeContext(node, DTypes.I64, 1, new MemorySegment[0], REGISTRY, Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx)).isInstanceOf(VortexException.class)
                .hasMessageContaining("at least one child");
    }

    /// A widen node over one 1-byte `vortex.primitive` child holding `values`.
    private static DecodeContext ctx(DType.Primitive parent, ProtoWidenMetadata meta, byte[] values, long rows) {
        ArrayNode child = new ArrayNode(EncodingId.VORTEX_PRIMITIVE, null, new ArrayNode[0], new int[]{0});
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_WIDEN, MemorySegment.ofArray(meta.encode()),
                new ArrayNode[]{child}, new int[0]);
        return new DecodeContext(node, parent, rows, new MemorySegment[]{MemorySegment.ofArray(values)}, REGISTRY,
                Arena.ofAuto());
    }
}
