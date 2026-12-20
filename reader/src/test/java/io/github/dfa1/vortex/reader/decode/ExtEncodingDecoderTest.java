package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExtEncodingDecoderTest {

    /// A node with no storage child read `children()[0]` unguarded, the same shape as the
    /// `vortex.decimal_byte_parts` Jazzer finding, and would have escaped as
    /// `ArrayIndexOutOfBoundsException`.
    @Test
    void decode_noChild_throws() {
        // Given
        DType ext = new DType.Extension(ExtensionId.parse("acme.id"), new DType.Primitive(PType.I32, false),
                OpaqueMetadata.EMPTY, false);
        ArrayNode node = new ArrayNode(EncodingId.VORTEX_EXT, null, new ArrayNode[0], new int[0]);
        var sut = new ExtEncodingDecoder();
        DecodeContext ctx = new DecodeContext(node, ext, 1, new MemorySegment[0], TestRegistry.ofDecoders(sut),
                Arena.ofAuto());

        // When / Then
        assertThatThrownBy(() -> sut.decode(ctx))
                .isInstanceOf(VortexException.class)
                .hasMessageContaining("child index 0 out of bounds for 0 child(ren)");
    }
}
