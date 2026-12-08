package com.resumatch.ai;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wire-level tests for the two providers against a local JDK HttpServer.
 * Fully offline; asserts the security-relevant details (header vs query string).
 */
class ProviderHttpTest {

    private HttpServer server;
    private final Map<String, AtomicReference<String>> lastHeader = new ConcurrentHashMap<>();
    private final Map<String, AtomicReference<String>> lastQuery = new ConcurrentHashMap<>();
    private final Map<String, AtomicReference<String>> lastBody = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            lastHeader.put(path, new AtomicReference<>(exchange.getRequestHeaders().getFirst("x-goog-api-key")));
            lastQuery.put(path, new AtomicReference<>(exchange.getRequestURI().getRawQuery()));
            lastBody.put(path, new AtomicReference<>(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));

            String answer;
            if (path.contains(":embedContent")) {
                answer = "{\"embedding\":{\"values\":[0.1,0.2,0.3]}}";
            } else {
                answer = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"  real gemini text  \"}],"
                        + "\"role\":\"model\"},\"finishReason\":\"STOP\"}]}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.createContext("/openai/v1/chat/completions", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            lastHeader.put(path, new AtomicReference<>(
                    exchange.getRequestHeaders().getFirst("Authorization")));
            lastQuery.put(path, new AtomicReference<>(exchange.getRequestURI().getRawQuery()));
            lastBody.put(path, new AtomicReference<>(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));

            byte[] bytes = ("{\"choices\":[{\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"real groq text\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String base(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @Test
    void geminiSendsKeyInHeaderNotInUrl() {
        GeminiProvider gemini = GeminiProvider.forTests("test-key-abc", "gemini-3.8-flash",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "low");

        Optional<String> out = gemini.generate("system rules", "write a JD", 0.6, 100);

        assertEquals(Optional.of("real gemini text"), out);
        String path = "/v1beta/models/gemini-3.8-flash:generateContent";
        assertEquals("test-key-abc", lastHeader.get(path).get(), "key must travel in x-goog-api-key");
        assertNull(lastQuery.get(path).get(), "URL must have no query string (no ?key=...)");
        String body = lastBody.get(path).get();
        assertTrue(body.contains("\"maxOutputTokens\":100"), "generationConfig must be sent: " + body);
        assertTrue(body.contains("system rules") && body.contains("write a JD"), "both prompts must be sent");
        assertFalse(body.contains("test-key-abc"), "key must never appear in the request body");
    }

    @Test
    void geminiEmbedParsesVector() {
        GeminiProvider gemini = GeminiProvider.forTests("test-key-abc", "gemini-3.8-flash",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "low");

        Optional<double[]> vec = gemini.embed("hello world");

        assertTrue(vec.isPresent());
        assertArrayEquals(new double[]{0.1, 0.2, 0.3}, vec.get(), 1e-9);
        assertEquals("test-key-abc",
                lastHeader.get("/v1beta/models/gemini-embedding-001:embedContent").get());
    }

    @Test
    void groqUsesBearerHeaderAndMessageList() {
        GroqProvider groq = GroqProvider.forTests("gsk-test-key", "openai/gpt-oss-120b",
                5, base("/openai/v1/chat/completions"));

        Optional<String> out = groq.generate("be helpful", "hello", 0.4, 50);

        assertEquals(Optional.of("real groq text"), out);
        String path = "/openai/v1/chat/completions";
        assertEquals("Bearer gsk-test-key", lastHeader.get(path).get());
        String body = lastBody.get(path).get();
        assertTrue(body.contains("\"role\":\"system\"") && body.contains("\"role\":\"user\""));
        assertTrue(body.contains("\"max_tokens\":50"));
        assertFalse(body.contains("gsk-test-key"), "key must never appear in the request body");
        assertTrue(groq.embed("x").isEmpty(), "groq has no embeddings");
    }

    @Test
    void geminiUnconfiguredMakesNoHttpCall() {
        GeminiProvider gemini = GeminiProvider.forTests("  ", "gemini-3.8-flash",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "low");

        assertFalse(gemini.isConfigured());
        assertTrue(gemini.generate("s", "u", 0.5, 10).isEmpty());
        assertTrue(gemini.embed("x").isEmpty());
        assertTrue(calls.isEmpty(), "no HTTP call must be made without a key");
    }

    @Test
    void non2xxBecomesEmptyNotException() {
        server.createContext("/v1beta/models/broken:generateContent", exchange -> {
            byte[] bytes = "{\"error\":{\"code\":400,\"message\":\"API key not valid\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        GeminiProvider gemini = GeminiProvider.forTests("bad-key", "broken",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "low");

        Optional<String> out = assertDoesNotThrow(() -> gemini.generate("s", "u", 0.5, 10));

        assertEquals(Optional.empty(), out);
    }

    @Test
    void emptyCandidatesBecomesEmpty() {
        server.createContext("/v1beta/models/silent:generateContent", exchange -> {
            byte[] bytes = "{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        GeminiProvider gemini = GeminiProvider.forTests("k", "silent", "gemini-embedding-001", 5,
                base("/v1beta/models/"), 2048, "low");

        assertEquals(Optional.empty(), gemini.generate("s", "u", 0.5, 10));
    }

    @Test
    void legacyKeyIsUsedWhenNewPropertyIsBlank() {
        // Public (Spring) constructor: new key, legacy key, chat model, embed model,
        // embed dimensions, max output tokens, thinking level, chat timeout,
        // embedding timeout, base URL.
        GeminiProvider legacyOnly = new GeminiProvider("", "legacy-key",
                "gemini-3.8-flash", "gemini-embedding-001", 768, 2048, "low", 5, 5, "");
        assertTrue(legacyOnly.isConfigured(), "resumatch.gemini.api-key must still configure the provider");

        GeminiProvider newWins = new GeminiProvider("new-key", "legacy-key",
                "gemini-3.8-flash", "gemini-embedding-001", 768, 2048, "low", 5, 5, "");
        assertTrue(newWins.isConfigured());

        GeminiProvider neither = new GeminiProvider("", "",
                "gemini-3.8-flash", "gemini-embedding-001", 768, 2048, "low", 5, 5, "");
        assertFalse(neither.isConfigured());
    }

    // ---------------------------------------------------------------- truncation

    @Test
    void requestCarriesConfiguredMaxTokensAndThinkingLevel() {
        GeminiProvider gemini = GeminiProvider.forTests("test-key-abc", "gemini-3.8-flash",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "low");

        Optional<String> out = gemini.generate("sys", "write a JD", 0.6, 2048);

        assertTrue(out.isPresent());
        String body = lastBody.get("/v1beta/models/gemini-3.8-flash:generateContent").get();
        assertTrue(body.contains("\"maxOutputTokens\":2048"),
                "configured max output tokens must be sent: " + body);
        assertTrue(body.contains("\"thinkingConfig\":{\"thinkingLevel\":\"low\"}"),
                "configured thinking level must be sent: " + body);
        assertFalse(body.contains("\"900\""), "the old hardcoded 900 must be gone: " + body);
    }

    @Test
    void maxTokensFinishReasonWarnsAndStillReturnsPartialText() {
        server.createContext("/v1beta/models/truncating:generateContent", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":"
                    + "\"We are hiring a Backend Engineer. Requirements: Java, Spring Boot, Computer Science, Software\"}],"
                    + "\"role\":\"model\"},\"finishReason\":\"MAX_TOKENS\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        Logger geminiLog = (Logger) LoggerFactory.getLogger(GeminiProvider.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        geminiLog.addAppender(appender);
        try {
            GeminiProvider gemini = GeminiProvider.forTests("test-key-abc", "truncating",
                    "gemini-embedding-001", 5, base("/v1beta/models/"), 512, "low");

            Optional<String> out = gemini.generate("sys", "write a JD", 0.6, 512);

            // partial text is still returned to the caller
            assertTrue(out.isPresent(), "partial text must not be discarded");
            assertTrue(out.get().endsWith("Computer Science, Software"), out.get());

            // ...and the truncation is surfaced as a WARN with provider/model/finishReason
            String warns = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .collect(Collectors.joining("\n"));
            assertTrue(warns.contains("provider=gemini"), "WARN must name the provider: " + warns);
            assertTrue(warns.contains("model=truncating"), "WARN must name the model: " + warns);
            assertTrue(warns.contains("finishReason=MAX_TOKENS"), "WARN must name finishReason: " + warns);
            assertTrue(warns.contains("maxOutputTokens=512"), "WARN must show the budget: " + warns);
            assertFalse(warns.contains("write a JD"), "WARN must not contain the prompt: " + warns);
            assertFalse(warns.contains("test-key-abc"), "WARN must not contain the key: " + warns);
        } finally {
            geminiLog.detachAppender(appender);
        }
    }

    @Test
    void blankThinkingLevelOmitsThinkingConfig() {
        GeminiProvider gemini = GeminiProvider.forTests("test-key-abc", "gemini-3.8-flash",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "");

        assertTrue(gemini.generate("sys", "hi", 0.6, 2048).isPresent());
        String body = lastBody.get("/v1beta/models/gemini-3.8-flash:generateContent").get();
        assertFalse(body.contains("thinkingConfig"), "blank level must omit thinkingConfig: " + body);
    }

    @Test
    void unsupportedThinkingLevelIsDroppedInsteadOfSent() {
        // "minimal" (and anything else unknown) would be rejected by gemini-3.8-flash with 400.
        GeminiProvider gemini = GeminiProvider.forTests("test-key-abc", "gemini-3.8-flash",
                "gemini-embedding-001", 5, base("/v1beta/models/"), 2048, "minimal");

        assertTrue(gemini.generate("sys", "hi", 0.6, 2048).isPresent());
        String body = lastBody.get("/v1beta/models/gemini-3.8-flash:generateContent").get();
        assertFalse(body.toLowerCase().contains("minimal"), "minimal must never be sent: " + body);
        assertFalse(body.contains("thinkingConfig"), "unknown level must omit thinkingConfig: " + body);
    }

    @Test
    void embeddingCallUsesItsOwnShorterTimeout() {
        // The mock stalls far longer than the embedding timeout but less than the
        // chat timeout, so this test proves the two are separate. Keep the numbers
        // small: we want a fast test, not a 15s one.
        server.createContext("/v1beta/models/stalled:embedContent", exchange -> {
            try {
                Thread.sleep(4000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"embedding\":{\"values\":[1.0]}}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        // No-sleep factory: the retry policy must be exercised, but a timeout test
        // that sat through 2s + 4s of real backoff would be a 7-second test.
        GeminiProvider gemini = GeminiProvider.forTestsNoSleep(
                "k", "gemini-3.8-flash", "stalled", 30 /* chat */, 1 /* embed */,
                base("/v1beta/models/"), 2048, "low");

        long start = System.currentTimeMillis();
        Optional<double[]> out = gemini.embed("anything");
        long ms = System.currentTimeMillis() - start;

        assertTrue(out.isEmpty(), "a stalled embedding call must fail, not hang");
        // Retries multiply the per-attempt timeout by up to MAX_ATTEMPTS, so the
        // bound here is not 1 s any more. It is still far below one chat attempt
        // (30 s), which is exactly what this test proves: embed uses ITS timeout.
        assertTrue(ms < 3000L * RetryPolicy.MAX_ATTEMPTS,
                "embedding timeout must be the short one, took " + ms + "ms");
    }

    @Test
    void chatStillUsesTheLongerTimeout() {
        // Same stall, but chat gets the long timeout -> succeeds instead of timing out.
        server.createContext("/v1beta/models/chatty:generateContent", exchange -> {
            try {
                Thread.sleep(1200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"slow but fine\"}]},"
                    + "\"finishReason\":\"STOP\"}]}").getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        GeminiProvider gemini = GeminiProvider.forTestsWithTimeouts(
                "k", "chatty", "gemini-embedding-001", 30 /* chat */, 1 /* embed */,
                base("/v1beta/models/"), 2048, "low");

        assertEquals(Optional.of("slow but fine"), gemini.generate("s", "u", 0.5, 100),
                "chat must not be clipped by the embedding timeout");
    }
}
