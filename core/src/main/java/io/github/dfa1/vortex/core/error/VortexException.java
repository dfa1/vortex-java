package io.github.dfa1.vortex.core.error;

import io.github.dfa1.vortex.core.model.EncodingId;

import java.io.Serial;
import java.util.Optional;

/// Unrecoverable Vortex error: malformed file, unsupported feature, or encoding failure.
///
/// **Non-recoverable contract:** once thrown, the underlying file or stream is
/// in an indeterminate state. Callers must propagate this exception — do not catch-and-swallow,
/// do not retry on the same input. The correct response is to abort the read, surface the error,
/// and close the `VortexFile`.
///
/// Carries an optional [EncodingId] for diagnostic attribution; it is not intended
/// for recovery logic.
///
/// **Safe messages:** messages embed strings read from untrusted files (ids, field names,
/// timezones), and end up in logs, terminals and metric labels. So every constructor makes the
/// message safe to print: ISO control characters (newlines, ANSI escapes), Unicode format
/// characters (bidi overrides, zero-width and tag characters), line and paragraph separators and
/// lone surrogates become `<U+XXXX>` (a newline reads `<U+000A>`), and a message is cut at about
/// 1024 characters, ending in `…`. Only this exception's own message is covered: a wrapped cause
/// keeps its message as its thrower built it.
public final class VortexException extends RuntimeException {

    // Long enough for a wide struct's dtype in a message, short enough for a metric label.
    static final int MAX_MESSAGE_LENGTH = 1024;

    @Serial
    private static final long serialVersionUID = 1L;

    /// The encoding that raised this exception, or `null` if not attributed to a specific encoding.
    private final EncodingId encodingId;

    /// Creates a `VortexException` with the given message and no associated encoding.
    ///
    /// @param message human-readable error description
    public VortexException(String message) {
        super(safe(message));
        this.encodingId = null;
    }

    /// Creates a `VortexException` with the given message and cause, and no associated encoding.
    ///
    /// @param message human-readable error description
    /// @param cause   the underlying cause
    public VortexException(String message, Throwable cause) {
        super(safe(message), cause);
        this.encodingId = null;
    }

    /// Creates a `VortexException` attributed to the given encoding.
    ///
    /// @param encodingId encoding responsible for this error
    /// @param message    human-readable error description (prefixed with the encoding id)
    public VortexException(EncodingId encodingId, String message) {
        super(safe(prefix(encodingId) + message));
        this.encodingId = encodingId;
    }

    /// Creates a `VortexException` attributed to the given encoding, with a cause.
    ///
    /// @param encodingId encoding responsible for this error
    /// @param message    human-readable error description (prefixed with the encoding id)
    /// @param cause      the underlying cause
    public VortexException(EncodingId encodingId, String message, Throwable cause) {
        super(safe(prefix(encodingId) + message), cause);
        this.encodingId = encodingId;
    }

    private static String prefix(EncodingId encodingId) {
        return encodingId == null ? "" : encodingId.id() + ": ";
    }

    // One chokepoint for every throw site (#495): the file-derived strings are checked for control
    // characters where they are parsed, but not for format characters or length, and messages
    // also embed composites (a dtype's field names, a timezone) no parser validates.
    // Walks code points, not chars: a supplementary format character (the U+E0000 tag block, used
    // to hide text) is two surrogates whose type is SURROGATE, never FORMAT. Whole code points also
    // mean a cut never splits an emoji. The cap applies to the output, so escaping cannot grow it.
    private static String safe(String message) {
        if (message == null
                || message.length() <= MAX_MESSAGE_LENGTH && message.codePoints().noneMatch(VortexException::isUnsafe)) {
            return message;
        }
        var sb = new StringBuilder();
        int i = 0;
        while (i < message.length() && sb.length() < MAX_MESSAGE_LENGTH) {
            int cp = message.codePointAt(i);
            if (isUnsafe(cp)) {
                sb.append("<U+%04X>".formatted(cp));
            } else {
                sb.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        if (i < message.length()) {
            sb.append('…');
        }
        return sb.toString();
    }

    // Line and paragraph separators break lines in log viewers and JSON UIs; a lone surrogate is
    // malformed UTF-16 that some sinks reject or mangle.
    private static boolean isUnsafe(int cp) {
        if (Character.isISOControl(cp)) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SURROGATE;
    }

    /// Returns the encoding that raised this exception, if known.
    ///
    /// @return an [Optional] containing the [EncodingId], or empty if not attributed
    public Optional<EncodingId> encodingId() {
        return Optional.ofNullable(encodingId);
    }
}
