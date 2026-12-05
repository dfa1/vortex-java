package io.github.dfa1.vortex.demo.telemetry;

import com.google.protobuf.ByteString;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.resource.v1.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OtlpLogsTest {

    @Test
    void mapsTheLogDataModelOntoColumnsAndKeepsEveryOtherAttribute() {
        // Given: one record with the mapped attributes, an unmapped one, and an unmapped
        // resource attribute; both unmapped ones must survive in `attributes`
        byte[] traceId = HexFormat.of().parseHex("4bf92f3577b34da6a3ce929d0e0e4736");
        LogRecord log = LogRecord.newBuilder()
                .setTimeUnixNano(1_700_000_000_123_456_789L)
                .setSeverityNumberValue(17)
                .setBody(string("card declined"))
                .setTraceId(ByteString.copyFrom(traceId))
                .addAttributes(kv(OtlpLogs.STATUS_CODE, AnyValue.newBuilder().setIntValue(502).build()))
                .addAttributes(kv(OtlpLogs.LATENCY_MS, AnyValue.newBuilder().setIntValue(812).build()))
                .addAttributes(kv("http.route", string("/api/checkout")))
                .build();
        ExportLogsServiceRequest request = request(log,
                kv(OtlpLogs.SERVICE_NAME, string("payments")), kv("host.name", string("node 7")));

        // When
        List<LogEvent> result = OtlpLogs.toEvents(request, 0);

        // Then
        assertThat(result).containsExactly(new LogEvent(1_700_000_000_123L, "payments", "ERROR",
                "4bf92f3577b34da6a3ce929d0e0e4736", 502, 812, "card declined",
                "http.route=/api/checkout host.name=\"node 7\""));
    }

    @Test
    void recordWithoutTimestampsTakesNow() {
        // Given: both time fields are optional in OTLP
        ExportLogsServiceRequest request = request(LogRecord.newBuilder().setBody(string("hi")).build());

        // When
        List<LogEvent> result = OtlpLogs.toEvents(request, 42);

        // Then: no service.name either, so the documented fallbacks apply
        assertThat(result).containsExactly(new LogEvent(42, "unknown", "INFO", "", 0, 0, "hi"));
    }

    @ParameterizedTest
    @CsvSource({"0, INFO", "1, TRACE", "4, TRACE", "5, DEBUG", "9, INFO", "12, INFO", "13, WARN",
            "17, ERROR", "20, ERROR", "21, FATAL", "24, FATAL"})
    void levelFollowsTheSeverityNumberRanges(int number, String expected) {
        // Given
        LogRecord log = LogRecord.newBuilder().setSeverityNumberValue(number).build();

        // When
        String result = OtlpLogs.level(log);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @Test
    void severityTextWinsOverTheNumber() {
        // Given
        LogRecord log = LogRecord.newBuilder().setSeverityNumberValue(17).setSeverityText("CRIT").build();

        // When
        String result = OtlpLogs.level(log);

        // Then
        assertThat(result).isEqualTo("CRIT");
    }

    private static ExportLogsServiceRequest request(LogRecord log, KeyValue... resourceAttributes) {
        return ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(ResourceLogs.newBuilder()
                        .setResource(Resource.newBuilder().addAllAttributes(List.of(resourceAttributes)))
                        .addScopeLogs(ScopeLogs.newBuilder().addLogRecords(log)))
                .build();
    }

    private static KeyValue kv(String key, AnyValue value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    private static AnyValue string(String value) {
        return AnyValue.newBuilder().setStringValue(value).build();
    }
}
