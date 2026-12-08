package com.resumatch.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The single entry point every AI feature should call.
 *
 * <p>Chat: tries the provider selected by {@code resumatch.ai.chat-provider};
 * on failure/empty and with {@code resumatch.ai.fallback-enabled=true} it
 * tries the other chat provider if that one is configured. If nothing works
 * it returns {@link Optional#empty()} so callers can use their own
 * deterministic fallback.</p>
 *
 * <p>Embeddings: uses {@code resumatch.ai.embedding-provider} and caches
 * results in memory, keyed by the SHA-256 of the text, to save free-tier
 * quota. The cache is best-effort and bounded.</p>
 *
 * <p>Nothing in here logs prompts/key material — only provider names,
 * status codes and short error strings (logged by the providers).</p>
 */
@Service
public class AiService {

    public static final String NONE = "none";
    /** Default embedding-cache size. One entry is a 768-float vector (~6 KB), so ~12 MB. */
    public static final int DEFAULT_EMBED_CACHE_ENTRIES = 2000;

    private static final Logger log = LoggerFactory.getLogger(AiService.class);

    private final Map<String, AiProvider> providers = new LinkedHashMap<>();
    private final String chatProviderName;
    private final String embeddingProviderName;
    private final boolean fallbackEnabled;

    /**
     * SHA-256(text) -> embedding vector. Bounded LRU (access-ordered map): once
     * the cap is reached the least-recently-used entry is dropped, so a
     * long-running process cannot grow without limit as new resumes arrive.
     * Synchronized rather than lock-free on purpose - embedding calls are rare
     * (one batch per application), so contention is a non-issue and the
     * eviction order stays exact.
     */
    private final Map<String, double[]> embeddingCache;
    private final int embedCacheEntries;

    /** Best-effort record of why the last chat/embed call failed. Diagnostics only. */
    private final AiFailureRecorder failures = new AiFailureRecorder();

    /**
     * Batch embed calls that actually reached the provider. A cache hit does
     * not count, which is what makes this a useful quota number.
     */
    /** Every chat attempt that reached a provider, including failed ones. */
    private final java.util.concurrent.atomic.AtomicInteger providerChatCalls =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger providerEmbedCalls =
            new java.util.concurrent.atomic.AtomicInteger();

    @Autowired
    public AiService(List<AiProvider> discoveredProviders,
                     @Value("${resumatch.ai.chat-provider:gemini}") String chatProvider,
                     @Value("${resumatch.ai.embedding-provider:gemini}") String embeddingProvider,
                     @Value("${resumatch.ai.fallback-enabled:true}") boolean fallbackEnabled,
                     @Value("${resumatch.ai.embed-cache-entries:" + DEFAULT_EMBED_CACHE_ENTRIES + "}")
                     int embedCacheEntries) {
        this(discoveredProviders, chatProvider, embeddingProvider, fallbackEnabled, embedCacheEntries, true);
    }

    /** Test/preview hook: same wiring with the default cache size. */
    public AiService(List<AiProvider> discoveredProviders, String chatProvider, String embeddingProvider,
                     boolean fallbackEnabled) {
        this(discoveredProviders, chatProvider, embeddingProvider, fallbackEnabled,
                DEFAULT_EMBED_CACHE_ENTRIES, true);
    }

    /**
     * Test hook with an explicit cache size. A factory, not a constructor: the
     * @Autowired constructor already has this parameter list, and two constructors
     * with the same signature is a compile error.
     */
    public static AiService forTests(List<AiProvider> discoveredProviders, String chatProvider,
                                     String embeddingProvider, boolean fallbackEnabled,
                                     int embedCacheEntries) {
        return new AiService(discoveredProviders, chatProvider, embeddingProvider, fallbackEnabled,
                embedCacheEntries, true);
    }

    private AiService(List<AiProvider> discoveredProviders, String chatProvider, String embeddingProvider,
                      boolean fallbackEnabled, int embedCacheEntries, boolean markerIgnoredForOverloads) {
        for (AiProvider provider : discoveredProviders) {
            providers.put(provider.name(), provider);
        }
        this.embedCacheEntries = Math.max(1, embedCacheEntries);
        this.embeddingCache = Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, double[]> eldest) {
                        return size() > AiService.this.embedCacheEntries;
                    }
                });
        this.chatProviderName = normalize(chatProvider, true);
        this.embeddingProviderName = normalize(embeddingProvider, false);
        this.fallbackEnabled = fallbackEnabled;
        if (NONE.equals(this.chatProviderName)) {
            log.warn("ai: chat provider disabled by configuration (resumatch.ai.chat-provider=none)");
        }
        if (NONE.equals(this.embeddingProviderName)) {
            log.info("ai: embeddings disabled by configuration");
        }
        log.info("ai: chat provider={} (configured={}), embedding provider={} (configured={}), fallback={}",
                this.chatProviderName, isChatConfigured(),
                this.embeddingProviderName, isEmbeddingConfigured(), fallbackEnabled);
    }

    // ------------------------------------------------------------------ chat

    /**
     * Generate text. Never throws: any provider error becomes an empty result.
     */
    public Optional<String> generate(String systemPrompt, String userPrompt, double temperature, int maxTokens) {
        return generate(systemPrompt, userPrompt, temperature, maxTokens, 0);
    }

    /**
     * Generate text with a per-call timeout in seconds (0 = the provider
     * default). Used by the semantic verifier, which must not wait 60 s for a
     * score the user is looking at.
     */
    public Optional<String> generate(String systemPrompt, String userPrompt, double temperature,
                                     int maxTokens, int timeoutSeconds) {
        if (NONE.equals(chatProviderName)) {
            // Explicitly disabled by configuration: no primary, no fallback.
            return Optional.empty();
        }
        AiProvider primary = providers.get(chatProviderName);
        if (primary != null && primary.isConfigured()) {
            Optional<String> out = tryGenerate(primary, systemPrompt, userPrompt,
                    temperature, maxTokens, timeoutSeconds);
            if (out.isPresent()) {
                return out;
            }
            log.warn("ai: primary chat provider '{}' returned nothing", primary.name());
            primary.reportFailure(failures, AiFailureRecorder.chatKey());
        } else {
            log.warn("ai: chat provider '{}' is not configured", chatProviderName);
            failures.record(AiFailureRecorder.chatKey(),
                    "chat provider '" + chatProviderName + "' is not configured", 0);
        }

        if (!fallbackEnabled) {
            return Optional.empty();
        }
        for (AiProvider candidate : providers.values()) {
            if (candidate == primary || !candidate.isConfigured()) {
                continue;
            }
            log.info("ai: falling back to chat provider '{}'", candidate.name());
            Optional<String> out = tryGenerate(candidate, systemPrompt, userPrompt,
                    temperature, maxTokens, timeoutSeconds);
            if (out.isPresent()) {
                return out;
            }
            log.warn("ai: fallback chat provider '{}' returned nothing", candidate.name());
        }
        return Optional.empty();
    }

    private Optional<String> tryGenerate(AiProvider provider, String systemPrompt, String userPrompt,
                                         double temperature, int maxTokens, int timeoutSeconds) {
        providerChatCalls.incrementAndGet();
        try {
            return timeoutSeconds > 0
                    ? provider.generate(systemPrompt, userPrompt, temperature, maxTokens, timeoutSeconds)
                    : provider.generate(systemPrompt, userPrompt, temperature, maxTokens);
        } catch (RuntimeException e) {
            log.warn("ai: provider '{}' threw {} — treating as failure",
                    provider.name(), e.getClass().getSimpleName());
            failures.record(AiFailureRecorder.chatKey(),
                    e.getClass().getSimpleName(), 0);
            return Optional.empty();
        }
    }

    /**
     * Chat calls that reached a provider since JVM start, whichever one answered.
     * Pair with a snapshot to count one sweep; unlike a verifier's own counter,
     * this includes every application scored during the sweep as well.
     */
    public int chatCalls() {
        return providerChatCalls.get();
    }

    /** Batch embed calls that reached the provider since JVM start. Cache hits excluded. */
    public int providerEmbeddingCalls() {
        return providerEmbedCalls.get();
    }

    /**
     * True when this exact text is already in the embedding cache. Used by the
     * calibration leakage check, which needs to prove a second embed of the same
     * text costs nothing - call counters alone cannot show that.
     */
    public boolean hasCachedEmbedding(String text) {
        return text != null && cacheGet(sha256(text)) != null;
    }

    /** Why did the last chat call fail? Null when there is nothing recorded. */
    public String lastChatFailure() {
        return failures.describe(AiFailureRecorder.chatKey());
    }

    /** Why did the last embedding call fail? Null when there is nothing recorded. */
    public String lastEmbedFailure() {
        return failures.describe(AiFailureRecorder.embedKey());
    }

    /** Clear both failure slots; call before a batch that is about to be reported on. */
    public void resetFailures() {
        failures.clear(AiFailureRecorder.chatKey());
        failures.clear(AiFailureRecorder.embedKey());
    }

    /**
     * The shared failure recorder. The verifier reads the chat reason through
     * {@link #lastChatFailure()}; nothing else needs this.
     */
    AiFailureRecorder failureRecorder() {
        return failures;
    }

    // ------------------------------------------------------------- embeddings

    /**
     * Embed text, with an in-memory SHA-256-keyed cache. Empty when the
     * embedding provider is not configured or the upstream call fails.
     */
    public Optional<double[]> embed(String text) {
        AiProvider provider = providers.get(embeddingProviderName);
        if (provider == null || !provider.isConfigured() || text == null || text.isBlank()) {
            return Optional.empty();
        }
        String key = sha256(text);
        double[] cached = cacheGet(key);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<double[]> fresh;
        try {
            fresh = provider.embed(text);
        } catch (RuntimeException e) {
            log.warn("ai: provider '{}' threw {} during embed — treating as failure",
                    provider.name(), e.getClass().getSimpleName());
            failures.record(AiFailureRecorder.embedKey(), e.getClass().getSimpleName(), 0);
            return Optional.empty();
        }
        if (fresh.isEmpty()) {
            provider.reportFailure(failures, AiFailureRecorder.embedKey());
            if (failures.last(AiFailureRecorder.embedKey()) == null) {
                failures.record(AiFailureRecorder.embedKey(), "provider returned no vector", 0);
            }
            return Optional.empty();
        }
        double[] vector = fresh.get();
        cachePut(key, vector);
        return Optional.of(vector.clone());
    }

    /**
     * Embed several texts, reusing the per-text SHA-256 cache. Only the texts
     * that are not cached yet are sent upstream, and their vectors are cached
     * on the way back. Returns empty on ANY failure (no retries) so callers
     * can fall back to their deterministic path.
     */
    public Optional<List<double[]>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Optional.of(List.of());
        }
        AiProvider provider = providers.get(embeddingProviderName);
        if (provider == null || !provider.isConfigured()) {
            return Optional.empty();
        }

        String[] keys = new String[texts.size()];
        double[][] resolved = new double[texts.size()][];
        List<Integer> missingIdx = new ArrayList<>();
        List<String> missingTexts = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            String text = texts.get(i);
            if (text == null || text.isBlank()) {
                return Optional.empty();
            }
            keys[i] = sha256(text);
            double[] hit = cacheGet(keys[i]);
            if (hit != null) {
                resolved[i] = hit;
            } else {
                missingIdx.add(i);
                missingTexts.add(text);
            }
        }
        if (!missingTexts.isEmpty()) {
            Optional<List<double[]>> fresh;
            try {
                providerEmbedCalls.incrementAndGet();
                fresh = provider.embedBatch(missingTexts);
            } catch (RuntimeException e) {
                log.warn("ai: provider '{}' threw {} during embedBatch — treating as failure",
                        provider.name(), e.getClass().getSimpleName());
                failures.record(AiFailureRecorder.embedKey(), e.getClass().getSimpleName(), 0);
                return Optional.empty();
            }
            if (fresh.isEmpty() || fresh.get().size() != missingTexts.size()) {
                fresh = Optional.empty();
            }
            if (fresh.isEmpty()) {
                // Ask the provider to explain itself; falls back to a plain reason.
                provider.reportFailure(failures, AiFailureRecorder.embedKey());
                if (failures.last(AiFailureRecorder.embedKey()) == null) {
                    failures.record(AiFailureRecorder.embedKey(),
                            "provider returned no vectors", 0);
                }
                return Optional.empty();
            }
            List<double[]> vectors = fresh.get();
            for (int j = 0; j < missingIdx.size(); j++) {
                double[] vector = vectors.get(j);
                int idx = missingIdx.get(j);
                resolved[idx] = vector;
                cachePut(keys[idx], vector);
            }
        }
        List<double[]> out = new ArrayList<>(resolved.length);
        for (double[] v : resolved) {
            out.add(v.clone());
        }
        return Optional.of(out);
    }

    /** Store a clone so callers cannot mutate cached state. LRU eviction is automatic. */
    private void cachePut(String key, double[] vector) {
        synchronized (embeddingCache) {
            embeddingCache.put(key, vector.clone());
        }
    }

    /**
     * Read a clone, or null on a miss. Synchronized because this is an
     * access-ordered map: a plain get() mutates the eviction order.
     */
    private double[] cacheGet(String key) {
        synchronized (embeddingCache) {
            double[] hit = embeddingCache.get(key);
            return hit == null ? null : hit.clone();
        }
    }

    // ----------------------------------------------------------------- status

    /** Name of the chat provider chosen by configuration ({@code gemini}, {@code groq} or {@code none}). */
    public String chatProviderName() {
        return chatProviderName;
    }

    /** True when at least one chat provider has a usable key. */
    public boolean isChatConfigured() {
        return providers.values().stream().anyMatch(AiProvider::isConfigured);
    }

    /** Name of the embedding provider chosen by configuration ({@code gemini} or {@code none}). */
    public String embeddingProviderName() {
        return embeddingProviderName;
    }

    /** True when the selected embedding provider has a usable key. */
    public boolean isEmbeddingConfigured() {
        AiProvider p = providers.get(embeddingProviderName);
        return p != null && p.isConfigured();
    }

    public boolean isFallbackEnabled() {
        return fallbackEnabled;
    }

    /**
     * Human-readable name of whichever chat provider would actually be tried
     * first (the configured one if it has a key, else a configured fallback).
     * Used in score explanations; never exposes a key.
     */
    public String activeChatProviderName() {
        if (NONE.equals(chatProviderName)) {
            return NONE;
        }
        AiProvider primary = providers.get(chatProviderName);
        if (primary != null && primary.isConfigured()) {
            return chatProviderName;
        }
        if (fallbackEnabled) {
            for (AiProvider candidate : providers.values()) {
                if (candidate.isConfigured()) {
                    return candidate.name();
                }
            }
        }
        return NONE;
    }

    /** Current number of cached vectors (tests and diagnostics). */
    int embeddingCacheSize() {
        synchronized (embeddingCache) {
            return embeddingCache.size();
        }
    }

    // ----------------------------------------------------------------- helpers

    /**
     * Lower-cases and validates a provider name.
     * Chat: gemini | groq | none. Embeddings: gemini | none (groq has none).
     */
    private static String normalize(String raw, boolean chat) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return NONE;
        }
        if ("gemini".equals(v) || "groq".equals(v)) {
            if (!chat && "groq".equals(v)) {
                log.warn("ai: groq has no embeddings API; using 'none' for embedding-provider");
                return NONE;
            }
            return v;
        }
        if (!NONE.equals(v)) {
            log.warn("ai: unknown provider '{}' in configuration; using 'none'", v);
        }
        return NONE;
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 always available", e);
        }
    }
}
