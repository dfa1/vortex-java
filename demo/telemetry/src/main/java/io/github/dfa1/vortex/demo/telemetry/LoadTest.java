package io.github.dfa1.vortex.demo.telemetry;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.resources.Resource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/// Mixed load against a running [TelemetryService]: writers ([#DEFAULT_WRITERS] at
/// [#DEFAULT_RATE] events/s each unless told otherwise) emit live log records at a
/// steady rate through the OpenTelemetry SDK, exported over OTLP/HTTP, while readers join one at a time, up to `maxReaders`, each firing random queries
/// back to back. Prints one line a second, so the table shows how query latency and ingest
/// latency move as readers pile up. Ends with the server's `/stats`: the database's size.
///
/// A query is a random 10 second to 2 minute window in the last [#QUERY_SPAN], half of them log
/// searches with a random `level`/`service`, half metrics in 10-second buckets.
final class LoadTest {

    static final int DEFAULT_WRITERS = 2;
    static final int DEFAULT_RATE = 10_000;
    private static final int BATCH = 1_000;
    private static final Duration QUERY_SPAN = Duration.ofHours(1);
    private static final String[] SERVICES = {"api-gateway", "auth", "checkout", "payments", "search"};
    private static final String[] LEVELS = {"DEBUG", "INFO", "WARN", "ERROR"};
    private static final Severity[] SEVERITIES = {Severity.DEBUG, Severity.INFO, Severity.WARN};
    private static final String[] ROUTES = {"/api/cart", "/api/checkout", "/api/login", "/api/search", "/health"};
    private static final AttributeKey<Long> STATUS_CODE = AttributeKey.longKey(OtlpLogs.STATUS_CODE);
    private static final AttributeKey<Long> LATENCY = AttributeKey.longKey(OtlpLogs.LATENCY_MS);
    private static final AttributeKey<String> ROUTE = AttributeKey.stringKey("http.route");

    private final URI base;
    private final HttpClient client;
    private final LongAdder events;
    private final LongAdder emitted;
    private final Queue<Long> writeMillis;
    private final Queue<Long> queryMillis;
    private final LongAdder failures;
    private final int writers;
    private final int ratePerWriter;
    private volatile boolean running;

    private LoadTest(URI base, int writers, int ratePerWriter) {
        this.base = base;
        this.writers = writers;
        this.ratePerWriter = ratePerWriter;
        this.client = HttpClient.newBuilder().executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        this.events = new LongAdder();
        this.emitted = new LongAdder();
        this.writeMillis = new ConcurrentLinkedQueue<>();
        this.queryMillis = new ConcurrentLinkedQueue<>();
        this.failures = new LongAdder();
        this.running = true;
    }

    /// Runs for `duration` with `writers` writers at `ratePerWriter` events/s each, adding a reader
    /// every `duration / maxReaders`; `maxReaders` 0 measures the write side alone.
    static void run(URI base, Duration duration, int maxReaders, int writers, int ratePerWriter)
            throws InterruptedException {
        new LoadTest(base, writers, ratePerWriter).drive(duration, maxReaders);
    }

