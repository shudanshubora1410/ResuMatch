package com.resumatch.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Groq via its OpenAI-compatible chat completions endpoint.
 * Pure JDK HttpClient + Jackson. No embedding support.
 */
@Component
public class GroqProvider implements AiProvider {

    /** Production endpoint; tests can point at a local mock server instead. */
    static final String DEFAULT_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions";

    private static final Logger log = LoggerFactory.getLogger(GroqProvider.class);

    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final String chatUrl;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public GroqProvider(
            @Value("${resumatch.ai.groq.api-key:}") String apiKey,
            @Value("${resumatch.ai.groq.model:openai/gpt-oss-120b}") String model,
            @Value("${resumatch.ai.timeout-seconds:60}") int timeoutSeconds,
            @Value("${resumatch.ai.groq.base-url:" + DEFAULT_CHAT_URL + "}") String baseUrl) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.chatUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_CHAT_URL : baseUrl.trim();
    }

    private GroqProvider(String apiKey, String model, int timeoutSeconds, String chatUrl, boolean testMode) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.chatUrl = chatUrl;
    }

    /** Test-only factory: lets unit tests point at a local mock server. */
    public static GroqProvider forTests(String apiKey, String model, int timeoutSeconds, String chatUrl) {
        return new GroqProvider(apiKey, model, timeoutSeconds, chatUrl, true);
    }

    @Override
    public String name() {
        return "groq";
    }

    @Override
    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    /** Last chat failure, consumed by AiFailureRecorder. Never contains the key. */
    private volatile String lastFailure;
    private volatile int lastStatus;

    @Override
    public void reportFailure(AiFailureRecorder recorder, String operation) {
        if (AiFailureRecorder.chatKey().equals(operation) && lastFailure != null && recorder != null) {
            recorder.record(operation, lastFailure, lastStatus);
        }
    }

    private void noteException(Exception e) {
        String msg = e.getMessage();
        String shortMsg = msg == null ? "" : (msg.length() > 180 ? msg.substring(0, 180) : msg);
        lastFailure = e.getClass().getSimpleName() + (shortMsg.isBlank() ? "" : ": " + shortMsg);
        lastStatus = 0;
    }

    @Override
    public Optional<String> generate(String systemPrompt, String userPrompt, double temperature, int maxTokens) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        String payload;
        try {
            payload = json.writeValueAsString(Map.of(
                    "model", model,
                    "messages", List.of(
                            Map.of("role", "system", "content", systemPrompt == null ? "" : systemPrompt),
                            Map.of("role", "user", "content", userPrompt == null ? "" : userPrompt)),
                    "temperature", Math.max(0.0, Math.min(2.0, temperature)),
                    "max_tokens", Math.max(1, maxTokens)));
        } catch (Exception e) {
            log.warn("groq: could not build request body: {}", shortError(e));
            noteException(e);
            return Optional.empty();
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(chatUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                log.warn("groq: chat failed (status={}, model={}, error={})",
                        resp.statusCode(), model, bodyError(resp.body()));
                lastFailure = AiFailureRecorder.http(resp.statusCode(), bodyError(resp.body()));
                lastStatus = resp.statusCode();
                return Optional.empty();
            }
            JsonNode text = json.readTree(resp.body())
                    .path("choices").path(0).path("message").path("content");
            String out = text.isMissingNode() ? "" : text.asText("").trim();
            if (out.isEmpty()) {
                log.warn("groq: chat returned no text (model={})", model);
                lastFailure = "empty response";
                lastStatus = resp.statusCode();
                return Optional.empty();
            }
            return Optional.of(out);
        } catch (Exception e) {
            log.warn("groq: chat call failed (model={}, error={})", model, shortError(e));
            noteException(e);
            return Optional.empty();
        }
    }

    /** Groq has no embeddings API. */
    @Override
    public Optional<double[]> embed(String text) {
        return Optional.empty();
    }

    /** First ~200 chars of an upstream error body; Groq never echoes the bearer token. */
    private String bodyError(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        String oneLine = body.replaceAll("\\s+", " ").trim();
        return oneLine.substring(0, Math.min(200, oneLine.length()));
    }

    private String shortError(Exception e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }
}
