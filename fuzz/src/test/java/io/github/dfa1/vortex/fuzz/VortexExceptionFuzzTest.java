package io.github.dfa1.vortex.fuzz;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import io.github.dfa1.vortex.core.error.VortexException;
import org.junit.jupiter.api.Tag;

/// [VortexException] message sanitization (#495): whatever text a crafted file smuggles into a
/// message, the message reaching a log or terminal holds no control, format, line or paragraph
/// separator or lone surrogate code point, and stays near 1024 characters. The oracle is a Unicode
/// category regex, written independently of the constructor's own predicate.
/// [VortexReaderFuzzTest], [VortexHttpReaderFuzzTest] and [ArrayWalker] check every exception they
/// catch through [#assertSafeMessage], so the property also holds for messages built from real
/// file-derived strings.
@Tag("fuzz")
class VortexExceptionFuzzTest {

    // \p{Cs} matches only an unpaired surrogate: java.util.regex walks code points.
    private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}]");
    // The cap is checked before each code point is appended: one last escape (`<U+10FFFF>`, 10
    // chars) may cross it, then the `…`.
    private static final int MAX_LENGTH = 1024 + 10 + 1;

    @FuzzTest
    void messageIsSafe(FuzzedDataProvider data) {
        // Given: arbitrary UTF-16, lone surrogates included, sometimes past the cap
        String message = data.consumeRemainingAsString();

        // When
        VortexException result = new VortexException(message);

        // Then
        assertSafeMessage(result);
        if (message.length() <= 1024 && !UNSAFE.matcher(message).find()) {
            assertSame(message, result.getMessage(), "a clean message is kept as is");
        }
    }

    /// Asserts `e`'s message is safe to log: no unsafe code point and a bounded length.
    ///
    /// @param e the exception a target caught
    static void assertSafeMessage(VortexException e) {
        String message = e.getMessage();
        if (message == null) {
            return;
        }
        assertFalse(UNSAFE.matcher(message).find(), () -> "unsafe code point in: " + message);
        assertTrue(message.length() <= MAX_LENGTH, () -> "message of " + message.length() + " chars");
    }
}
