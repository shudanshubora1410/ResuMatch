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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Gemini via the public REST API (v1beta). Pure JDK HttpClient + Jackson.
 *
 * <p>The key is sent in the {@code x-goog-api-key} header, never in the URL,
 * so it cannot leak into proxy/access logs or exception messages.</p>
 *
 * <p>On Gemini 3.x thinking models the thinking tokens are billed against
 * {@code maxOutputTokens}, so a small cap truncates the visible answer
 * ({@code finishReason=MAX_TOKENS}). We therefore default to a larger cap
 * ({@code resumatch.ai.max-output-tokens}) and send a low
 * {@code thinkingConfig.thinkingLevel} so less of that budget goes to
 * thinking. Truncation is logged as a WARN and the partial text is returned.</p>
 */
@Component
public class GeminiProvider implements AiProvider {

    /** Production base URL; tests (and OpenAI-compatible proxies) can override it. */
    static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models/";

    /** gemini-3.8-flash supports low, medium and high only - "minimal" is rejected with 400. */
    private static final Set<String> SUPPORTED_THINKING_LEVELS = Set.of("low", "medium", "high");

    private static final Logger log = LoggerFactory.getLogger(GeminiProvider.class);

    private final String apiKey;
    private final String chatModel;
    private final String embedModel;
    private final int timeoutSeconds;
    private final String baseUrl;
    private final int maxOutputTokens;
    /** Already normalised: one of low/medium/high, or "" when thinkingConfig must be omitted. */
    private final String thinkingLevel;
    private final HttpClient http;
    private final ObjectMapper json;

    @Autowired
    public GeminiProvider(
            @Value("${resumatch.ai.gemini.api-key:}") String apiKey,
            @Value("${resumatch.gemini.api-key:}") String legacyApiKey,
            @Value("${resumatch.ai.gemini.chat-model:gemini-3.8-flash}") String chatModel,
            @Value("${resumatch.ai.gemini.embed-model:gemini-embedding-001}") String embedModel,
            @Value("${resumatch.ai.max-output-tokens:2048}") int maxOutputTokens,
            @Value("${resumatch.ai.gemini.thinking-level:low}") String thinkingLevel,
            @Value("${resumatch.ai.timeout-seconds:20}") int timeoutSeconds,
            @Value("${resumatch.ai.gemini.base-url:" + DEFAULT_BASE_URL + "}") String baseUrl) {
        this(resolveKey(apiKey, legacyApiKey), chatModel, embedModel, maxOutputTokens, thinkingLevel,
                timeoutSeconds, baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.trim());
    }

    /** Test-only factory: lets unit tests point at a local mock server. */
    static GeminiProvider forTests(String apiKey, String chatModel, String embedModel, int timeoutSeconds,
                                   String baseUrl, int maxOutputTokens, String thinkingLevel) {
        return new GeminiProvider(apiKey, chatModel, embedModel, maxOutputTokens, thinkingLevel,
                timeoutSeconds, baseUrl);
    }

