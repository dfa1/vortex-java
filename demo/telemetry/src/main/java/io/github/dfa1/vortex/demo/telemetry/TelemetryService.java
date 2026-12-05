package io.github.dfa1.vortex.demo.telemetry;

import com.google.protobuf.InvalidProtocolBufferException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/// A log/metrics service whose only storage is a directory of `.vortex` files ([LogStore]).
///
/// ```
/// java -jar vortex-telemetry.jar serve 8080 /tmp/telemetry PT24H   # the service, keeping 24 hours
/// java -jar vortex-telemetry.jar generate http://localhost:8080 2000000   # an hour of fake traffic
/// java -jar vortex-telemetry.jar load http://localhost:8080 PT2M 32       # 2 writers, 1 to 32 readers
/// ```
///
/// Endpoints (times are epoch milliseconds):
///
/// - `POST /v1/logs` — OTLP/HTTP logs (protobuf), the OpenTelemetry endpoint ([OtlpLogs])
/// - `POST /logs` — logfmt lines, one event per line ([LogEvent])
/// - `GET /logs?from=&to=&level=&service=&limit=` — matching log lines, as logfmt
/// - `GET /metrics?from=&to=&step=&service=` — CSV request timeseries: requests, 5xx, latency
/// - `POST /flush` — seal the buffer into a file now instead of waiting for the next roll
/// - `POST /compact` — merge small files now instead of waiting for the next roll
/// - `GET /stats` — files, rows and bytes on disk, WAL bytes, buffered events
///
/// Every [#ROLL_INTERVAL] a background thread seals the buffer, compacts runs of small files
/// ([LogStore#compact()]) and deletes files past the retention ([LogStore#expire(Instant, Duration)]).
/// Ingested events are fsynced to a write-ahead log before `POST /logs` answers, so a restart
/// replays whatever was not sealed yet.
public final class TelemetryService {

    private static final int ROLL_ROWS = 250_000;
    /// Buffered events at which `/v1/logs` stalls writers: four seals' worth, roughly half a GB of heap.
    private static final int STALL_ROWS = 4 * ROLL_ROWS;
    private static final Duration ROLL_INTERVAL = Duration.ofSeconds(10);
    private static final Duration DEFAULT_RETENTION = Duration.ofDays(7);

    private TelemetryService() {
    }

    /// Runs `serve <port> <dir> [retention]` (an ISO-8601 duration, default [#DEFAULT_RETENTION]),
    /// `generate <url> <rows>` or `load <url> <duration> <max readers> [writers rate]` ([LoadTest]).
    ///
    /// @param args command line
    /// @throws Exception on startup or generator failure
    public static void main(String[] args) throws Exception {
        if ((args.length == 3 || args.length == 4) && args[0].equals("serve")) {
            Duration retention = args.length == 4 ? Duration.parse(args[3]) : DEFAULT_RETENTION;
            serve(Integer.parseInt(args[1]), Path.of(args[2]), retention);
        } else if (args.length == 3 && args[0].equals("generate")) {
            generate(URI.create(args[1]), Integer.parseInt(args[2]));
        } else if (args.length == 4 && args[0].equals("load")) {
            LoadTest.run(URI.create(args[1]), Duration.parse(args[2]), Integer.parseInt(args[3]),
                    LoadTest.DEFAULT_WRITERS, LoadTest.DEFAULT_RATE);
        } else if (args.length == 6 && args[0].equals("load")) {
            LoadTest.run(URI.create(args[1]), Duration.parse(args[2]), Integer.parseInt(args[3]),
                    Integer.parseInt(args[4]), Integer.parseInt(args[5]));
        } else {
            System.err.println("usage: serve <port> <dir> [retention, e.g. PT24H] | generate <url> <rows>"
                    + " | load <url> <duration, e.g. PT2M> <max readers> [writers events/s-per-writer]");
            System.exit(2);
        }
    }

