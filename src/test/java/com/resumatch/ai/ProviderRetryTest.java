package com.resumatch.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wire-level retry behaviour: a real local HTTP server answers 503 then 200, or
 * 400 forever, and the provider has to behave differently. Fully offline.
 *
 * <p>All providers here are built with the no-sleep factories: the backoff
 * schedule is asserted in {@link RetryPolicyTest}, so waiting it out here would
 * add seven seconds per test and prove nothing new.</p>
 */
class ProviderRetryTest {

    private HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String base(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Records the waits instead of sleeping, so Retry-After can be asserted. */
    private static final class RecordingSleeper implements RetryPolicy.Sleeper {
        long total;

        @Override
        public void sleep(long millis) {
            total += millis;
        }
    }

    private static final String CHAT_OK =
            "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"recovered\"}],\"role\":\"model\"},"
                    + "\"finishReason\":\"STOP\"}]}";

    // ------------------------------------------------------------ chat retries

    @Test
    void chatRetries503ThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1beta/models/flaky:generateContent", ex -> {
            int n = calls.incrementAndGet();
            if (n <= 2) {
                respond(ex, 503, "{\"error\":{\"code\":503,\"message\":\"high demand\"}}");
            } else {
                respond(ex, 200, CHAT_OK);
            }
        });
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "flaky",
                "gemini-embedding-001", 5, 5, base("/v1beta/models/"), 2048, "low");

        Optional<String> out = gemini.generate("s", "u", 0.0, 100);

        assertEquals(Optional.of("recovered"), out,
                "a 503 is transient; the same request succeeds a moment later");
        assertEquals(3, calls.get(), "two 503s then the successful third attempt");
    }

    @Test
    void chatRetries429WithRetryAfter() {
        AtomicInteger calls = new AtomicInteger();
        AtomicLong slept = new AtomicLong();
        server.createContext("/v1beta/models/limited:generateContent", ex -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                ex.getResponseHeaders().add("Retry-After", "3");
                respond(ex, 429, "{\"error\":{\"code\":429,\"message\":\"quota\"}}");
            } else {
                respond(ex, 200, CHAT_OK);
            }
        });
        RecordingSleeper sleeper = new RecordingSleeper();
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "limited",
                "gemini-embedding-001", 5, 5, base("/v1beta/models/"), 2048, "low", sleeper);

        assertEquals(Optional.of("recovered"), gemini.generate("s", "u", 0.0, 100));
        assertEquals(2, calls.get());
        assertEquals(3000L, sleeper.total,
                "the provider's Retry-After must be used verbatim, not our own schedule");
    }

    @Test
    void chatDoesNotRetry400() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1beta/models/badreq:generateContent", ex -> {
            calls.incrementAndGet();
            respond(ex, 400, "{\"error\":{\"code\":400,\"message\":\"bad request\"}}");
        });
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "badreq",
                "gemini-embedding-001", 5, 5, base("/v1beta/models/"), 2048, "low");

        assertTrue(gemini.generate("s", "u", 0.0, 100).isEmpty());
        assertEquals(1, calls.get(),
                "a badly-formed request fails identically four times; retrying only burns quota");
    }

    @Test
    void chatDoesNotRetry401Or403() {
        for (int status : new int[]{401, 403}) {
            String model = "denied" + status;
            AtomicInteger calls = new AtomicInteger();
            server.createContext("/v1beta/models/" + model + ":generateContent", ex -> {
                calls.incrementAndGet();
                respond(ex, status, "{\"error\":{\"code\":" + status + ",\"message\":\"denied\"}}");
            });
            GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", model,
                    "gemini-embedding-001", 5, 5, base("/v1beta/models/"), 2048, "low");

            assertTrue(gemini.generate("s", "u", 0.0, 100).isEmpty());
            assertEquals(1, calls.get(), "HTTP " + status + " is not transient");
        }
    }

    @Test
    void chatGivesUpAfterThreeRetriesAndReportsWhy() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1beta/models/down:generateContent", ex -> {
            calls.incrementAndGet();
            respond(ex, 503, "{\"error\":{\"code\":503,\"message\":\"high demand\"}}");
        });
        AiFailureRecorder recorder = new AiFailureRecorder();
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "down",
                "gemini-embedding-001", 5, 5, base("/v1beta/models/"), 2048, "low", recorder);

        assertTrue(gemini.generate("s", "u", 0.0, 100).isEmpty(),
                "when retries run out the caller still gets an empty answer, never an exception");
        assertEquals(RetryPolicy.MAX_ATTEMPTS, calls.get(), "one call plus three retries");
        assertTrue(recorder.describe(AiFailureRecorder.chatKey()) != null
                        && recorder.describe(AiFailureRecorder.chatKey()).contains("503"),
                "the reason must survive retrying, so the operator sees why: "
                        + recorder.describe(AiFailureRecorder.chatKey()));
    }

    @Test
    void groqAlsoRetries503ThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/openai/v1/chat/completions", ex -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(ex, 503, "{\"error\":{\"message\":\"overloaded\"}}");
            } else {
                respond(ex, 200, "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"groq recovered\"}}]}");
            }
        });
        GroqProvider groq = GroqProvider.forTestsNoSleep("gsk-k", "m", 5,
                base("/openai/v1/chat/completions"));

        assertEquals(Optional.of("groq recovered"), groq.generate("s", "u", 0.0, 100));
        assertEquals(2, calls.get());
    }

    @Test
    void groqDoesNotRetry400() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/openai/v1/chat/completions", ex -> {
            calls.incrementAndGet();
            respond(ex, 400, "{\"error\":{\"message\":\"bad request\"}}");
        });
        GroqProvider groq = GroqProvider.forTestsNoSleep("gsk-k", "m", 5,
                base("/openai/v1/chat/completions"));

        assertTrue(groq.generate("s", "u", 0.0, 100).isEmpty());
        assertEquals(1, calls.get());
    }

    // ------------------------------------------------------- embedding retries

    @Test
    void embedBatchRetries503ThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1beta/models/emb:batchEmbedContents", ex -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(ex, 503, "{\"error\":{\"code\":503,\"message\":\"high demand\"}}");
            } else {
                respond(ex, 200, "{\"embeddings\":[{\"values\":[0.1,0.2]},{\"values\":[0.3,0.4]}]}");
            }
        });
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "gemini-3.8-flash", "emb",
                5, 5, base("/v1beta/models/"), 2048, "low");

        Optional<List<double[]>> out = gemini.embedBatch(List.of("one", "two"));

        assertTrue(out.isPresent(), "one 503 must not cost an application its semantic score");
        assertEquals(2, out.get().size());
        assertEquals(2, calls.get());
    }

    @Test
    void embedBatchDoesNotRetry400() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1beta/models/emb400:batchEmbedContents", ex -> {
            calls.incrementAndGet();
            respond(ex, 400, "{\"error\":{\"code\":400,\"message\":\"bad\"}}");
        });
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "gemini-3.8-flash", "emb400",
                5, 5, base("/v1beta/models/"), 2048, "low");

        assertTrue(gemini.embedBatch(List.of("one")).isEmpty());
        assertEquals(1, calls.get());
    }

    @Test
    void singleEmbedRetries503ThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1beta/models/one:embedContent", ex -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(ex, 503, "{\"error\":{\"code\":503}}");
            } else {
                respond(ex, 200, "{\"embedding\":{\"values\":[0.5,0.6]}}");
            }
        });
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("k", "gemini-3.8-flash", "one",
                5, 5, base("/v1beta/models/"), 2048, "low");

        Optional<double[]> out = gemini.embed("text");

        assertTrue(out.isPresent());
        assertArrayEquals(new double[]{0.5, 0.6}, out.get());
        assertEquals(2, calls.get());
    }

    @Test
    void unconfiguredProviderStillMakesNoHttpCall() {
        server.createContext("/v1beta/models/", ex -> respond(ex, 503, "{}"));
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep("  ", "gemini-3.8-flash", "emb",
                5, 5, base("/v1beta/models/"), 2048, "low");

        assertTrue(gemini.generate("s", "u", 0.0, 10).isEmpty());
        assertTrue(gemini.embedBatch(List.of("x")).isEmpty());
    }
}
