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
    /** Wall-clock ceiling for one user-facing call; 0 or less would be nonsense. */
    private final long interactiveBudgetSeconds;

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
     * Providers that recently told us not to bother (403/401) or failed their
     * whole retry schedule. Skipped instantly while paused; see
     * {@link ProviderCooldown}.
     */
    private final ProviderCooldown cooldown = new ProviderCooldown();

    /** Default wall-clock ceiling for one user-facing chat call. */
    public static final long DEFAULT_INTERACTIVE_BUDGET_SECONDS = 20L;

    /** Why the last chat call produced nothing, when the reason is ours not the provider's. */
    private volatile String lastBudgetedFailure;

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
                     int embedCacheEntries,
                     @Value("${resumatch.ai.interactive-budget-seconds:" + DEFAULT_INTERACTIVE_BUDGET_SECONDS + "}")
                     long interactiveBudgetSeconds) {
        this(discoveredProviders, chatProvider, embeddingProvider, fallbackEnabled, embedCacheEntries,
                true, interactiveBudgetSeconds);
    }

    /** Test/preview hook: same wiring with the default cache size. */
    public AiService(List<AiProvider> discoveredProviders, String chatProvider, String embeddingProvider,
                     boolean fallbackEnabled) {
        this(discoveredProviders, chatProvider, embeddingProvider, fallbackEnabled,
                DEFAULT_EMBED_CACHE_ENTRIES, true, DEFAULT_INTERACTIVE_BUDGET_SECONDS);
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
                embedCacheEntries, true, DEFAULT_INTERACTIVE_BUDGET_SECONDS);
    }

    /** Test hook with an explicit interactive budget. */
    public static AiService forTests(List<AiProvider> discoveredProviders, String chatProvider,
                                     String embeddingProvider, boolean fallbackEnabled,
                                     int embedCacheEntries, long interactiveBudgetSeconds) {
        return new AiService(discoveredProviders, chatProvider, embeddingProvider, fallbackEnabled,
                embedCacheEntries, true, interactiveBudgetSeconds);
    }

    private AiService(List<AiProvider> discoveredProviders, String chatProvider, String embeddingProvider,
                      boolean fallbackEnabled, int embedCacheEntries, boolean markerIgnoredForOverloads,
                      long interactiveBudgetSeconds) {
        this.interactiveBudgetSeconds = Math.max(1L, interactiveBudgetSeconds);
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

    // ------------------------------------------------------- user-facing path

    /**
     * Chat for something a human is waiting on, inside a wall-clock deadline.
     *
     * <p>Everything the old path did is unchanged - same providers, same order,
     * same fallback - except that every step is measured against a deadline that
     * covers all of it: every attempt, every backoff wait, and the fallback
     * provider. A provider's own retry loop receives {@code min(normalTimeout,
     * timeLeft)} and is told where the budget ends, so it cannot spend more than
     * it was given.</p>
     *
     * <p>When the budget runs out the answer is "no reply" with a reason the page
     * can show, and the caller's deterministic fallback runs. That is the whole
     * point: a user must never watch a spinner for three minutes so that a
     * keyword parser can answer the question the AI was going to answer.</p>
     */
    public Optional<String> generateInteractive(String systemPrompt, String userPrompt,
                                                double temperature, int maxTokens) {
        return generateInteractive(systemPrompt, userPrompt, temperature, maxTokens,
                (int) Math.max(1L, interactiveBudgetSeconds));
    }

    /**
     * As above, but the caller keeps its own normal per-call timeout, which is
     * only cut down when the deadline is genuinely closer than that. A verifier
     * that wants 20 s still asks for 20 s; it just cannot have 20 s when only 8
     * remain.
     */
    public Optional<String> generateInteractive(String systemPrompt, String userPrompt,
                                                double temperature, int maxTokens,
                                                int normalTimeoutSeconds) {
        TimeBudget budget = TimeBudget.ofSeconds(interactiveBudgetSeconds);
        return generateWithin(systemPrompt, userPrompt, temperature, maxTokens, budget,
                normalTimeoutSeconds);
    }

    public Optional<String> generateWithin(String systemPrompt, String userPrompt,
                                           double temperature, int maxTokens, TimeBudget budget) {
        return generateWithin(systemPrompt, userPrompt, temperature, maxTokens, budget,
                (int) Math.max(1L, interactiveBudgetSeconds));
    }

    /** As above with a caller-supplied deadline, e.g. one shared with a sibling call. */
    public Optional<String> generateWithin(String systemPrompt, String userPrompt,
                                           double temperature, int maxTokens, TimeBudget budget,
                                           int normalTimeoutSeconds) {
        lastBudgetedFailure = null;
        if (budget == null) {
            budget = TimeBudget.unlimited();
        }
        if (NONE.equals(chatProviderName)) {
            lastBudgetedFailure = "AI is switched off";
            return Optional.empty();
        }

        AiProvider primary = providers.get(chatProviderName);
        boolean triedSomething = false;

        if (primary != null && primary.isConfigured()) {
            if (cooldown.isPaused(primary.name())) {
                log.info("ai: {} is paused ({}), skipping it", primary.name(),
                        cooldown.pausedReason(primary.name()));
                lastBudgetedFailure = "AI busy, time budget used";
            } else {
                triedSomething = true;
                Optional<String> out = tryGenerateBudgeted(primary, systemPrompt, userPrompt,
                        temperature, maxTokens, budget, normalTimeoutSeconds);
                if (out.isPresent()) {
                    cooldown.recordSuccess(primary.name());
                    return out;
                }
                log.warn("ai: primary chat provider '{}' returned nothing inside the budget", primary.name());
                primary.reportFailure(failures, AiFailureRecorder.chatKey());
                // Order matters: a 401/403 must set the long pause, and the short
                // "failed after its retries" pause must not overwrite it.
                if (!recordStatusFromLastFailure(primary)) {
                    cooldown.recordFailure(primary.name());
                }
            }
        } else if (primary == null) {
            log.warn("ai: chat provider '{}' is not configured", chatProviderName);
        }

        if (!fallbackEnabled || !budget.allowsAttempt(1000L)) {
            // Nothing left to give the fallback. Say so rather than start a call
            // that can only time out while the user waits.
            if (budget.isExpired() || budget.remainingMillis() < 1000L) {
                lastBudgetedFailure = "AI busy, time budget used";
                log.warn("ai: {} - not starting the fallback provider", lastBudgetedFailure);
            } else if (!triedSomething && lastBudgetedFailure == null) {
                lastBudgetedFailure = "AI is not configured";
            }
            return Optional.empty();
        }

        for (AiProvider candidate : providers.values()) {
            if (candidate == primary || !candidate.isConfigured()) {
                continue;
            }
            if (cooldown.isPaused(candidate.name())) {
                log.info("ai: {} is paused ({}), skipping the fallback", candidate.name(),
                        cooldown.pausedReason(candidate.name()));
                continue;
            }
            if (!budget.allowsAttempt(1000L)) {
                lastBudgetedFailure = "AI busy, time budget used";
                log.warn("ai: {} before fallback '{}'", lastBudgetedFailure, candidate.name());
                break;
            }
            triedSomething = true;
            log.info("ai: falling back to chat provider '{}'", candidate.name());
            Optional<String> out = tryGenerateBudgeted(candidate, systemPrompt, userPrompt,
                    temperature, maxTokens, budget, normalTimeoutSeconds);
            if (out.isPresent()) {
                cooldown.recordSuccess(candidate.name());
                return out;
            }
            log.warn("ai: fallback chat provider '{}' returned nothing", candidate.name());
            if (!recordStatusFromLastFailure(candidate)) {
                cooldown.recordFailure(candidate.name());
            }
        }

        if (lastBudgetedFailure == null) {
            lastBudgetedFailure = budget.isExpired()
                    ? "AI busy, time budget used"
                    : (triedSomething ? "AI did not answer" : "AI is not configured");
        }
        return Optional.empty();
    }

    /**
     * One provider, inside the deadline. Every attempt is capped at the time
     * left; a retry is only started when the wait plus the attempt still fits.
     */
    private Optional<String> tryGenerateBudgeted(AiProvider provider, String systemPrompt,
                                                 String userPrompt, double temperature,
                                                 int maxTokens, TimeBudget budget,
                                                 int normalTimeoutSeconds) {
        // The caller's own preference, cut down to what the deadline allows.
        int attemptSeconds = budget.attemptTimeoutSeconds(
                normalTimeoutSeconds, MIN_INTERACTIVE_ATTEMPT_SECONDS);
        // Providers get a per-call timeout and a RetryPolicy account that knows
        // where the wall is, so their internal retries stop at the same place.
        providerChatCalls.incrementAndGet();
        try {
            Optional<String> out = provider.generate(systemPrompt, userPrompt, temperature, maxTokens,
                    attemptSeconds, new RetryPolicy.Budget() {
                        @Override
                        public long remainingMillis() {
                            return budget.remainingMillis();
                        }

                        @Override
                        public boolean allowsAttempt(long attemptMillis) {
                            return budget.allowsAttempt(attemptMillis);
                        }
                    });
            if (out.isPresent()) {
                return out;
            }
            // Handled by the caller, which knows whether this was the primary or
            // a fallback and can apply the right pause.
            return Optional.empty();
        } catch (RuntimeException e) {
            log.warn("ai: provider '{}' threw {} - treating as failure",
                    provider.name(), e.getClass().getSimpleName());
            failures.record(AiFailureRecorder.chatKey(), e.getClass().getSimpleName(), 0);
            return Optional.empty();
        }
    }

    /**
     * A 401/403 in the provider's last failure means stop calling it for the long
     * pause. Returns true when that is what happened, so the caller does not
     * stack the shorter failure pause on top.
     */
    private boolean recordStatusFromLastFailure(AiProvider provider) {
        AiFailureRecorder.Failure f = failures.last(AiFailureRecorder.chatKey());
        if (f != null && (f.status() == 401 || f.status() == 403)) {
            cooldown.recordStatus(provider.name(), f.status());
            return true;
        }
        return false;
    }

    /** Shortest attempt worth starting; below this a timeout is guaranteed. */
    static final int MIN_INTERACTIVE_ATTEMPT_SECONDS = 2;

    /** Why the last interactive call produced nothing. Null when it succeeded. */
    public String lastInteractiveFailure() {
        return lastBudgetedFailure;
    }

    public long interactiveBudgetSeconds() {
        return interactiveBudgetSeconds;
    }

    /** Provider pause state, for GET /api/ai/status. */
    public java.util.Map<String, Object> cooldownSnapshot() {
        return cooldown.snapshot();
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
