package com.resumatch.jd;

import com.resumatch.ai.AiProvider;
import com.resumatch.ai.AiService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Caching matters for cost and speed: pasting the same advert twice should not
 * buy a second AI call. These tests also check the cache never keeps the JD text.
 */
class JdParseCacheTest {

    private static class CountingProvider implements AiProvider {
        final AtomicInteger calls = new AtomicInteger();
        @Override public String name() { return "gemini"; }
        @Override public boolean isConfigured() { return true; }
        @Override public Optional<String> generate(String s, String u, double t, int m) {
            calls.incrementAndGet();
            return Optional.of("{\"requiredSkills\":[\"Java\"],\"bonusSkills\":[]}");
        }
        @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
    }

    private static final String JD = "Requirements: Java. Nice to have: Docker.";
    private static final String JD_OTHER = "Requirements: Baking. Nice to have: Pastry.";

    @Test
    void theSameTextHitsTheCacheAndMakesOneAiCall() {
        CountingProvider provider = new CountingProvider();
        AiService ai = AiService.forTests(List.of(provider), "gemini", "gemini", false, 8);
        JdParseCache cache = new JdParseCache(10);

        ParsedJob first = cache.get(JD, null, null);
        assertNull(first, "empty cache must miss");
        first = new JdAiParser(ai, new JdRuleParser(JdRuleParserTest.aliasService()),
                JdRuleParserTest.aliasService()).parse(JD, null, null);
        cache.put(JD, null, null, first);

        ParsedJob second = cache.get(JD, null, null);
        assertNotNull(second, "same text must hit");
        assertEquals(first.requiredSkills, second.requiredSkills);

        // Only the first parse reached the model.
        assertEquals(1, provider.calls.get());
    }

    @Test
    void aDifferentTextIsADifferentEntry() {
        JdParseCache cache = new JdParseCache(10);
        cache.put(JD, null, null, new ParsedJob());
        assertNull(cache.get(JD_OTHER, null, null));
    }

    @Test
    void aDifferentTitleIsADifferentEntry() {
        JdParseCache cache = new JdParseCache(10);
        cache.put(JD, "Backend Engineer", "Acme", new ParsedJob());
        assertNull(cache.get(JD, null, null),
                "a typed title changes the parsed result, so it must be part of the key");
        assertNull(cache.get(JD, "Backend Engineer", "Other Co"));
        assertNotNull(cache.get(JD, "Backend Engineer", "Acme"));
    }

    @Test
    void theCacheIsBounded() {
        JdParseCache cache = new JdParseCache(3);
        for (int i = 0; i < 20; i++) {
            cache.put("job description number " + i, null, null, new ParsedJob());
        }
        assertEquals(3, cache.size());
    }

    @Test
    void callersCannotCorruptACachedValue() {
        JdParseCache cache = new JdParseCache(4);
        ParsedJob original = new ParsedJob();
        original.requiredSkills = new java.util.ArrayList<>(List.of("Java"));
        cache.put(JD, null, null, original);

        ParsedJob got = cache.get(JD, null, null);
        got.requiredSkills.add("Kubernetes");

        // A second read is unaffected by the caller's edit.
        assertFalse(cache.get(JD, null, null).requiredSkills.contains("Kubernetes"));
    }

    @Test
    void theCacheDoesNotHoldTheJobDescriptionText() {
        JdParseCache cache = new JdParseCache(4);
        cache.put(JD, null, null, new ParsedJob());
        // ParsedJob has no JD field at all, and the key is a hash. Nothing in the
        // stored value should contain the advert.
        ParsedJob stored = cache.get(JD, null, null);
        assertNotNull(stored);
        assertFalse(String.valueOf(stored).contains("Nice to have: Docker"));
    }
}
