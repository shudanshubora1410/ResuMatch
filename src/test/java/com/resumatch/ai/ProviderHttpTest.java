package com.resumatch.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
                "gemini-embedding-001", 5, base("/v1beta/models/"));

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
                "gemini-embedding-001", 5, base("/v1beta/models/"));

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
                "gemini-embedding-001", 5, base("/v1beta/models/"));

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
                "gemini-embedding-001", 5, base("/v1beta/models/"));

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
                base("/v1beta/models/"));

        assertEquals(Optional.empty(), gemini.generate("s", "u", 0.5, 10));
    }

    @Test
    void legacyKeyIsUsedWhenNewPropertyIsBlank() {
        // Public (Spring) constructor: args = new key, legacy key, chat model, embed model, timeout.
        GeminiProvider legacyOnly = new GeminiProvider("", "legacy-key",
                "gemini-3.8-flash", "gemini-embedding-001", 5, "");
        assertTrue(legacyOnly.isConfigured(), "resumatch.gemini.api-key must still configure the provider");

        GeminiProvider newWins = new GeminiProvider("new-key", "legacy-key",
                "gemini-3.8-flash", "gemini-embedding-001", 5, "");
        assertTrue(newWins.isConfigured());

        GeminiProvider neither = new GeminiProvider("", "",
                "gemini-3.8-flash", "gemini-embedding-001", 5, "");
        assertFalse(neither.isConfigured());
    }
}
