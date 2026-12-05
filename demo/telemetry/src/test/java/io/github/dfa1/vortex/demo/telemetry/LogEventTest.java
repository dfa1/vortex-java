package io.github.dfa1.vortex.demo.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class LogEventTest {

    @Test
    void logfmtRoundTripsQuotesAndEscapes() {
        // Given
        LogEvent sut = new LogEvent(5, "checkout", "ERROR", "ab", 503, 812, "said \"no\" \\ twice");

        // When
        LogEvent result = LogEvent.parse(sut.format(), 0);

        // Then
        assertThat(result).isEqualTo(sut);
    }

    @ParameterizedTest
    @ValueSource(strings = {"two\nlines", "carriage\r\nreturn", "a space", "a \"quote\"", "k=v", "back\\slash", "",
        "x\nstatus=abc"})
    void everyTextFieldRoundTripsOnOneLine(String text) {
        // Given: format() is also the WAL record; a raw newline split one event into two on
        // replay, and an unquoted space in service shifted the rest into other keys. The last
        // case made the replayed second line fail to parse, so the store never opened again
        LogEvent sut = new LogEvent(5, text, text, text, 500, 9, text, "k=" + text.length());

        // When
        String line = sut.format();
        LogEvent result = LogEvent.parse(line, 0);

        // Then
        assertThat(line).doesNotContain("\n", "\r");
        assertThat(result).isEqualTo(sut);
    }

    @Test
    void attributeKeySeparatorsBecomeUnderscores() {
        // Given: logfmt has no quoted keys, so a space or = in a key would end it early
        StringBuilder sut = new StringBuilder();

        // When
        LogEvent.appendPair(sut, "user id=x", "7");

        // Then
        assertThat(sut).hasToString("user_id_x=7");
    }

    @Test
    void unknownLogfmtKeysAreKeptAsAttributes() {
        // Given: keys beyond the fixed columns, which the first version silently dropped
        String line = "ts=1 service=auth region=eu msg=hi host=\"node 7\"";

        // When
        LogEvent result = LogEvent.parse(line, 0);

        // Then: kept in arrival order, and re-quoted where the value needs it
        assertThat(result.attributes()).isEqualTo("region=eu host=\"node 7\"");
        assertThat(LogEvent.parse(result.format(), 0)).isEqualTo(result);
    }

    @Test
    void missingTimestampTakesNow() {
        // Given
        String line = "service=auth level=WARN msg=hi";

        // When
        LogEvent result = LogEvent.parse(line, 77);

        // Then
        assertThat(result).isEqualTo(new LogEvent(77, "auth", "WARN", "", 0, 0, "hi"));
    }
}
