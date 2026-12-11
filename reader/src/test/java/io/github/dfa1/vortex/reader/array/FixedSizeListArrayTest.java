package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import org.junit.jupiter.api.Test;

import java.lang.foreign.MemorySegment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FixedSizeListArrayTest {

    @Test
    void getBytes_readsARowOfAListOfU8() {
        // Given — two rows of three bytes
        FixedSizeListArray sut = list(DTypes.U8, (byte) 1, (byte) 2, (byte) 3, (byte) 0x80, (byte) 0, (byte) 0xff);

        // When
        byte[] result = sut.getBytes(1);

        // Then
        assertThat(result).isEqualTo(new byte[]{(byte) 0x80, 0, (byte) 0xff});
        assertThat(sut.isByteList()).isTrue();
    }

    /// A list of i8 is not a byte string: Rust orders it element by element, signed, so it does not
    /// take the unsigned byte order of a uuid's storage.
    @Test
    void getBytes_listOfI8_throws() {
        // Given
        FixedSizeListArray sut = list(DTypes.I8, (byte) 1, (byte) 2, (byte) 3);

        // When / Then
        assertThat(sut.isByteList()).isFalse();
        assertThatThrownBy(() -> sut.getBytes(0)).isInstanceOf(VortexException.class);
    }

    private static FixedSizeListArray list(DType element, byte... bytes) {
        ByteArray elements = new MaterializedByteArray(element, bytes.length, MemorySegment.ofArray(bytes));
        return new FixedSizeListArray(new DType.FixedSizeList(element, 3, false), bytes.length / 3, elements);
    }
}
