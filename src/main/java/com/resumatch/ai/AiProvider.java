package com.resumatch.ai;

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

    /** Text embedding. Providers without embedding support return {@link Optional#empty()}. */
    Optional<double[]> embed(String text);
}
