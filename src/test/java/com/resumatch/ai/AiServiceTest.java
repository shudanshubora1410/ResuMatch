package com.resumatch.ai;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the provider orchestration. No network: every provider here
 * is an in-memory fake.
 */
class AiServiceTest {

    /** Minimal fake provider with controllable behaviour. */
    private static class FakeProvider implements AiProvider {
        private final String name;
        private final boolean configured;
        private final boolean works;
        private final String answer;
        private final double[] vector;
        final AtomicInteger generateCalls = new AtomicInteger();
        final AtomicInteger embedCalls = new AtomicInteger();

        FakeProvider(String name, boolean configured, boolean works, String answer, double[] vector) {
            this.name = name;
            this.configured = configured;
            this.works = works;
            this.answer = answer;
            this.vector = vector;
        }

        @Override public String name() { return name; }

        @Override public boolean isConfigured() { return configured; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            generateCalls.incrementAndGet();
            return works ? Optional.of(answer) : Optional.empty();
        }

        @Override public Optional<double[]> embed(String text) {
            embedCalls.incrementAndGet();
            return works && vector != null ? Optional.of(vector.clone()) : Optional.empty();
        }
    }

    /**
     * AiService looks providers up by name(), so fakes must use the canonical
     * names "gemini" / "groq" - the same names the real beans report.
     */
    private static AiService service(FakeProvider gemini, FakeProvider groq,
                                     String chat, String embedding, boolean fallback) {
        return new AiService(java.util.List.of(gemini, groq), chat, embedding, fallback);
    }