    private void drive(Duration duration, int maxReaders) throws InterruptedException {
        long rampMillis = Math.max(1, duration.toMillis() / Math.max(1, maxReaders));
        AtomicInteger readers = new AtomicInteger();
        System.out.printf("%d writers at %,d events/s each (%,d/s target); one more reader every %.1f s, up to %d%n%n",
                writers, ratePerWriter, (long) writers * ratePerWriter, rampMillis / 1000.0, maxReaders);
        System.out.println(" sec readers   events/s export p50/p99 ms  queries/s  query p50/p99 ms  failed");
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < writers; w++) {
                threads.submit(this::write);
            }
            long start = System.nanoTime();
            long lastEvents = 0;
            for (int sec = 1; sec <= duration.toSeconds(); sec++) {
                while (readers.get() < Math.min(maxReaders, 1 + (sec - 1) * 1000L / rampMillis)) {
                    readers.incrementAndGet();
                    threads.submit(this::read);
                }
                Thread.sleep(Math.max(0, start + sec * 1_000_000_000L - System.nanoTime()) / 1_000_000);
                long[] writes = drain(writeMillis);
                long[] queries = drain(queryMillis);
                long total = events.sum();
                System.out.printf("%4d %7d %10s %8d / %-6d %11d %9d / %-6d %6d%n", sec, readers.get(),
                        String.format("%,d", total - lastEvents), percentile(writes, 50), percentile(writes, 99),
                        queries.length, percentile(queries, 50), percentile(queries, 99), failures.sumThenReset());
                lastEvents = total;
            }
            running = false;
        }
        printStats();
    }

    private void printStats() throws InterruptedException {
        try {
            String stats = client.send(HttpRequest.newBuilder(base.resolve("/stats")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            // the SDK drops records silently when its queue is full: the gap is the client's shortfall
            System.out.printf("%n%,d events emitted, %,d exported (%,d dropped by the SDK); database at the end:%n%s",
                    emitted.sum(), events.sum(), emitted.sum() - events.sum(), stats);
        } catch (IOException e) {
            System.err.println("could not read /stats: " + e);
        }
    }

    /// One writer is a host running the five services, each instrumented with its own
    /// OpenTelemetry SDK (`service.name` is a resource attribute, so one SDK per service) and
    /// exporting OTLP/HTTP to `/v1/logs` through the SDK's batching processor.
    private void write() {
        List<SdkLoggerProvider> providers = new ArrayList<>();
        List<Logger> loggers = new ArrayList<>();
        for (String service : SERVICES) {
            LogRecordExporter otlp = OtlpHttpLogRecordExporter.builder()
                    .setEndpoint(base.resolve("/v1/logs").toString())
                    .build();
            SdkLoggerProvider provider = SdkLoggerProvider.builder()
                    .setResource(Resource.getDefault().merge(Resource.create(
                            Attributes.of(AttributeKey.stringKey(OtlpLogs.SERVICE_NAME), service))))
                    // sized for the demo's rate: the defaults (2048 queued, 512 a batch, every 1 s)
                    // drop records at 2,000 events/s per service
                    .addLogRecordProcessor(BatchLogRecordProcessor.builder(new TimedExporter(otlp))
                            .setMaxQueueSize(50_000)
                            .setMaxExportBatchSize(2_000)
                            .setScheduleDelay(Duration.ofMillis(100))
                            .build())
                    .build();
            providers.add(provider);
            loggers.add(provider.get("load-test"));
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long next = System.nanoTime();
        while (running) {
            for (int i = 0; i < BATCH; i++) {
                boolean failed = random.nextInt(200) == 0;
                SpanContext span = SpanContext.create(TraceId.fromLongs(random.nextLong(), random.nextLong()),
                        SpanId.fromLong(random.nextLong(1, Long.MAX_VALUE)), TraceFlags.getSampled(),
                        TraceState.getDefault());
                loggers.get(random.nextInt(loggers.size())).logRecordBuilder()
                        .setTimestamp(Instant.now())
                        .setSeverity(failed ? Severity.ERROR : SEVERITIES[random.nextInt(SEVERITIES.length)])
                        .setBody(failed ? "upstream timeout" : "request served")
                        .setContext(Context.root().with(Span.wrap(span)))
                        .setAttribute(STATUS_CODE, failed ? 503L : 200L)
                        .setAttribute(LATENCY, (long) Math.exp(3 + random.nextGaussian() * 0.6))
                        .setAttribute(ROUTE, ROUTES[random.nextInt(ROUTES.length)])
                        .emit();
            }
            emitted.add(BATCH);
            // fixed rate, not fixed pause: a slow batch eats into the wait instead of lowering the rate
            next += BATCH * 1_000_000_000L / ratePerWriter;
            sleepUntil(next);
        }
        for (SdkLoggerProvider provider : providers) {
            provider.shutdown().join(10, TimeUnit.SECONDS);
        }
    }

    /// Times each OTLP export, the client side of one `POST /v1/logs`, and counts what arrived.
    private final class TimedExporter implements LogRecordExporter {

        private final LogRecordExporter delegate;

        TimedExporter(LogRecordExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<LogRecordData> logs) {
            long start = System.nanoTime();
            CompletableResultCode result = delegate.export(logs);
            result.whenComplete(() -> {
                if (result.isSuccess()) {
                    writeMillis.add((System.nanoTime() - start) / 1_000_000);
                    events.add(logs.size());
                } else {
                    failures.increment();
                }
            });
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }

    private void read() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        while (running) {
            long now = System.currentTimeMillis();
            // a dashboard refresh or a "what just happened" lookup: 10 seconds to 2 minutes, a few
            // thousand rows; 1-15 minute windows scanned ~130k rows a query on average
            long window = Duration.ofSeconds(10 + random.nextInt(111)).toMillis();
            long from = now - random.nextLong(QUERY_SPAN.toMillis() - window) - window;
            String query;
            if (random.nextBoolean()) {
                query = "/logs?from=" + from + "&to=" + (from + window) + "&limit=100"
                        + "&level=" + LEVELS[random.nextInt(LEVELS.length)]
                        + "&service=" + SERVICES[random.nextInt(SERVICES.length)];
            } else {
                query = "/metrics?from=" + from + "&to=" + (from + window) + "&step=10000";
            }
            long took = timed(HttpRequest.newBuilder(base.resolve(query)).GET().build());
            if (took >= 0) {
                queryMillis.add(took);
            }
        }
    }

    /// Milliseconds `request` took, or `-1` when it failed.
    private long timed(HttpRequest request) {
        long start = System.nanoTime();
        try {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() == 200) {
                return (System.nanoTime() - start) / 1_000_000;
            }
        } catch (IOException e) {
            // counted below, like a non-200
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        failures.increment();
        return -1;
    }

    private static void sleepUntil(long nanoTime) {
        long wait = nanoTime - System.nanoTime();
        if (wait > 0) {
            try {
                Thread.sleep(Duration.ofNanos(wait));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static long[] drain(Queue<Long> queue) {
        List<Long> taken = new ArrayList<>();
        for (Long v = queue.poll(); v != null; v = queue.poll()) {
            taken.add(v);
        }
        return taken.stream().mapToLong(Long::longValue).sorted().toArray();
    }

    /// Nearest-rank percentile of sorted `values`; `0` when there are none.
    static long percentile(long[] values, int p) {
        if (values.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(p / 100.0 * values.length);
        return values[Math.max(0, rank - 1)];
    }
}