    private GeminiProvider(String apiKey, String chatModel, String embedModel, int maxOutputTokens,
                           String thinkingLevel, int timeoutSeconds, String baseUrl) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.chatModel = chatModel;
        this.embedModel = embedModel;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.baseUrl = baseUrl;
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
        this.thinkingLevel = normalizeThinkingLevel(thinkingLevel);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(10, this.timeoutSeconds)))
                .build();
        this.json = new ObjectMapper();
    }

    /** New property wins; the pre-v2 resumatch.gemini.api-key still works when it is empty. */
    private static String resolveKey(String apiKey, String legacyApiKey) {
        String primary = apiKey == null ? "" : apiKey.trim();
        if (!primary.isBlank()) {
            return primary;
        }
        return legacyApiKey == null ? "" : legacyApiKey.trim();
    }

    /**
     * Blank means "omit thinkingConfig". Unknown values (including "minimal", which
     * gemini-3.8-flash rejects with 400) are dropped so a bad env var cannot break chat.
     */
    private static String normalizeThinkingLevel(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return "";
        }
        if (!SUPPORTED_THINKING_LEVELS.contains(v)) {
            log.warn("gemini: thinking-level '{}' is not supported (low|medium|high) - omitting thinkingConfig", v);
            return "";
        }
        return v;
    }

    @Override
    public String name() {
        return "gemini";
    }

    @Override
    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    @Override
    public Optional<String> generate(String systemPrompt, String userPrompt, double temperature, int maxTokens) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        // Never exceed the configured cap; callers may ask for less.
        int effectiveMax = maxTokens > 0 ? Math.min(maxTokens, maxOutputTokens) : maxOutputTokens;

        Map<String, Object> request = new LinkedHashMap<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            // Gemini's native system-instruction slot, not a fake user turn.
            request.put("systemInstruction", Map.of(
                    "parts", List.of(Map.of("text", systemPrompt))));
        }
        request.put("contents", List.of(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", userPrompt == null ? "" : userPrompt)))));

        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("temperature", clampTemperature(temperature));
        generationConfig.put("maxOutputTokens", effectiveMax);
        if (!thinkingLevel.isEmpty()) {
            generationConfig.put("thinkingConfig", Map.of("thinkingLevel", thinkingLevel));
        }
        request.put("generationConfig", generationConfig);

        String payload;
        try {
            payload = json.writeValueAsString(request);
        } catch (Exception e) {
            log.warn("gemini: could not build request body: {}", shortError(e));
            return Optional.empty();
        }

        URI uri = URI.create(baseUrl + chatModel + ":generateContent");
        try {
            HttpResponse<String> resp = http.send(request(uri, payload), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                log.warn("gemini: chat failed (status={}, model={}, error={})",
                        resp.statusCode(), chatModel, bodyError(resp.body()));
                return Optional.empty();
            }
            JsonNode root = json.readTree(resp.body());
            String finishReason = root.path("candidates").path(0).path("finishReason").asText("");
            if ("MAX_TOKENS".equals(finishReason)) {
                // The visible answer was cut off - thinking tokens consume this budget too.
                log.warn("gemini: output truncated (provider=gemini, model={}, finishReason={}, "
                                + "maxOutputTokens={}) - returning partial text; raise resumatch.ai.max-output-tokens",
                        chatModel, finishReason, effectiveMax);
            }
            JsonNode text = root.path("candidates").path(0).path("content").path("parts").path(0).path("text");
            String out = text.isMissingNode() ? "" : text.asText("").trim();
            if (out.isEmpty()) {
                log.warn("gemini: chat returned no text (model={}, finishReason={})",
                        chatModel, finishReason.isEmpty() ? "unknown" : finishReason);
                return Optional.empty();
            }
            return Optional.of(out);
        } catch (Exception e) {
            log.warn("gemini: chat call failed (model={}, error={})", chatModel, shortError(e));
            return Optional.empty();
        }
    }

    @Override
    public Optional<double[]> embed(String text) {
        if (!isConfigured() || text == null || text.isBlank()) {
            return Optional.empty();
        }
        String payload;
        try {
            payload = json.writeValueAsString(Map.of("content", Map.of(
                    "parts", List.of(Map.of("text", text)))));
        } catch (Exception e) {
            log.warn("gemini: could not build embed body: {}", shortError(e));
            return Optional.empty();
        }

        URI uri = URI.create(baseUrl + embedModel + ":embedContent");
        try {
            HttpResponse<String> resp = http.send(request(uri, payload), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                log.warn("gemini: embed failed (status={}, model={}, error={})",
                        resp.statusCode(), embedModel, bodyError(resp.body()));
                return Optional.empty();
            }
            JsonNode values = json.readTree(resp.body()).path("embedding").path("values");
            if (!values.isArray() || values.isEmpty()) {
                log.warn("gemini: embed returned no vector (model={})", embedModel);
                return Optional.empty();
            }
            double[] vector = new double[values.size()];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = values.get(i).asDouble();
            }
            return Optional.of(vector);
        } catch (Exception e) {
            log.warn("gemini: embed call failed (model={}, error={})", embedModel, shortError(e));
            return Optional.empty();
        }
    }

    private HttpRequest request(URI uri, String body) {
        return HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private static double clampTemperature(double t) {
        return Math.max(0.0, Math.min(2.0, t));
    }

    /** First ~200 chars of an upstream error body; never contains the key (it travels in a header). */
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