    // a) primary succeeds -> its result is returned
    @Test
    void primarySuccessReturnsItsResult() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "from-gemini", null);
        FakeProvider groq = new FakeProvider("groq", true, true, "from-groq", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        Optional<String> out = ai.generate("sys", "user", 0.5, 100);

        assertEquals(Optional.of("from-gemini"), out);
        assertEquals(1, gemini.generateCalls.get());
        assertEquals(0, groq.generateCalls.get(), "fallback must not be called when primary succeeds");
    }

    // b) primary fails, fallback enabled and configured -> fallback result returned
    @Test
    void primaryFailsFallbackReturnsOtherProvider() {
        FakeProvider gemini = new FakeProvider("gemini", true, false, "from-gemini", null);
        FakeProvider groq = new FakeProvider("groq", true, true, "from-groq", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        Optional<String> out = ai.generate("sys", "user", 0.5, 100);

        assertEquals(Optional.of("from-groq"), out);
        assertEquals(1, gemini.generateCalls.get());
        assertEquals(1, groq.generateCalls.get());
    }

    // c) primary fails, fallback disabled -> Optional.empty()
    @Test
    void primaryFailsFallbackDisabledReturnsEmpty() {
        FakeProvider gemini = new FakeProvider("gemini", true, false, "from-gemini", null);
        FakeProvider groq = new FakeProvider("groq", true, true, "from-groq", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", false);

        Optional<String> out = ai.generate("sys", "user", 0.5, 100);

        assertEquals(Optional.empty(), out);
        assertEquals(0, groq.generateCalls.get(), "disabled fallback must not be called");
    }

    // d) nothing configured -> Optional.empty(), no exception
    @Test
    void nothingConfiguredReturnsEmptyWithoutThrowing() {
        FakeProvider gemini = new FakeProvider("gemini", false, false, "", null);
        FakeProvider groq = new FakeProvider("groq", false, false, "", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        Optional<String> out = assertDoesNotThrow(() -> ai.generate("sys", "user", 0.5, 100));

        assertEquals(Optional.empty(), out);
        assertEquals(0, gemini.generateCalls.get());
        assertEquals(0, groq.generateCalls.get());
        assertFalse(ai.isChatConfigured());
    }

    // d2) provider set to "none" -> nothing is called even with keys present
    @Test
    void providerNoneSkipsEverything() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "from-gemini", null);
        FakeProvider groq = new FakeProvider("groq", true, true, "from-groq", null);
        AiService ai = service(gemini, groq, "none", "none", true);

        assertEquals(Optional.empty(), ai.generate("sys", "user", 0.5, 100));
        assertEquals(Optional.empty(), ai.embed("hello"));
        assertEquals(0, gemini.generateCalls.get());
        assertEquals("none", ai.chatProviderName());
        assertEquals("none", ai.embeddingProviderName());
    }

    // d3) a provider that throws is treated as a failure, not an error to callers
    @Test
    void providerExceptionIsSwallowedAndFallsBack() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "from-gemini", null) {
            @Override public Optional<String> generate(String s, String u, double t, int m) {
                throw new IllegalStateException("boom");
            }
        };
        FakeProvider groq = new FakeProvider("groq", true, true, "from-groq", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        assertEquals(Optional.of("from-groq"), assertDoesNotThrow(() -> ai.generate("s", "u", 0.5, 100)));
    }

    // e) embed() cache: same text twice calls the provider once
    @Test
    void embedCacheHitsOnSecondCall() {
        double[] vector = {0.1, 0.2, 0.3};
        FakeProvider gemini = new FakeProvider("gemini", true, true, "", vector);
        FakeProvider groq = new FakeProvider("groq", false, false, "", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        Optional<double[]> first = ai.embed("Backend Engineer with Java and Spring Boot");
        Optional<double[]> second = ai.embed("Backend Engineer with Java and Spring Boot");

        assertTrue(first.isPresent());
        assertTrue(second.isPresent());
        assertArrayEquals(vector, first.get(), 1e-9);
        assertArrayEquals(vector, second.get(), 1e-9);
        assertEquals(1, gemini.embedCalls.get(), "cache should serve the second request");
        assertEquals(1, ai.embeddingCacheSize());

        // different text -> new upstream call
        ai.embed("Frontend Engineer with React");
        assertEquals(2, gemini.embedCalls.get());
    }

    // e2) embed() is empty when the embedding provider is not configured
    @Test
    void embedReturnsEmptyWhenNotConfigured() {
        FakeProvider gemini = new FakeProvider("gemini", false, false, "", null);
        FakeProvider groq = new FakeProvider("groq", false, false, "", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        assertEquals(Optional.empty(), ai.embed("some text"));
        assertEquals(0, gemini.embedCalls.get());
    }

    // e3) groq cannot embed: configured as embedding provider it silently means "none"
    @Test
    void groqIsRejectedAsEmbeddingProvider() {
        FakeProvider gemini = new FakeProvider("gemini", false, false, "", null);
        FakeProvider groq = new FakeProvider("groq", true, true, "x", new double[]{1});
        AiService ai = service(gemini, groq, "groq", "groq", true);

        assertEquals("none", ai.embeddingProviderName());
        assertEquals(Optional.empty(), ai.embed("some text"));
        assertFalse(ai.isEmbeddingConfigured());
    }

    // status flags used by /api/ai/status
    @Test
    void statusFlagsReflectConfiguration() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "g", new double[]{1});
        FakeProvider groq = new FakeProvider("groq", false, false, "", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        assertEquals("gemini", ai.chatProviderName());
        assertTrue(ai.isChatConfigured());
        assertEquals("gemini", ai.embeddingProviderName());
        assertTrue(ai.isEmbeddingConfigured());
        assertTrue(ai.isFallbackEnabled());
    }

    // f) embedBatch: a second call with the same texts spends NO provider quota
    @Test
    void embedBatchReusesCacheAndOnlySendsUncachedTexts() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "", new double[]{0.5, 0.5});
        FakeProvider groq = new FakeProvider("groq", false, false, "", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        java.util.List<String> texts = java.util.List.of("resume chunk one", "the job text", "Kafka");
        Optional<java.util.List<double[]>> first = ai.embedBatch(texts);
        assertTrue(first.isPresent());
        assertEquals(3, first.get().size());
        assertEquals(3, gemini.embedCalls.get(), "first call embeds everything");

        Optional<java.util.List<double[]>> second = ai.embedBatch(texts);
        assertTrue(second.isPresent());
        assertEquals(3, gemini.embedCalls.get(), "cache hit: provider must not be called again");

        // one new text -> exactly one new upstream embed
        ai.embedBatch(java.util.List.of("resume chunk one", "a brand new chunk"));
        assertEquals(4, gemini.embedCalls.get(), "only the uncached text goes upstream");
    }

    // g) embedBatch: provider failure means empty, not a partial list
    @Test
    void embedBatchFailureIsEmpty() {
        FakeProvider gemini = new FakeProvider("gemini", true, false, "", null);
        FakeProvider groq = new FakeProvider("groq", false, false, "", null);
        AiService ai = service(gemini, groq, "gemini", "gemini", true);

        assertTrue(ai.embedBatch(java.util.List.of("a", "b")).isEmpty());
        assertTrue(ai.embedBatch(java.util.List.of()).isPresent());
    }

    // h) the embedding cache is bounded and evicts least-recently-used entries
    @Test
    void embeddingCacheIsBoundedLru() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "", new double[]{0.1, 0.2});
        AiService ai = new AiService(java.util.List.of(gemini), "gemini", "gemini", true);

        for (int i = 0; i < AiService.DEFAULT_EMBED_CACHE_ENTRIES + 50; i++) {
            ai.embed("chunk-" + i);
        }

        assertEquals(AiService.DEFAULT_EMBED_CACHE_ENTRIES, ai.embeddingCacheSize(),
                "cache must stop growing at the cap, not grow with every resume");
    }

    @Test
    void cacheDropsTheLeastRecentlyUsedEntryNotEverything() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "", new double[]{0.1, 0.2});
        AiService ai = new AiService(java.util.List.of(gemini), "gemini", "gemini", true);

        // Fill to exactly the cap, then touch nothing.
        for (int i = 0; i < AiService.DEFAULT_EMBED_CACHE_ENTRIES; i++) {
            ai.embed("chunk-" + i);
        }
        int before = gemini.embedCalls.get();
        // Re-reading the oldest entry must be a cache hit (nothing evicted yet).
        assertTrue(ai.embed("chunk-0").isPresent());
        assertEquals(before, gemini.embedCalls.get(), "chunk-0 should still be cached");

        // One more entry overflows by one: only chunk-1 (now the eldest) goes.
        ai.embed("chunk-overflow");
        int afterOverflow = gemini.embedCalls.get();
        assertTrue(ai.embed("chunk-0").isPresent(), "chunk-0 was refreshed and must survive");
        assertEquals(afterOverflow, gemini.embedCalls.get(), "chunk-0 still cached after eviction");
    }

    @Test
    void cacheSizeIsConfigurableAndStartsEmpty() {
        FakeProvider gemini = new FakeProvider("gemini", true, true, "", new double[]{0.1});
        AiService small = AiService.forTests(java.util.List.of(gemini), "gemini", "gemini", true, 3);

        assertEquals(0, small.embeddingCacheSize(), "cache starts empty");
        for (int i = 0; i < 10; i++) {
            small.embed("text-" + i);
        }
        assertEquals(3, small.embeddingCacheSize(), "explicit cap is honoured");
    }
}
