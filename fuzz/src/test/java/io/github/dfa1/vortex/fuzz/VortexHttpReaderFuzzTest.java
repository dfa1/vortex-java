package io.github.dfa1.vortex.fuzz;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import com.code_intelligence.jazzer.junit.FuzzTest;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexHttpReader;
import org.junit.jupiter.api.Tag;

/// Coverage-guided fuzzing of [VortexHttpReader], the path a remote file takes (ADR 0020): the
/// file and the server are both untrusted. The input is a [#HEADER_BYTES]-byte header choosing how
/// the server answers its range requests, followed by the file it serves. The server is an
/// in-memory [HttpClient] that feeds each answer through the reader's own body handler, so a run
/// costs no socket and the fuzzer controls the status, the `Content-Range` and the body of every
/// response exactly.
///
/// As for [VortexReaderFuzzTest], the oracle is that nothing but a [VortexException] escapes.
@Tag("fuzz")
class VortexHttpReaderFuzzTest {

    /// Length of the server-behavior header in front of the served file.
    static final int HEADER_BYTES = 16;

    private static final URI URL = URI.create("http://fuzz.invalid/file.vortex");

    @FuzzTest
    void openAndScanOverHttp(byte[] data) throws IOException {
        if (data.length < HEADER_BYTES) {
            return;
        }
        // Given
        ByteBuffer header = ByteBuffer.wrap(data, 0, HEADER_BYTES);
        Server server = new Server(Arrays.copyOfRange(data, HEADER_BYTES, data.length),
                Math.floorMod(header.get(), Server.MODES), header.get(), header.getLong());

        // When / Then — anything but a VortexException escaping is a finding
        try (VortexHttpReader reader = VortexHttpReader.open(URL, ReadRegistry.loadAll(), server)) {
            if (server.prefetch()) {
                reader.prefetch(reader.footer().segmentSpecs());
            }
            try (ScanIterator chunks = reader.scan(ScanOptions.all())) {
                while (chunks.hasNext()) {
                    try (Chunk chunk = chunks.next(); Arena arena = Arena.ofConfined()) {
                        ArrayWalker.walk(chunk, arena);
                    }
                }
            }
        } catch (VortexException e) {
            // Malformed file or misbehaving server correctly rejected.
            VortexExceptionFuzzTest.assertSafeMessage(e);
        }
    }

    /// Serves `file` for range requests, honestly or in one of the ways a broken or hostile server
    /// answers: no range support, a `416` for a long suffix (Hugging Face), a lying total or start in
    /// `Content-Range`, a body longer or shorter than the range, an arbitrary status.
    static final class Server extends HttpClient {

        static final int MODES = 7;

        private static final Flow.Subscription PUSHED = new Flow.Subscription() {
            @Override
            public void request(long n) {
                // the whole body is pushed at once
            }

            @Override
            public void cancel() {
                // nothing left to send
            }
        };

        private final byte[] file;
        private final int mode;
        private final byte flags;
        private final long param;

        Server(byte[] file, int mode, byte flags, long param) {
            this.file = file;
            this.mode = mode;
            this.flags = flags;
            this.param = param;
        }

        boolean prefetch() {
            return (flags & 1) != 0;
        }

        /// Answers `request`, handing the body to the subscriber `handler` picks for the status and
        /// headers, as the real client does.
        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            Answer answer = answer(request);
            Map<String, List<String>> map = answer.contentRange() == null
                    ? Map.of() : Map.of("Content-Range", List.of(answer.contentRange()));
            HttpHeaders headers = HttpHeaders.of(map, (_, _) -> true);
            HttpResponse.BodySubscriber<T> subscriber = handler.apply(new Info(answer.status(), headers));
            subscriber.onSubscribe(PUSHED);
            subscriber.onNext(List.of(ByteBuffer.wrap(answer.body())));
            subscriber.onComplete();
            T body = subscriber.getBody().toCompletableFuture().join();
            return new Response<>(answer.status(), request, headers, body);
        }

        /// A Range this server cannot parse (a negative offset, as the reader once sent) is answered
        /// as a real server answers it, with a `416`, rather than failing the fuzzer's own harness.
        private Answer answer(HttpRequest request) {
            try {
                return answerRange(request);
            } catch (NumberFormatException | StringIndexOutOfBoundsException _) {
                return new Answer(416, "bytes */" + file.length, new byte[0]);
            }
        }

        private Answer answerRange(HttpRequest request) {
            String range = request.headers().firstValue("Range").orElse("");
            long len = file.length;
            if (mode == 1 || !range.startsWith("bytes=")) {
                return new Answer(200, null, file);
            }
            String spec = range.substring("bytes=".length());
            long from;
            long to;
            if (spec.startsWith("-")) {
                long suffix = Long.parseLong(spec.substring(1));
                if (mode == 2 && suffix > len) {
                    return new Answer(416, "bytes */" + ((flags & 2) != 0 ? param : len), new byte[0]);
                }
                from = Math.max(0, len - suffix);
                to = len - 1;
            } else {
                int dash = spec.indexOf('-');
                from = Long.parseLong(spec.substring(0, dash));
                to = Math.min(Long.parseLong(spec.substring(dash + 1)), len - 1);
                if (from >= len || from > to) {
                    return new Answer(416, "bytes */" + len, new byte[0]);
                }
            }
            byte[] body = Arrays.copyOfRange(file, (int) from, (int) to + 1);
            long total = len;
            long start = from;
            int status = 206;
            switch (mode) {
                case 3 -> total = param;
                case 4 -> start = from + param;
                case 5 -> body = Arrays.copyOf(body, Math.max(0, body.length + (int) (param % 64)));
                case 6 -> status = 100 + Math.floorMod((int) param, 500);
                default -> {
                    // honest
                }
            }
            String contentRange = (flags & 4) != 0 ? null : "bytes " + start + "-" + to + "/" + total;
            return new Answer(status, contentRange, body);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                                HttpResponse.BodyHandler<T> handler) {
            return CompletableFuture.completedFuture(send(request, handler));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return sendAsync(request, handler);
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return null;
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    private record Answer(int status, String contentRange, byte[] body) {
    }

    private record Info(int statusCode, HttpHeaders headers) implements HttpResponse.ResponseInfo {

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    private record Response<T>(int statusCode, HttpRequest request, HttpHeaders headers, T body)
            implements HttpResponse<T> {

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
