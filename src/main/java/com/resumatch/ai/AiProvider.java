package com.resumatch.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One upstream AI backend (Gemini, Groq, ...).
 *
 * <p>Implementations must never throw for expected upstream failures — they
 * return {@link Optional#empty()} and log a short, secret-free diagnostic.
 * {@link AiService} is the only class the rest of the application should talk to.</p>
 */
public interface AiProvider {

    /** Stable identifier used in configuration, e.g. {@code "gemini"} or {@code "groq"}. */
    String name();

    /** True when this provider has everything it needs (an API key) to be called. */
    boolean isConfigured();

    /** Chat completion. Empty when the provider is not configured or the call fails. */
    Optional<String> generate(String systemPrompt, String userPrompt, double temperature, int maxTokens);

    /**
     * Chat completion with a caller-chosen per-call timeout. Implementations
     * that cannot vary their timeout use the default, which ignores it.
     */
    default Optional<String> generate(String systemPrompt, String userPrompt, double temperature,
                                      int maxTokens, int timeoutSeconds) {
        return generate(systemPrompt, userPrompt, temperature, maxTokens);
    }

    /**
     * Chat completion that must finish inside a wall-clock deadline.
     *
     * <p>Providers that implement the deadline use it to cap every attempt at
     * {@code min(timeoutSeconds, time left)} and to stop retrying once the wait
     * plus an attempt would overrun. The default keeps working providers
     * compiling: it ignores the budget and behaves like the timeout-only call,
     * which is right for anything background-only.</p>
     */
    default Optional<String> generate(String systemPrompt, String userPrompt, double temperature,
                                      int maxTokens, int timeoutSeconds, RetryPolicy.Budget budget) {
        return generate(systemPrompt, userPrompt, temperature, maxTokens, timeoutSeconds);
    }

    /**
     * Ask the provider to write down <em>why</em> the last call of
     * {@code operation} ({@link AiFailureRecorder#chatKey()} or
     * {@link AiFailureRecorder#embedKey()}) failed, as an "HTTP 429: ..." or
     * "HttpTimeoutException: ..." string. Providers that keep no state may
     * ignore this; it is best-effort diagnostics, never part of a decision.
     */
    default void reportFailure(AiFailureRecorder recorder, String operation) {
        // no-op
    }

    /** Text embedding. Providers without embedding support return {@link Optional#empty()}. */
    Optional<double[]> embed(String text);

    /**
     * Embed several texts in one call. Default implementation loops over
     * {@link #embed(String)}; providers with a real batch endpoint override it.
     *
     * <p>Returns empty when ANY text cannot be embedded — a partial vector list
     * would silently misalign with the input list.</p>
     */
    default Optional<List<double[]>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Optional.of(List.of());
        }
        List<double[]> out = new ArrayList<>(texts.size());
        for (String text : texts) {
            Optional<double[]> one = embed(text);
            if (one.isEmpty()) {
                return Optional.empty();
            }
            out.add(one.get());
        }
        return Optional.of(out);
    }
}
