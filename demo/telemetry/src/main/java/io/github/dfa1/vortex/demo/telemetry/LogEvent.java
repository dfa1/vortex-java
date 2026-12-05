package io.github.dfa1.vortex.demo.telemetry;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/// One structured log line, which doubles as one request's telemetry (`status`, `latency_ms`).
///
/// The text wire format is [logfmt](https://brandur.org/logfmt), the `key=value` structured-log
/// format of Heroku, Grafana Loki and Go's `log/slog` text handler:
///
/// ```
/// ts=1764950400000 service=checkout level=ERROR trace_id=4bf92f35 status=500 latency_ms=812 msg="card declined" region=eu
/// ```
///
/// Keys beyond the fixed columns are kept, not dropped: they land in `attributes`, itself a
/// logfmt fragment (`region=eu user.id=42`), the same way OTLP attributes do ([OtlpLogs]).
///
/// @param ts         epoch milliseconds
/// @param service    emitting service
/// @param level      `DEBUG`, `INFO`, `WARN` or `ERROR`
/// @param traceId    request trace id
/// @param status     HTTP status of the request
/// @param latencyMs  request latency
/// @param msg        free-text message
/// @param attributes every other key, as logfmt; empty when there are none
record LogEvent(long ts, String service, String level, String traceId, int status, long latencyMs, String msg,
        String attributes) {

    private static final Set<String> COLUMNS =
            Set.of("ts", "service", "level", "trace_id", "status", "latency_ms", "msg");

    /// An event with no extra attributes.
    LogEvent(long ts, String service, String level, String traceId, int status, long latencyMs, String msg) {
        this(ts, service, level, traceId, status, latencyMs, msg, "");
    }

    /// Parses one logfmt line; a missing `ts` takes `now`, other missing keys take a neutral value.
    static LogEvent parse(String line, long now) {
        Map<String, String> kv = new LinkedHashMap<>();
        int i = 0;
        int n = line.length();
        while (i < n) {
            while (i < n && line.charAt(i) == ' ') {
                i++;
            }
            int eq = line.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = line.substring(i, eq);
            i = eq + 1;
            StringBuilder value = new StringBuilder();
            if (i < n && line.charAt(i) == '"') {
                i++;
                while (i < n && line.charAt(i) != '"') {
                    char c = line.charAt(i++);
                    if (c == '\\' && i < n) {
                        c = line.charAt(i++);
                        if (c == 'n') {
                            c = '\n';
                        } else if (c == 'r') {
                            c = '\r';
                        }
                    }
                    value.append(c);
                }
                i++;
            } else {
                while (i < n && line.charAt(i) != ' ') {
                    value.append(line.charAt(i++));
                }
            }
            kv.put(key, value.toString());
        }
        StringBuilder attributes = new StringBuilder();
        kv.forEach((key, value) -> {
            if (!COLUMNS.contains(key)) {
                appendPair(attributes, key, value);
            }
        });
        return new LogEvent(
                Long.parseLong(kv.getOrDefault("ts", Long.toString(now))),
                kv.getOrDefault("service", "unknown"),
                kv.getOrDefault("level", "INFO"),
                kv.getOrDefault("trace_id", ""),
                Integer.parseInt(kv.getOrDefault("status", "0")),
                Long.parseLong(kv.getOrDefault("latency_ms", "0")),
                kv.getOrDefault("msg", ""),
                attributes.toString());
    }

    /// Formats this event back to one logfmt line, which [#parse(String, long)] turns back into
    /// an equal event: it is also the WAL record, so a newline in a stack trace, or a space in an
    /// OTLP `service.name`, must neither split the line nor shift a value into another key.
    String format() {
        String line = "ts=" + ts + " service=" + quote(service, false) + " level=" + quote(level, false)
                + " trace_id=" + quote(traceId, false) + " status=" + status + " latency_ms=" + latencyMs
                + " msg=" + quote(msg, true);
        if (attributes.isEmpty()) {
            return line;
        }
        return line + " " + attributes;
    }

    /// Appends ` key=value` to a logfmt fragment, quoting the value when it needs it. logfmt has
    /// no quoted keys, so a key's separators (space, `=`, `"`, line breaks) become `_`.
    static void appendPair(StringBuilder fragment, String key, String value) {
        if (!fragment.isEmpty()) {
            fragment.append(' ');
        }
        fragment.append(key.replaceAll("[ =\"\\r\\n]", "_")).append('=').append(quote(value, false));
    }

    private static String quote(String value, boolean always) {
        boolean needed = always || value.isEmpty()
                || value.chars().anyMatch(c -> c == ' ' || c == '"' || c == '=' || c == '\\' || c == '\n' || c == '\r');
        if (!needed) {
            return value;
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }
}
