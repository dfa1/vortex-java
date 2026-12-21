package io.github.dfa1.vortex.core.error;

import io.github.dfa1.vortex.core.model.EncodingId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

// Messages embed strings from untrusted files and reach logs and terminals (#495).
class VortexExceptionTest {

    private static final int MAX = VortexException.MAX_MESSAGE_LENGTH;

    @Test
    void keepsAPrintableMessageAsIs() {
        // Given: non-ASCII but printable text, as a field name may legally hold
        String message = "unknown column: café — 🚀 C:\\data\\u000A";

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isSameAs(message);
    }

    static Stream<Arguments> unsafeCharacters() {
        return Stream.of(
                Arguments.of("\n", "<U+000A>"), // log-line injection
                Arguments.of("\u001B", "<U+001B>"), // ANSI escape
                Arguments.of("\0", "<U+0000>"),
                Arguments.of("\u202E", "<U+202E>"), // right-to-left override: passes isISOControl
                Arguments.of("\u200B", "<U+200B>"), // zero-width space
                Arguments.of("\u2028", "<U+2028>"), // line separator: a line break to log viewers
                Arguments.of("\u2029", "<U+2029>"), // paragraph separator
                Arguments.of(Character.toString(0xE0041), "<U+E0041>"), // tag character: its surrogates are not FORMAT
                Arguments.of("\uD800", "<U+D800>")); // lone surrogate: malformed UTF-16
    }

    @ParameterizedTest
    @MethodSource("unsafeCharacters")
    void escapesUnsafeCharacters(String unsafe, String escaped) {
        // Given
        String message = "unknown column: a" + unsafe + "b";

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isEqualTo("unknown column: a" + escaped + "b");
    }

    @Test
    void escapesTheEncodingAttributedAndCausedVariantsToo() {
        // Given
        var cause = new IllegalStateException();

        // When
        VortexException withEncoding = new VortexException(EncodingId.VORTEX_ALP, "x\ny");
        VortexException withCause = new VortexException("x\ny", cause);
        VortexException withBoth = new VortexException(EncodingId.VORTEX_ALP, "x\ny", cause);

        // Then
        assertThat(withEncoding.getMessage()).isEqualTo("vortex.alp: x<U+000A>y");
        assertThat(withCause.getMessage()).isEqualTo("x<U+000A>y");
        assertThat(withBoth.getMessage()).isEqualTo("vortex.alp: x<U+000A>y");
        assertThat(withBoth.getCause()).isSameAs(cause);
    }

    @Test
    void keepsAMessageOfExactlyTheMaximumLength() {
        // Given
        String message = "a".repeat(MAX);

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isSameAs(message);
    }

    @Test
    void cutsALongerMessage() {
        // Given: a multi-megabyte id would otherwise land whole in a log or metric label
        String message = "a".repeat(MAX + 1);

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isEqualTo("a".repeat(MAX) + "…");
    }

    @Test
    void capsTheEscapedOutputNotTheInput() {
        // Given: each newline escapes to 8 chars, so capping the input would allow an 8x message
        String message = "\n".repeat(MAX);

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isEqualTo("<U+000A>".repeat(MAX / 8) + "…");
    }

    @Test
    void neverSplitsASurrogatePairWhenCutting() {
        // Given: an emoji straddling the cut, whose lone high surrogate would be malformed UTF-16
        String message = "a".repeat(MAX - 1) + "🚀" + "tail";

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isEqualTo("a".repeat(MAX - 1) + "🚀…");
    }

    @Test
    void keepsANullMessage() {
        // Given
        String message = null;

        // When
        VortexException result = new VortexException(message);

        // Then
        assertThat(result.getMessage()).isNull();
    }
}