    static HttpServer serve(int port, Path dir, Duration retention) throws IOException {
        Files.createDirectories(dir);
        LogStore store = LogStore.open(dir);
        if (store.buffered() > 0) {
            System.out.printf("replayed %,d buffered event(s) from the write-ahead log%n", store.buffered());
        }
        // daemons: the HTTP server's own thread keeps the process up, and a stopped server (tests) ends it
        ScheduledExecutorService roller = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
        // RocksDB's background flush: a full buffer is sealed off the request path, so ingest never
        // waits for an encode; triggers arriving while one seal is queued fold into it
        ExecutorService flusher = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        AtomicBoolean sealQueued = new AtomicBoolean();
        Runnable requestSeal = () -> {
            if (sealQueued.compareAndSet(false, true)) {
                flusher.execute(() -> {
                    sealQueued.set(false);
                    flush(store);
                });
            }
        };
        // One thread for compaction and expiry: LogStore#compact must not run concurrently with itself.
        // Each step catches its own failures: scheduleWithFixedDelay cancels the task for good
        // the first time it throws, silently ending timed seals, compaction and retention.
        roller.scheduleWithFixedDelay(() -> {
            requestSeal.run();
            compact(store);
            expire(store, retention);
        }, ROLL_INTERVAL.toMillis(), ROLL_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/logs", exchange -> handle(exchange, () -> {
            if (exchange.getRequestMethod().equals("POST")) {
                return ingest(store, exchange, requestSeal);
            }
            Map<String, String> q = query(exchange);
            List<LogEvent> out = new ArrayList<>();
            long start = System.nanoTime();
            LogStore.Pruning pruning = store.search(from(q), to(q), q.get("level"), q.get("service"),
                    Integer.parseInt(q.getOrDefault("limit", "100")), out);
            log("GET /logs", pruning, start, out.size() + " lines");
            StringBuilder body = new StringBuilder();
            out.forEach(e -> body.append(e.format()).append('\n'));
            return body.toString();
        }));
        server.createContext("/v1/logs", exchange -> otlp(store, exchange, requestSeal));
        server.createContext("/metrics", exchange -> handle(exchange, () -> {
            Map<String, String> q = query(exchange);
            Map<Long, LogStore.Bucket> buckets = new LinkedHashMap<>();
            long start = System.nanoTime();
            LogStore.Pruning pruning = store.metrics(from(q), to(q), Long.parseLong(q.getOrDefault("step", "60000")),
                    q.get("service"), buckets);
            log("GET /metrics", pruning, start, buckets.size() + " buckets");
            StringBuilder body = new StringBuilder("bucket,requests,errors,avg_latency_ms,max_latency_ms\n");
            for (LogStore.Bucket b : buckets.values()) {
                body.append(b.start()).append(',').append(b.requests()).append(',').append(b.errors()).append(',')
                        .append(b.latencySum() / b.requests()).append(',').append(b.latencyMax()).append('\n');
            }
            return body.toString();
        }));
        // SQL over the sealed files: `curl localhost:8080/sql -d "select level, count(*) from logs group by level"`
        server.createContext("/sql", exchange -> handle(exchange, () -> {
            if (!exchange.getRequestMethod().equals("POST")) {
                throw new IllegalArgumentException("POST the SQL as the request body");
            }
            String sql = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).strip();
            long start = System.nanoTime();
            try {
                String csv = store.withFiles(files -> SqlQuery.csv(files, sql));
                System.out.printf("POST /sql -> %d ms: %s%n", (System.nanoTime() - start) / 1_000_000, sql);
                return csv;
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }));
        server.createContext("/flush", exchange -> handle(exchange, () -> {
            Path file = store.flush();
            return (file == null ? "nothing buffered" : file.getFileName().toString()) + "\n";
        }));
        server.createContext("/stats", exchange -> handle(exchange, () -> {
            LogStore.Stats s = store.stats();
            String perEvent = s.rows() == 0 ? "-" : String.format("%.1f", (double) s.bytes() / s.rows());
            return String.format("files %,d%nrows %,d%nbytes %,d%nbytes/event %s%nwal bytes %,d%nbuffered events %,d%n",
                    s.files(), s.rows(), s.bytes(), perEvent, s.walBytes(), s.buffered());
        }));
        // On the roller thread too: LogStore#compact must not run concurrently with itself.
        server.createContext("/compact", exchange -> handle(exchange, () -> {
            try {
                return roller.submit(() -> store.compact()).get().size() + " file(s) merged\n";
            } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
                throw new IOException(e);
            }
        }));
        server.start();
        System.out.printf("telemetry service on :%d, storing in %s%n", server.getAddress().getPort(), dir.toAbsolutePath());
        return server;
    }

    private static String ingest(LogStore store, HttpExchange exchange, Runnable requestSeal) throws IOException {
        // ponytail: no write stall here, unlike /v1/logs; logfmt has no retry contract to lean on
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        long now = System.currentTimeMillis();
        List<LogEvent> events = body.lines().filter(l -> !l.isBlank()).map(l -> LogEvent.parse(l, now)).toList();
        store.append(events);
        if (store.buffered() >= ROLL_ROWS) {
            requestSeal.run();
        }
        return "accepted " + events.size() + "\n";
    }

    /// OTLP/HTTP logs, binary protobuf encoding: what the OpenTelemetry SDKs and Collector send by
    /// default. The JSON encoding is not accepted (`415`).
    ///
    /// When seals fall behind and [#STALL_ROWS] events wait in the buffer, the request is refused
    /// with `503` and `Retry-After`, RocksDB's write stall: OTLP makes `503` retryable, so the
    /// exporter backs off and resends instead of the buffer growing until the heap gives out.
    private static void otlp(LogStore store, HttpExchange exchange, Runnable requestSeal) throws IOException {
        int code = 200;
        byte[] response = ExportLogsServiceResponse.getDefaultInstance().toByteArray();
        if (!exchange.getRequestMethod().equals("POST")) {
            code = 405;
            response = new byte[0];
        } else if (!"application/x-protobuf".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
            code = 415;
            response = new byte[0];
        } else if (store.buffered() >= STALL_ROWS) {
            requestSeal.run();
            code = 503;
            response = new byte[0];
            exchange.getResponseHeaders().set("Retry-After", "1");
        } else {
            InputStream body = exchange.getRequestBody();
            if ("gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))) {
                body = new GZIPInputStream(body);
            }
            try {
                ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(body);
                store.append(OtlpLogs.toEvents(request, System.currentTimeMillis()));
                if (store.buffered() >= ROLL_ROWS) {
                    requestSeal.run();
                }
            } catch (InvalidProtocolBufferException e) {
                code = 400;
                response = new byte[0];
            }
        }
        exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
        exchange.sendResponseHeaders(code, response.length == 0 ? -1 : response.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(response);
        }
    }

    private static void flush(LogStore store) {
        try {
            long start = System.nanoTime();
            Path file = store.flush();
            if (file != null) {
                System.out.printf("sealed %s (%,d bytes) in %d ms%n", file.getFileName(), Files.size(file),
                        (System.nanoTime() - start) / 1_000_000);
            }
        } catch (IOException | RuntimeException e) {
            // the rows stay buffered and in the write-ahead log; the next roll retries them
            System.err.println("flush failed: " + e);
        }
    }

    private static void compact(LogStore store) {
        try {
            long start = System.nanoTime();
            List<Path> merged = store.compact();
            for (Path file : merged) {
                System.out.printf("compacted into %s (%,d bytes)%n", file.getFileName(), Files.size(file));
            }
            if (!merged.isEmpty()) {
                System.out.printf("compaction took %d ms%n", (System.nanoTime() - start) / 1_000_000);
            }
        } catch (IOException | RuntimeException e) {
            // inputs are deleted only after the merged file is in place, so nothing is lost
            // (and a VortexException from a corrupt file must not end the roller, see serve)
            System.err.println("compaction failed: " + e);
        }
    }

    private static void expire(LogStore store, Duration retention) {
        try {
            for (Path file : store.expire(Instant.now(), retention)) {
                System.out.printf("expired %s (older than %s)%n", file.getFileName(), retention);
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("expiry failed: " + e);
        }
    }

    private static void log(String what, LogStore.Pruning pruning, long startNanos, String result) {
        System.out.printf("%s -> %s, opened %d file(s), skipped %d by time range, %d ms%n", what, result,
                pruning.scanned(), pruning.skipped(), (System.nanoTime() - startNanos) / 1_000_000);
    }

    @FunctionalInterface
    private interface Handler {
        String run() throws IOException;
    }

    private static void handle(HttpExchange exchange, Handler handler) throws IOException {
        int code = 200;
        String body;
        try {
            body = handler.run();
        } catch (RuntimeException e) {
            code = 400;
            body = e + "\n";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> q = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    q.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
        }
        return q;
    }

    private static long from(Map<String, String> q) {
        return Long.parseLong(q.getOrDefault("from", "0"));
    }

    private static long to(Map<String, String> q) {
        return Long.parseLong(q.getOrDefault("to", Long.toString(Long.MAX_VALUE)));
    }

    /// Posts `rows` events spread over the last hour: five services, and a `payments` incident
    /// (5xx and slow requests) in minutes 40 to 45, so `/metrics` has something to find.
    static void generate(URI base, int rows) throws IOException, InterruptedException {
        String[] services = {"api-gateway", "auth", "checkout", "payments", "search"};
        String[] ok = {"request served", "cache hit", "token refreshed", "cart updated", "query executed"};
        String[] errors = {"upstream timeout", "card declined", "connection reset", "db pool exhausted"};
        Random random = new Random(42);
        HttpClient client = HttpClient.newHttpClient();
        long end = System.currentTimeMillis();
        long begin = end - Duration.ofHours(1).toMillis();
        long incidentFrom = begin + Duration.ofMinutes(40).toMillis();
        long incidentTo = begin + Duration.ofMinutes(45).toMillis();
        int batch = 20_000;
        for (int sent = 0; sent < rows; sent += batch) {
            StringBuilder body = new StringBuilder();
            for (int i = sent; i < Math.min(rows, sent + batch); i++) {
                long ts = begin + (end - begin) * i / rows;
                String service = services[random.nextInt(services.length)];
                boolean incident = service.equals("payments") && ts >= incidentFrom && ts <= incidentTo;
                boolean failed = random.nextInt(incident ? 3 : 500) == 0;
                long latency = (long) Math.exp(3 + random.nextGaussian() * 0.6) * (incident ? 20 : 1);
                String level = failed ? "ERROR" : random.nextInt(20) == 0 ? "WARN" : random.nextInt(4) == 0 ? "DEBUG" : "INFO";
                String msg = failed ? errors[random.nextInt(errors.length)] : ok[random.nextInt(ok.length)];
                body.append(new LogEvent(ts, service, level, Long.toHexString(random.nextLong()),
                        failed ? 500 + random.nextInt(4) : 200, latency, msg).format()).append('\n');
            }
            HttpRequest request = HttpRequest.newBuilder(base.resolve("/logs"))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            client.send(request, HttpResponse.BodyHandlers.discarding());
            System.out.printf("\rsent %,d / %,d", Math.min(rows, sent + batch), rows);
        }
        client.send(HttpRequest.newBuilder(base.resolve("/flush")).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        System.out.printf("%nincident: service=payments from=%d to=%d%n", incidentFrom, incidentTo);
    }
}
