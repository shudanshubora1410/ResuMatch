package com.resumatch.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Backwards-compatible facade kept so existing callers (and the
 * {@code /api/ai/suggest-description} JSON contract) keep working unchanged.
 *
 * <p>All real work now lives in {@link AiService} / the {@code AiProvider}s:
 * this class no longer talks HTTP itself. When no chat provider is configured
 * (or every provider fails) it returns the same deterministic stub text the
 * app shipped with.</p>
 */
@Service
public class GeminiService {
    private static final Logger log = LoggerFactory.getLogger(GeminiService.class);

    private static final String SYSTEM_PROMPT =
            "You are a recruiting copywriter. Write clear, professional, 200-300 word job descriptions. "
            + "Structure the response in these sections, each as a short paragraph or bullet list: "
            + "About the role, What you'll do, What we're looking for, Nice to have, What we offer. "
            + "Avoid hype words, avoid emojis, and do not include any salary information. "
            + "Output ONLY the job description text, no analysis or commentary before or after.";

    private final AiService ai;
    /** Thinking tokens are billed against this on Gemini 3.x, hence the generous default. */
    private final int maxOutputTokens;

    public GeminiService(AiService ai,
                         @Value("${resumatch.ai.max-output-tokens:2048}") int maxOutputTokens) {
        this.ai = ai;
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
    }

    /** True when at least one AI chat provider (Gemini or Groq) is configured. */
    public boolean isConfigured() {
        return ai.isChatConfigured();
    }

    /**
     * Generate a job description from a title + a few skills.
     * Returns the AI text when available, otherwise the deterministic stub.
     */
    public String suggestJobDescription(String title, List<String> skills, String employmentType) {
        String stub = stub(title, skills, employmentType);

        String userPrompt = "Write a job description for a " + safe(title) + " role (" + safe(employmentType) + "). "
                + "Required skills: " + String.join(", ", skills == null ? List.of() : skills) + ".";

        return ai.generate(SYSTEM_PROMPT, userPrompt, 0.6, maxOutputTokens).orElseGet(() -> {
            if (!ai.isChatConfigured()) {
                log.warn("No AI chat provider configured; returning stub description.");
            } else {
                log.warn("All AI chat providers failed; returning stub description.");
            }
            return stub;
        });
    }

    /** The original deterministic template — unchanged so output is identical to v1. */
    private static String stub(String title, List<String> skills, String employmentType) {
        return "We are hiring a " + title + ".\n\n" +
                "About the role:\n" +
                "You will work on a small, fast-moving team and own features end-to-end. " +
                "Expect a healthy mix of design, code, and collaboration.\n\n" +
                "What you'll do:\n" +
                "- Build and ship production-quality features\n" +
                "- Work closely with product and design to scope and iterate\n" +
                "- Write clean, well-tested code and review your peers'\n\n" +
                "What we're looking for:\n" +
                "- Solid grasp of: " + String.join(", ", skills == null ? List.of() : skills) + "\n" +
                "- Strong fundamentals and a learning mindset\n" +
                "- Clear written communication\n\n" +
                "Nice to have:\n" +
                "- Open-source contributions or side projects\n" +
                "- Internship or prior project experience\n\n" +
                "What we offer:\n" +
                "- Mentorship from senior engineers\n" +
                "- Flexible hours and a respectful, low-ego culture\n" +
                "- " + (employmentType == null ? "Full-time" : employmentType) + " role with growth opportunities";
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }
}
