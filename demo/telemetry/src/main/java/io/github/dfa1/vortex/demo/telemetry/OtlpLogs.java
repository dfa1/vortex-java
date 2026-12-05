package io.github.dfa1.vortex.demo.telemetry;

import com.google.protobuf.ByteString;
import com.google.protobuf.TextFormat;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/// Maps an OTLP logs export ([OpenTelemetry log data model](https://opentelemetry.io/docs/specs/otel/logs/data-model/))
/// onto [LogEvent] rows:
///
/// | column       | from                                                                 |
/// |--------------|----------------------------------------------------------------------|
/// | `ts`         | `time_unix_nano`, else `observed_time_unix_nano`, else now (to ms)   |
/// | `service`    | resource attribute `service.name`                                    |
/// | `level`      | `severity_text`, else the `severity_number` range's name             |
/// | `trace_id`   | `trace_id`, as hex                                                   |
/// | `status`     | attribute `http.response.status_code`                                |
/// | `latency_ms` | attribute `latency_ms`                                               |
/// | `msg`        | `body`                                                               |
/// | `attributes` | every other record and resource attribute, as logfmt                 |
final class OtlpLogs {

    static final String SERVICE_NAME = "service.name";
    static final String STATUS_CODE = "http.response.status_code";
    static final String LATENCY_MS = "latency_ms";

    private static final TextFormat.Printer ONE_LINE = TextFormat.printer().emittingSingleLine(true);

    private OtlpLogs() {
    }

    static List<LogEvent> toEvents(ExportLogsServiceRequest request, long nowMillis) {
        List<LogEvent> events = new ArrayList<>();
        for (ResourceLogs resourceLogs : request.getResourceLogsList()) {
            String service = "unknown";
            StringBuilder resourceAttributes = new StringBuilder();
            for (KeyValue kv : resourceLogs.getResource().getAttributesList()) {
                if (kv.getKey().equals(SERVICE_NAME)) {
                    service = text(kv.getValue());
                } else {
                    LogEvent.appendPair(resourceAttributes, kv.getKey(), text(kv.getValue()));
                }
            }
            for (ScopeLogs scopeLogs : resourceLogs.getScopeLogsList()) {
                for (LogRecord log : scopeLogs.getLogRecordsList()) {
                    events.add(toEvent(log, service, resourceAttributes, nowMillis));
                }
            }
        }
        return events;
    }

    private static LogEvent toEvent(LogRecord log, String service, CharSequence resourceAttributes, long nowMillis) {
        long nanos = log.getTimeUnixNano() != 0 ? log.getTimeUnixNano() : log.getObservedTimeUnixNano();
        long ts = nanos != 0 ? nanos / 1_000_000 : nowMillis;
        int status = 0;
        long latency = 0;
        StringBuilder attributes = new StringBuilder();
        for (KeyValue kv : log.getAttributesList()) {
            switch (kv.getKey()) {
                case STATUS_CODE -> status = (int) kv.getValue().getIntValue();
                case LATENCY_MS -> latency = kv.getValue().getIntValue();
                default -> LogEvent.appendPair(attributes, kv.getKey(), text(kv.getValue()));
            }
        }
        if (!resourceAttributes.isEmpty()) {
            attributes.append(attributes.isEmpty() ? "" : " ").append(resourceAttributes);
        }
        return new LogEvent(ts, service, level(log), hex(log.getTraceId()), status, latency, text(log.getBody()),
                attributes.toString());
    }

    /// The severity text when set, else the name of the `severity_number` range it falls in.
    static String level(LogRecord log) {
        if (!log.getSeverityText().isEmpty()) {
            return log.getSeverityText();
        }
        int number = log.getSeverityNumberValue();
        if (number >= 21) {
            return "FATAL";
        }
        if (number >= 17) {
            return "ERROR";
        }
        if (number >= 13) {
            return "WARN";
        }
        if (number >= 9 || number == 0) {
            return "INFO";
        }
        if (number >= 5) {
            return "DEBUG";
        }
        return "TRACE";
    }

    private static String text(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case BOOL_VALUE -> Boolean.toString(value.getBoolValue());
            case INT_VALUE -> Long.toString(value.getIntValue());
            case DOUBLE_VALUE -> Double.toString(value.getDoubleValue());
            case BYTES_VALUE -> hex(value.getBytesValue());
            case VALUE_NOT_SET -> "";
            // arrays and nested maps: kept whole in protobuf's one-line text form
            default -> ONE_LINE.printToString(value);
        };
    }

    private static String hex(ByteString bytes) {
        return HexFormat.of().formatHex(bytes.toByteArray());
    }
}
