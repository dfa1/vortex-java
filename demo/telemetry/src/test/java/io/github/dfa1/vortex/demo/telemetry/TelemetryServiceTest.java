package io.github.dfa1.vortex.demo.telemetry;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.resources.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetryServiceTest {

    @TempDir
    Path dir;

    private HttpServer server;
    private URI base;
    private HttpClient client;

    @BeforeEach
    void start() throws Exception {
        server = TelemetryService.serve(0, dir, Duration.ofDays(7));
        base = URI.create("http://localhost:" + server.getAddress().getPort());
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        // null when start failed: hiding that failure behind a NullPointerException helps no one
        if (server != null) {
            server.stop(0);
        }
        client.close();
    }

    @Test
    void theOpenTelemetrySdkExportsToTheServiceAndTheRecordIsSearchable() throws Exception {
        // Given: the real OTLP/HTTP exporter, unmodified, pointed at the service; a stand-in
        // client would only prove the server agrees with our own reading of the protocol
        SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .setResource(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "checkout")))
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(OtlpHttpLogRecordExporter.builder()
                        .setEndpoint(base.resolve("/v1/logs").toString())
                        .build()))
                .build();
        provider.get("test").logRecordBuilder()
                .setTimestamp(Instant.ofEpochMilli(1_000))
                .setSeverity(Severity.WARN)
                .setBody("slow cart")
                .setAttribute(AttributeKey.longKey(OtlpLogs.STATUS_CODE), 200L)
                .setAttribute(AttributeKey.stringKey("http.route"), "/api/cart")
                .emit();
        assertThat(provider.shutdown().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
        post("/flush");

        // When
        String result = get("/logs?from=0&to=2000&service=checkout");

        // Then
        assertThat(result).isEqualTo("ts=1000 service=checkout level=WARN trace_id=\"\" status=200 latency_ms=0"
                + " msg=\"slow cart\" http.route=/api/cart\n");
    }

    @Test
    void jsonEncodedOtlpIsRefused() throws Exception {
        // Given: OTLP/HTTP also defines JSON; this service parses only protobuf
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/v1/logs"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();

        // When
        HttpResponse<Void> result = client.send(request, HttpResponse.BodyHandlers.discarding());

        // Then
        assertThat(result.statusCode()).isEqualTo(415);
    }

    @Test
    void malformedProtobufIsABadRequest() throws Exception {
        // Given: field 1, length-delimited, claiming 100 bytes that are not there
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/v1/logs"))
                .header("Content-Type", "application/x-protobuf")
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {0x0a, 0x64}))
                .build();

        // When
        HttpResponse<Void> result = client.send(request, HttpResponse.BodyHandlers.discarding());

        // Then
        assertThat(result.statusCode()).isEqualTo(400);
    }

    @Test
    void sqlQueriesEveryFileAsOneLogsTable() throws Exception {
        // Given: two flushes, so two files; the Calcite adapter maps a file to a table, and the
        // logs view must union them, or the count would see one file only
        postBody("/logs", "ts=1 service=auth level=ERROR status=500 msg=a\nts=2 service=auth level=INFO msg=b\n");
        post("/flush");
        postBody("/logs", "ts=3 service=payments level=ERROR status=503 msg=\"c, d\"\n");
        post("/flush");

        // When
        HttpResponse<String> result = postBody("/sql",
                "select service, count(*) as errors from logs where level = 'ERROR' group by service order by service");

        // Then
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.body()).isEqualTo("service,errors\nauth,1\npayments,1\n");
        assertThat(postBody("/sql", "select msg from logs where ts = 3").body()).isEqualTo("msg\n\"c, d\"\n");
    }

    @Test
    void sqlBeforeAnyFileIsSealedIsABadRequest() throws Exception {
        // Given: nothing ingested, so the logs view would union no table at all

        // When
        HttpResponse<String> result = postBody("/sql", "select count(*) from logs");

        // Then
        assertThat(result.statusCode()).isEqualTo(400);
        assertThat(result.body()).contains("POST /flush");
    }

    private HttpResponse<String> postBody(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void post(String path) throws Exception {
        client.send(HttpRequest.newBuilder(base.resolve(path)).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
    }

    private String get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }
}
