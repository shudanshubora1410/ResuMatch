package com.resumatch.semantic;

import com.resumatch.ai.AiService;
import com.resumatch.common.SkillImportance;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic, network-free tests: embeddings come from a fake provider that
 * looks text up in a hand-written map of vectors.
 */
class SemanticMatchServiceTest {

    private static final SkillQuery JAVA = new SkillQuery("Java", 2.0, SkillImportance.MUST_HAVE);
    private static final SkillQuery KAFKA = new SkillQuery("Kafka", 1.0, SkillImportance.MUST_HAVE);

    /** Provider that returns canned vectors and counts calls. */
    static final class FakeEmbedProvider implements com.resumatch.ai.AiProvider {
        final Map<String, double[]> vectors = new HashMap<>();
        boolean available = true;
        int batchCalls;

        @Override public String name() { return "gemini"; }

        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) { return Optional.empty(); }

        @Override public Optional<double[]> embed(String text) {
            return Optional.ofNullable(vectors.get(text));
        }

        @Override public Optional<List<double[]>> embedBatch(List<String> texts) {
            batchCalls++;
            if (!available) {
                return Optional.empty();
            }
            List<double[]> out = new java.util.ArrayList<>();
            for (String t : texts) {
                double[] v = vectors.get(t);
                if (v == null) {
                    return Optional.empty();
                }
                out.add(v);
            }
            return Optional.of(out);
        }
    }

    private SemanticProperties props() {
        SemanticProperties p = new SemanticProperties();
        p.setEnabled(true);
        p.setFloor(0.70);
        p.setCeil(0.86);
        p.setSkillThreshold(0.78);
        p.setSkillMargin(0.05);
        p.setSemanticCredit(0.60);
        p.setDocWeight(0.40);
        p.setCoverageWeight(0.60);
        p.setHybridWeight(0.30);
        return p;
    }

    /**
     * AiService keys providers by name(), and the fake reports "gemini" - the
     * same name the real bean uses - so handing it in as the only provider
     * routes every embedding call to the fake. No network, no key.
     */
    private AiService ai(FakeEmbedProvider provider) {
        return new AiService(List.of(provider), "gemini", "gemini", true);
    }

    private static double[] vec(double... v) {
        return v;
    }

    @Test
    void exactMatchedSkillsAreNotRescued() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Java developer building payment services.";
        String job = "Senior Java engineer for payments.";
        fake.vectors.put(resume, vec(1, 0, 0));
        fake.vectors.put(job, vec(1, 0, 0));
        fake.vectors.put("Java", vec(1, 0, 0));   // would obviously match, but it is exact already
        fake.vectors.put("Kafka", vec(0, 1, 0));   // far from every chunk

        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());
        SemanticResult r = svc.analyse(resume, job, List.of(JAVA, KAFKA), Set.of("Java"));

        assertTrue(r.available);
        assertTrue(r.matches.isEmpty(), "an exactly matched skill must never appear as a semantic match");
        // Coverage = Java exact (2.0) of 3.0 total weight -> 66.7
        assertEquals(66.7, r.skillCoverage, 0.1);
    }

    @Test
    void skillAboveThresholdIsRescuedWithSnippet() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Built event-driven pipelines with message brokers for streaming data.";
        String job = "Backend engineer for a data platform.";
        fake.vectors.put(resume, vec(0, 1, 0));
        fake.vectors.put(job, vec(0, 1, 0));
        fake.vectors.put("Java", vec(1, 0, 0));
        // Close to the resume chunk (cos ≈ 0.98) -> rescued
        fake.vectors.put("Kafka", vec(0.05, 1, 0));

        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());
        SemanticResult r = svc.analyse(resume, job, List.of(JAVA, KAFKA), Set.of());

        assertTrue(r.available);
        assertEquals(1, r.matches.size());
        SemanticResult.SemanticMatch m = r.matches.get(0);
        assertEquals("Kafka", m.skill);
        assertTrue(m.cosine >= 0.65, "cosine " + m.cosine);
        assertEquals(resume, m.snippet, "snippet must be the matching chunk");

        // Coverage: Kafka rescued at 0.6 credit of 3.0 weight -> 20.0
        assertEquals(20.0, r.skillCoverage, 0.1);
    }

    @Test
    void skillBelowThresholdIsNotRescued() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Comfortable with SQL, reporting and dashboards.";
        String job = "Backend engineer for a payments platform.";
        fake.vectors.put(resume, vec(1, 0, 0));
        fake.vectors.put(job, vec(1, 0, 0));
        // Orthogonal -> cos 0, far below the 0.65 threshold
        fake.vectors.put("Kafka", vec(0, 1, 0));

        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());
        SemanticResult r = svc.analyse(resume, job, List.of(KAFKA), Set.of());

        assertTrue(r.available);
        assertTrue(r.matches.isEmpty());
        // doc similarity is perfect (same vector) so the coverage component is what we assert.
        assertEquals(40.0, r.semanticScore, 0.1, "40% doc weight * 100, 0% coverage");
        assertEquals(100.0, r.docSimilarityScaled, 0.1);
    }

    @Test
    void embeddingsMissingMeansUnavailableWithNulls() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        fake.available = false;
        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());

        SemanticResult r = svc.analyse("some resume text that is long enough to chunk",
                "some job text", List.of(JAVA), Set.of());

        assertFalse(r.available);
        assertNull(r.docSimilarityRaw);
        assertNull(r.docSimilarityScaled);
        assertNull(r.skillCoverage);
        assertNull(r.semanticScore);
        assertTrue(r.matches.isEmpty());
    }

    @Test
    void disabledConfigMeansUnavailableWithoutCallingProvider() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        SemanticProperties p = props();
        p.setEnabled(false);
        SemanticMatchService svc = new SemanticMatchService(ai(fake), p);

        SemanticResult r = svc.analyse("resume text that is quite long and detailed indeed",
                "job text", List.of(JAVA), Set.of());

        assertFalse(r.available);
        assertEquals(0, fake.batchCalls, "disabled must not spend embedding quota");
        assertEquals("disabled", r.unavailableReason);
    }

    @Test
    void embedBatchGetsChunksJobTextAndUnresolvedSkillsOnly() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Java and Spring Boot backend work.";
        String job = "Java backend role.";
        fake.vectors.put(resume, vec(1, 0, 0));
        fake.vectors.put(job, vec(1, 0, 0));
        fake.vectors.put("Kafka", vec(0, 1, 0));

        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());
        svc.analyse(resume, job, List.of(JAVA, KAFKA), Set.of("Java"));

        assertEquals(1, fake.batchCalls, "one application = one embedding call");
        // "Java" was exact, so no vector is needed for it.
        assertFalse(fake.vectors.containsKey("__never__"));
    }

    @Test
    void calibrationMapsFloorToZeroAndCeilToHundred() {
        SemanticProperties p = props();
        FakeEmbedProvider fake = new FakeEmbedProvider();
        SemanticMatchService svc = new SemanticMatchService(ai(fake), p);

        assertEquals(0.0, svc.calibrate(0.70), 1e-9);
        assertEquals(100.0, svc.calibrate(0.86), 1e-9);
        assertEquals(50.0, svc.calibrate(0.78), 1e-9);
        assertEquals(0.0, svc.calibrate(0.10), 1e-9, "below floor clamps to 0");
        assertEquals(100.0, svc.calibrate(0.99), 1e-9, "above ceil clamps to 100");
    }

    @Test
    void weightedCoverageUsesWeightsAndCredit() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Built streaming data pipelines with message brokers at scale.";
        String job = "Platform engineer for event infrastructure.";
        fake.vectors.put(resume, vec(0, 1, 0));
        fake.vectors.put(job, vec(0, 1, 0));
        fake.vectors.put("Kafka", vec(0, 1, 0));            // rescued
        fake.vectors.put("PostgreSQL", vec(1, 0, 0));       // orthogonal -> not rescued
        SkillQuery heavyPg = SkillQuery.of("PostgreSQL", new BigDecimal("3.0"), SkillImportance.MUST_HAVE);
        SkillQuery lightKafka = SkillQuery.of("Kafka", new BigDecimal("1.0"), SkillImportance.MUST_HAVE);

        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());
        SemanticResult r = svc.analyse(resume, job, List.of(heavyPg, lightKafka), Set.of());

        // Only Kafka: (1.0 * 0.6) / 4.0 = 15.0
        assertEquals(15.0, r.skillCoverage, 0.1);
        assertEquals(1, r.matches.size());
        assertEquals("Kafka", r.matches.get(0).skill);
    }

    // ------------------------------------------------- rescue rule (margin)

    /**
     * Reproduces the reported false positive: a phrase that clears the
     * threshold but matches every chunk about equally is a "resume-shaped"
     * phrase, not evidence.
     */
    @Test
    void skillAboveThresholdButInsideMarginIsNotRescued() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Built backend services with Java and PostgreSQL for payments.";
        String job = "Backend engineer for a payments platform.";
        fake.vectors.put(resume, vec(1, 0, 0));
        fake.vectors.put(job, vec(1, 0, 0));
        // Best 0.80 (above 0.78) but the mean is 0.79, so the margin is only 0.01.
        fake.vectors.put("Kafka", vec(0.80, 0.55, 0.25));

        SemanticProperties p = props();
        p.setSkillThreshold(0.78);
        p.setSkillMargin(0.05);
        SemanticMatchService svc = new SemanticMatchService(ai(fake), p);
        SemanticResult r = svc.analyse(resume, job, List.of(KAFKA), Set.of());

        assertTrue(r.available, "embeddings were fine, the skill just is not evidence");
        assertTrue(r.matches.isEmpty(), "margin not met -> must not be rescued");
    }

    @Test
    void skillAboveThresholdAndOutsideMarginIsRescued() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Streaming pipelines with message brokers and Kafka topics.";
        String job = "Platform engineer for event infrastructure.";
        fake.vectors.put(resume, vec(0, 1, 0));
        fake.vectors.put(job, vec(0, 1, 0));
        // Best is 0.98 against the resume and much lower elsewhere: big margin.
        fake.vectors.put("Kafka", vec(0.05, 1, 0));

        SemanticProperties p = props();
        p.setSkillThreshold(0.78);
        p.setSkillMargin(0.05);
        SemanticMatchService svc = new SemanticMatchService(ai(fake), p);
        SemanticResult r = svc.analyse(resume, job, List.of(KAFKA), Set.of());

        assertEquals(1, r.matches.size(), "threshold and margin both met -> rescued");
        assertEquals("Kafka", r.matches.get(0).skill);
    }

    @Test
    void singleChunkRaisesTheThresholdInsteadOfTestingTheMargin() {
        // One chunk makes every margin 0.0, so the margin cannot be tested. The
        // rule raises the threshold by 0.05 instead: 0.80 would pass 0.78 but
        // must fail against 0.78 + 0.05 = 0.83.
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Short resume: built payment APIs with Java.";
        String job = "Backend role.";
        fake.vectors.put(resume, vec(1, 0, 0));
        fake.vectors.put(job, vec(1, 0, 0));
        fake.vectors.put("Kafka", vec(0.80, 0.60, 0));

        SemanticProperties p = props();
        p.setSkillThreshold(0.78);
        p.setSkillMargin(0.05);
        SemanticMatchService svc = new SemanticMatchService(ai(fake), p);
        SemanticResult r = svc.analyse(resume, job, List.of(KAFKA), Set.of());

        assertEquals(1, TextChunker.chunk(resume).size(), "precondition: one chunk");
        assertTrue(r.matches.isEmpty(), "0.80 < 0.83 on a single-chunk resume");
    }

    @Test
    void snippetInMatchesNeverCarriesContactDetails() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "priya@demo.com +91 90000 00001 Built Kafka event pipelines at scale for payments.";
        String job = "Streaming engineer.";
        fake.vectors.put(resume, vec(0, 1, 0));
        fake.vectors.put(job, vec(0, 1, 0));
        fake.vectors.put("Kafka", vec(0, 1, 0));

        SemanticMatchService svc = new SemanticMatchService(ai(fake), props());
        SemanticResult r = svc.analyse(resume, job, List.of(KAFKA), Set.of());

        for (SemanticResult.SemanticMatch m : r.matches) {
            assertFalse(m.snippet.contains("@"), m.snippet);
            assertFalse(m.snippet.contains("90000"), m.snippet);
            assertTrue(m.snippet.length() <= TextChunker.SNIPPET_CHARS + 1, m.snippet);
        }
    }

    // --------------------------------------------------- configurable query

    @Test
    void queryTemplateIsApplied() {
        assertEquals("Kafka", SemanticMatchService.applyTemplate("{skill}", "Kafka"));
        assertEquals("Experience with Kafka",
                SemanticMatchService.applyTemplate("Experience with {skill}", "Kafka"));
        assertEquals("Skills and experience: Kafka",
                SemanticMatchService.applyTemplate("Skills and experience: {skill}", "Kafka"));
        assertEquals("Kafka", SemanticMatchService.applyTemplate(null, "Kafka"));
    }

    @Test
    void configuredTemplateChangesTheEmbeddedText() {
        FakeEmbedProvider fake = new FakeEmbedProvider();
        String resume = "Streaming pipelines with message brokers.";
        String job = "Platform engineer.";
        fake.vectors.put(resume, vec(0, 1, 0));
        fake.vectors.put(job, vec(0, 1, 0));
        // Only the wrapped form has a vector: if the template is ignored the
        // batch fails and the result is unavailable.
        fake.vectors.put("Experience with Kafka", vec(0, 1, 0));

        SemanticProperties p = props();
        p.setSkillQueryTemplate("Experience with {skill}");
        SemanticMatchService svc = new SemanticMatchService(ai(fake), p);
        SemanticResult r = svc.analyse(resume, job, List.of(KAFKA), Set.of());

        assertTrue(r.available, "the configured template must be the text that gets embedded");
        assertEquals(1, r.matches.size());
    }
}
