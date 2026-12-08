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

    /** Every similarity we compute is text-vs-text, so one task type fits all. */
    private static final String TASK_TYPE = "SEMANTIC_SIMILARITY";

    private static final Logger log = LoggerFactory.getLogger(GeminiProvider.class);

    /** Last failure per operation; consumed by AiFailureRecorder. Never contains the key. */
    private final java.util.Map<String, String> lastFailure = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Integer> lastStatus = new java.util.concurrent.ConcurrentHashMap<>();

    private final String apiKey;
    private final String chatModel;
    private final String embedModel;
    /** Chat timeout: generation can legitimately take a while. */
    private final int timeoutSeconds;
    /** Embedding timeout: short, so a hung embedding call cannot stall an apply. */
    private final int embedTimeoutSeconds;
    private final String baseUrl;
    private final int embedDimensions;
    private final int maxOutputTokens;
    /** Already normalised: one of low/medium/high, or "" when thinkingConfig must be omitted. */
    private final String thinkingLevel;
    private final HttpClient http;
    private final ObjectMapper json;
    /** Sleep hook: real in production, a no-op in tests so the suite stays fast. */
    private final RetryPolicy.Sleeper sleeper;
    /** Optional direct sink for failure reasons; normally AiService copies them. */
    private final AiFailureRecorder recorder;

    @Autowired
    public GeminiProvider(
            @Value("${resumatch.ai.gemini.api-key:}") String apiKey,
            @Value("${resumatch.gemini.api-key:}") String legacyApiKey,
            @Value("${resumatch.ai.gemini.chat-model:gemini-3.8-flash}") String chatModel,
            @Value("${resumatch.ai.gemini.embed-model:gemini-embedding-001}") String embedModel,
            @Value("${resumatch.ai.gemini.embed-dimensions:768}") int embedDimensions,
            @Value("${resumatch.ai.max-output-tokens:2048}") int maxOutputTokens,
            @Value("${resumatch.ai.gemini.thinking-level:low}") String thinkingLevel,
            @Value("${resumatch.ai.timeout-seconds:60}") int timeoutSeconds,
            @Value("${resumatch.ai.embedding-timeout-seconds:15}") int embedTimeoutSeconds,
            @Value("${resumatch.ai.gemini.base-url:" + DEFAULT_BASE_URL + "}") String baseUrl) {
        this(resolveKey(apiKey, legacyApiKey), chatModel, embedModel, embedDimensions, maxOutputTokens,
                thinkingLevel, timeoutSeconds, embedTimeoutSeconds,
                baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.trim(),
                RetryPolicy.REAL_SLEEPER);
    }

    /** Test-only factory: lets unit tests point at a local mock server. */
    public static GeminiProvider forTests(String apiKey, String chatModel, String embedModel, int timeoutSeconds,
                                   String baseUrl, int maxOutputTokens, String thinkingLevel) {
        return new GeminiProvider(apiKey, chatModel, embedModel, 768, maxOutputTokens, thinkingLevel,
                timeoutSeconds, timeoutSeconds, baseUrl, RetryPolicy.REAL_SLEEPER);
    }

    /**
     * Test factory that does not sleep between retries. The schedule itself is
     * asserted directly in RetryPolicyTest; the provider tests only care about
     * WHICH attempts happen, so waiting 2-8 s each would be pure latency.
     */
    public static GeminiProvider forTestsNoSleep(String apiKey, String chatModel, String embedModel,
                                   int chatTimeoutSeconds, int embedTimeoutSeconds,
                                   String baseUrl, int maxOutputTokens, String thinkingLevel) {
        return new GeminiProvider(apiKey, chatModel, embedModel, 768, maxOutputTokens, thinkingLevel,
                chatTimeoutSeconds, embedTimeoutSeconds, baseUrl, millis -> { });
    }

    /** As above with a sleeper that records the waits instead of skipping them. */
    static GeminiProvider forTestsNoSleep(String apiKey, String chatModel, String embedModel,
                                   int chatTimeoutSeconds, int embedTimeoutSeconds,
                                   String baseUrl, int maxOutputTokens, String thinkingLevel,
                                   RetryPolicy.Sleeper sleeper) {
        return new GeminiProvider(apiKey, chatModel, embedModel, 768, maxOutputTokens, thinkingLevel,
                chatTimeoutSeconds, embedTimeoutSeconds, baseUrl, sleeper);
    }

    /** Test factory that also collects failure reasons directly (no AiService needed). */
    static GeminiProvider forTestsNoSleep(String apiKey, String chatModel, String embedModel,
                                   int chatTimeoutSeconds, int embedTimeoutSeconds,
                                   String baseUrl, int maxOutputTokens, String thinkingLevel,
                                   AiFailureRecorder recorder) {
        return new GeminiProvider(apiKey, chatModel, embedModel, 768, maxOutputTokens, thinkingLevel,
                chatTimeoutSeconds, embedTimeoutSeconds, baseUrl, millis -> { }, recorder);
    }

    /** Test-only factory when chat and embedding timeouts must differ. */
    public static GeminiProvider forTestsWithTimeouts(String apiKey, String chatModel, String embedModel,
                                   int chatTimeoutSeconds, int embedTimeoutSeconds,
                                   String baseUrl, int maxOutputTokens, String thinkingLevel) {
        return new GeminiProvider(apiKey, chatModel, embedModel, 768, maxOutputTokens, thinkingLevel,
                chatTimeoutSeconds, embedTimeoutSeconds, baseUrl, RetryPolicy.REAL_SLEEPER);
    }

    private GeminiProvider(String apiKey, String chatModel, String embedModel, int embedDimensions,
                           int maxOutputTokens, String thinkingLevel,
                           int timeoutSeconds, int embedTimeoutSeconds, String baseUrl,
                           RetryPolicy.Sleeper sleeper) {
        this(apiKey, chatModel, embedModel, embedDimensions, maxOutputTokens, thinkingLevel,
                timeoutSeconds, embedTimeoutSeconds, baseUrl, sleeper, null);
    }

    private GeminiProvider(String apiKey, String chatModel, String embedModel, int embedDimensions,
                           int maxOutputTokens, String thinkingLevel,
                           int timeoutSeconds, int embedTimeoutSeconds, String baseUrl,
                           RetryPolicy.Sleeper sleeper, AiFailureRecorder recorder) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.chatModel = chatModel;
        this.embedModel = embedModel;
        this.embedDimensions = Math.max(1, embedDimensions);
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.embedTimeoutSeconds = Math.max(1, embedTimeoutSeconds);
        this.baseUrl = baseUrl;
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
        this.thinkingLevel = normalizeThinkingLevel(thinkingLevel);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(10, this.timeoutSeconds)))
                .build();
        this.json = new ObjectMapper();
        this.sleeper = sleeper == null ? RetryPolicy.REAL_SLEEPER : sleeper;
        this.recorder = recorder;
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
        return generate(systemPrompt, userPrompt, temperature, maxTokens, timeoutSeconds);
    }

    @Override
    public Optional<String> generate(String systemPrompt, String userPrompt, double temperature,
                                     int maxTokens, int timeoutSeconds) {
        return generate(systemPrompt, userPrompt, temperature, maxTokens, timeoutSeconds,
                RetryPolicy.Budget.unlimited());
    }

    /**
     * The same call, inside a wall-clock deadline. Every attempt gets
     * {@code min(timeoutSeconds, time left)}, and a retry is only started when
     * its wait plus an attempt still fit. With an unlimited budget this behaves
     * exactly like the timeout-only call, which is what background work uses.
     */
    @Override
    public Optional<String> generate(String systemPrompt, String userPrompt, double temperature,
                                     int maxTokens, int timeoutSeconds, RetryPolicy.Budget budget) {
        if (!isConfigured()) {
            return Optional.empty();
        }
        RetryPolicy.Budget wall = budget == null ? RetryPolicy.Budget.unlimited() : budget;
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
            noteException(AiFailureRecorder.chatKey(), e);
            return Optional.empty();
        }

        URI uri = URI.create(baseUrl + chatModel + ":generateContent");

        // Retry transient upstream trouble (503 "high demand", 429, 500, timeouts)
        // with backoff. Without this, one busy minute silently loses every
        // candidate skill the verifier was asked about.
        for (int attempt = 1; attempt <= RetryPolicy.MAX_ATTEMPTS; attempt++) {
            if (attempt > 1 && !wall.allowsAttempt(1L)) {
                log.warn("gemini: chat giving up - time budget spent before attempt {}", attempt);
                return Optional.empty();
            }
            int thisTimeout = wall.attemptTimeoutSeconds(Math.max(1, timeoutSeconds), 1);
            try {
                HttpResponse<String> resp = http.send(request(uri, payload, thisTimeout),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() / 100 != 2) {
                    String detail = bodyError(resp.body());
                    noteFailure(AiFailureRecorder.chatKey(), resp.statusCode(),
                            AiFailureRecorder.http(resp.statusCode(), detail));
                    if (RetryPolicy.isRetryableStatus(resp.statusCode())
                            && attempt < RetryPolicy.MAX_ATTEMPTS) {
                        long retryAfter = RetryPolicy.parseRetryAfter(
                                resp.headers().firstValue("Retry-After").orElse(null));
                        long wait = RetryPolicy.delayMillis(attempt, retryAfter);
                        log.warn("gemini: chat failed (status={}, model={}, error={})",
                                resp.statusCode(), chatModel, detail);
                        if (!wall.allows(wait, 1000L)) {
                            log.warn("gemini: chat retry {} would pass the time budget (wait {} ms, {} ms left)",
                                    attempt, wait, wall.remainingMillis());
                            return Optional.empty();
                        }
                        if (!sleepBeforeRetry("chat", attempt, wait, "HTTP " + resp.statusCode())) {
                            return Optional.empty();
                        }
                        continue;
                    }
                    log.warn("gemini: chat failed (status={}, model={}, error={}) - gave up after {} attempt(s)",
                            resp.statusCode(), chatModel, detail, attempt);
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
                    noteFailure(AiFailureRecorder.chatKey(), resp.statusCode(), "empty response (finishReason="
                            + (finishReason.isEmpty() ? "unknown" : finishReason) + ")");
                    return Optional.empty();
                }
                return Optional.of(out);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                noteException(AiFailureRecorder.chatKey(), e);
                return Optional.empty();
            } catch (Exception e) {
                noteException(AiFailureRecorder.chatKey(), e);
                if (RetryPolicy.isRetryableException(e) && attempt < RetryPolicy.MAX_ATTEMPTS) {
                    log.warn("gemini: chat call failed (model={}, error={})", chatModel, shortError(e));
                    long wait = RetryPolicy.delayMillis(attempt, -1L);
                    if (!wall.allows(wait, 1000L)) {
                        log.warn("gemini: chat retry {} would pass the time budget (wait {} ms, {} ms left)",
                                attempt, wait, wall.remainingMillis());
                        return Optional.empty();
                    }
                    if (!sleepBeforeRetry("chat", attempt, wait, e.getClass().getSimpleName())) {
                        return Optional.empty();
                    }
                    continue;
                }
                log.warn("gemini: chat call failed (model={}, error={}) - gave up after {} attempt(s)",
                        chatModel, shortError(e), attempt);
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** Sleep between attempts. Returns false when the thread was interrupted. */
    private boolean sleepBeforeRetry(String what, int attempt, long waitMs, String why) {
        RetryPolicy.logRetry(log, "gemini", what, attempt, waitMs, why);
        try {
            sleeper.sleep(waitMs);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Single-text embedding. {@code taskType=SEMANTIC_SIMILARITY} is what we use
     * everywhere (resume chunk vs job text vs skill phrase), and
     * {@code outputDimensionality} keeps vectors small - cosine does not care
     * about magnitude, so no re-normalisation is needed.
     */
    @Override
    public Optional<double[]> embed(String text) {
        if (!isConfigured() || text == null || text.isBlank()) {
            return Optional.empty();
        }
        String payload;
        try {
            payload = json.writeValueAsString(Map.of(
                    "content", Map.of("parts", List.of(Map.of("text", text))),
                    "taskType", TASK_TYPE,
                    "outputDimensionality", embedDimensions));
        } catch (Exception e) {
            log.warn("gemini: could not build embed body: {}", shortError(e));
            noteException(AiFailureRecorder.embedKey(), e);
            return Optional.empty();
        }

        URI uri = URI.create(baseUrl + embedModel + ":embedContent");
        // Same transient-failure policy as chat and batch embed: 429/500/503 and
        // connect/timeout failures are worth three retries; a bad key is not.
        for (int attempt = 1; attempt <= RetryPolicy.MAX_ATTEMPTS; attempt++) {
            try {
                HttpResponse<String> resp = http.send(request(uri, payload, embedTimeoutSeconds),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() / 100 != 2) {
                    String detail = bodyError(resp.body());
                    log.warn("gemini: embed failed (status={}, model={}, error={})",
                            resp.statusCode(), embedModel, detail);
                    noteFailure(AiFailureRecorder.embedKey(), resp.statusCode(),
                            AiFailureRecorder.http(resp.statusCode(), detail));
                    if (RetryPolicy.isRetryableStatus(resp.statusCode())
                            && attempt < RetryPolicy.MAX_ATTEMPTS) {
                        long retryAfter = RetryPolicy.parseRetryAfter(
                                resp.headers().firstValue("Retry-After").orElse(null));
                        long wait = RetryPolicy.delayMillis(attempt, retryAfter);
                        if (!sleepBeforeRetry("embed", attempt, wait, "HTTP " + resp.statusCode())) {
                            return Optional.empty();
                        }
                        continue;
                    }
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
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                noteException(AiFailureRecorder.embedKey(), e);
                return Optional.empty();
            } catch (Exception e) {
                log.warn("gemini: embed call failed (model={}, error={})", embedModel, shortError(e));
                noteException(AiFailureRecorder.embedKey(), e);
                if (RetryPolicy.isRetryableException(e) && attempt < RetryPolicy.MAX_ATTEMPTS) {
                    long wait = RetryPolicy.delayMillis(attempt, -1L);
                    if (!sleepBeforeRetry("embed", attempt, wait, e.getClass().getSimpleName())) {
                        return Optional.empty();
                    }
                    continue;
                }
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Real batch endpoint: POST models/{model}:batchEmbedContents with one
     * request object per text. One HTTP round-trip instead of N, which is why
     * a new application costs ~2 embedding calls instead of ~12.
     */
    @Override
    public Optional<List<double[]>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Optional.of(List.of());
        }
        if (!isConfigured()) {
            return Optional.empty();
        }
        List<Map<String, Object>> requests = new java.util.ArrayList<>(texts.size());
        for (String text : texts) {
            requests.add(Map.of(
                    "model", "models/" + embedModel,
                    "content", Map.of("parts", List.of(Map.of("text", text == null ? "" : text))),
                    "taskType", TASK_TYPE,
                    "outputDimensionality", embedDimensions));
        }
        String payload;
        try {
            payload = json.writeValueAsString(Map.of("requests", requests));
        } catch (Exception e) {
            log.warn("gemini: could not build batch embed body: {}", shortError(e));
            noteException(AiFailureRecorder.embedKey(), e);
            return Optional.empty();
        }

        URI uri = URI.create(baseUrl + embedModel + ":batchEmbedContents");
        // Same transient-failure policy as chat: a 429 or a 503 on the one
        // embedding call an application makes should not silently cost that
        // application its semantic score. Non-transient statuses (400/401/403)
        // still fail on the first try.
        for (int attempt = 1; attempt <= RetryPolicy.MAX_ATTEMPTS; attempt++) {
            try {
                HttpResponse<String> resp = http.send(request(uri, payload, embedTimeoutSeconds),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() / 100 != 2) {
                    String detail = bodyError(resp.body());
                    noteFailure(AiFailureRecorder.embedKey(), resp.statusCode(),
                            AiFailureRecorder.http(resp.statusCode(), detail));
                    if (RetryPolicy.isRetryableStatus(resp.statusCode())
                            && attempt < RetryPolicy.MAX_ATTEMPTS) {
                        long retryAfter = RetryPolicy.parseRetryAfter(
                                resp.headers().firstValue("Retry-After").orElse(null));
                        long wait = RetryPolicy.delayMillis(attempt, retryAfter);
                        log.warn("gemini: batch embed failed (status={}, model={}, error={})",
                                resp.statusCode(), embedModel, detail);
                        if (!sleepBeforeRetry("batch embed", attempt, wait, "HTTP " + resp.statusCode())) {
                            return Optional.empty();
                        }
                        continue;
                    }
                    log.warn("gemini: batch embed failed (status={}, model={}, error={}) - gave up after {} attempt(s)",
                            resp.statusCode(), embedModel, detail, attempt);
                    return Optional.empty();
                }
                JsonNode embeddings = json.readTree(resp.body()).path("embeddings");
                if (!embeddings.isArray() || embeddings.size() != texts.size()) {
                    log.warn("gemini: batch embed returned {}{} vectors for {} texts (model={})",
                            embeddings.isArray() ? embeddings.size() : "no",
                            embeddings.isArray() ? "" : "n/a", texts.size(), embedModel);
                    return Optional.empty();
                }
                List<double[]> out = new java.util.ArrayList<>(texts.size());
                for (JsonNode emb : embeddings) {
                    JsonNode values = emb.path("values");
                    if (!values.isArray() || values.isEmpty()) {
                        log.warn("gemini: batch embed response missing a vector (model={})", embedModel);
                        return Optional.empty();
                    }
                    double[] vector = new double[values.size()];
                    for (int i = 0; i < vector.length; i++) {
                        vector[i] = values.get(i).asDouble();
                    }
                    out.add(vector);
                }
                return Optional.of(out);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                noteException(AiFailureRecorder.embedKey(), e);
                return Optional.empty();
            } catch (Exception e) {
                noteException(AiFailureRecorder.embedKey(), e);
                if (RetryPolicy.isRetryableException(e) && attempt < RetryPolicy.MAX_ATTEMPTS) {
                    log.warn("gemini: batch embed call failed (model={}, error={})", embedModel, shortError(e));
                    long wait = RetryPolicy.delayMillis(attempt, -1L);
                    if (!sleepBeforeRetry("batch embed", attempt, wait, e.getClass().getSimpleName())) {
                        return Optional.empty();
                    }
                    continue;
                }
                log.warn("gemini: batch embed call failed (model={}, error={}) - gave up after {} attempt(s)",
                        embedModel, shortError(e), attempt);
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private HttpRequest request(URI uri, String body, int timeoutForCall) {
        return HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .timeout(Duration.ofSeconds(timeoutForCall))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private static double clampTemperature(double t) {
        return Math.max(0.0, Math.min(2.0, t));
    }

    private void noteFailure(String operation, int status, String reason) {
        lastFailure.put(operation, reason);
        lastStatus.put(operation, status);
        if (recorder != null) {
            // Only set in tests and in the wiring AiService uses anyway; the
            // normal path copies these out through reportFailure().
            recorder.record(operation, reason, status);
        }
    }

    private void noteException(String operation, Exception e) {
        String msg = e.getMessage();
        String shortMsg = msg == null ? "" : (msg.length() > 180 ? msg.substring(0, 180) : msg);
        noteFailure(operation, 0, e.getClass().getSimpleName() + (shortMsg.isBlank() ? "" : ": " + shortMsg));
    }

    @Override
    public void reportFailure(AiFailureRecorder target, String operation) {
        AiFailureRecorder sink = target != null ? target : recorder;
        String reason = lastFailure.get(operation);
        if (reason != null && sink != null) {
            sink.record(operation, reason, lastStatus.getOrDefault(operation, 0));
        }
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
