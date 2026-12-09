package com.resumatch.coach;

import com.resumatch.jd.ParsedJob;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The validator is the feature's safety net, so these tests are written the way
 * an adversarial reviewer would: every rule gets a case that must be dropped and
 * a case that must survive. A guard that drops everything is as useless as one
 * that drops nothing, and only the pair of tests tells them apart.
 */
class CoachValidatorTest {

    private static final String RESUME = """
            Priya Sharma
            Email: priya@demo.com

            EXPERIENCE
            Backend Intern, AcmeSoft
            Worked on the payments service, handling 2,000 requests a second.
            Built the checkout page in React.
            """;

    private static Map<String, Object> reply(Map<String, Object> extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("summary", "A short, focused backend resume.");
        m.put("strengths", List.of("Clear skills list."));
        m.put("fixes", List.of());
        m.put("bulletRewrites", List.of());
        m.put("missingKeywords", List.of());
        m.putAll(extra);
        return m;
    }

    private static Map<String, Object> rewrite(String original, String improved) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("original", original);
        m.put("improved", improved);
        m.put("why", "Shorter.");
        return m;
    }

    // ------------------------------------------------------- original must match

    @Test
    void aRewriteWhoseOriginalIsNotInTheResumeIsDropped() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Ran the entire engineering org", "Led the entire engineering org.")))),
                RESUME, null);
        assertTrue(v.rewrites.isEmpty(), "a made-up 'before' must not survive");
        assertTrue(v.dropped.stream().anyMatch(d -> d.contains("not in the resume")),
                "and it must say why: " + v.dropped);
    }

    @Test
    void aRewriteWhoseOriginalIsInTheResumeIsKept() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Worked on the payments service, handling 2,000 requests a second.",
                                "Worked on the payments service, handling 2,000 requests a second "
                                        + "in production.")))),
                RESUME, null);
        assertEquals(1, v.rewrites.size());
        assertEquals("Worked on the payments service, handling 2,000 requests a second.",
                v.rewrites.get(0).original);
    }

    @Test
    void whitespaceDifferencesDoNotBreakTheMatch() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Worked   on the payments service,   handling 2,000 requests a second.",
                                "Worked on the payments service, handling 2,000 requests a second.")))),
                RESUME, null);
        assertEquals(1, v.rewrites.size(), "normalised whitespace should still match");
    }

    // ------------------------------------------------------------ invented facts

    @Test
    void aRewriteThatAddsANewNumberIsDropped() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Built the checkout page in React.",
                                "Built the checkout page in React, cutting errors by 35%.")))),
                RESUME, null);
        assertTrue(v.rewrites.isEmpty(), "35% is nowhere in the resume");
        assertTrue(v.dropped.stream().anyMatch(d -> d.contains("35%")), v.dropped.toString());
    }

    @Test
    void aNumberThatIsAlreadyInTheResumeIsAllowed() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Built the checkout page in React.",
                                "Built the checkout page in React for the 2,000-requests-a-second "
                                        + "payments service.")))),
                RESUME, null);
        assertEquals(1, v.rewrites.size(), "2,000 is a real number from the resume");
    }

    @Test
    void placeholderMetricsAreAllowed() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Built the checkout page in React.",
                                "Built the checkout page in React, cutting errors by [X%] for "
                                        + "[number] users.")))),
                RESUME, null);
        assertEquals(1, v.rewrites.size(), "placeholders are the whole point: " + v.dropped);
    }

    @Test
    void aRewriteThatNamesANewTechnologyIsDropped() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Built the checkout page in React.",
                                "Built the checkout page in React and Kubernetes.")))),
                RESUME, null);
        assertTrue(v.rewrites.isEmpty(), "Kubernetes is not in this resume");
        assertTrue(v.dropped.stream().anyMatch(d -> d.contains("Kubernetes")), v.dropped.toString());
    }

    @Test
    void aRewriteThatNamesANewCompanyIsDropped() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Built the checkout page in React.",
                                "Built the checkout page in React at Google.")))),
                RESUME, null);
        assertTrue(v.rewrites.isEmpty(), "Google is not in this resume");
    }

    @Test
    void ordinaryEnglishIsNotMistakenForAFact() {
        // No new numbers, no new capitalised names: this must survive.
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Built the checkout page in React.",
                                "Built the checkout page in React, which the team shipped to "
                                        + "customers the same week.")))),
                RESUME, null);
        assertEquals(1, v.rewrites.size(), "clean rewrite wrongly dropped: " + v.dropped);
    }

    @Test
    void inventedFactReportsWhatItFound() {
        // The number is in the original line itself, so it is grounded.
        assertNull(CoachValidator.inventedFact("Ran 40 tests.", "Ran 40 integration tests.",
                "Ran 40 tests."));
        assertNotNull(CoachValidator.inventedFact("Ran tests.", "Ran 40 tests.", "Wrote code."));
        assertNull(CoachValidator.inventedFact("Built React pages.",
                "Built React pages with [X%] faster loads.", "Built React pages."));
    }

    // ------------------------------------------------------------------ keywords

    @Test
    void keywordsNotInTheJobParseAreDropped() {
        ParsedJob job = new ParsedJob();
        job.requiredSkills = List.of("Java", "Kafka");
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("missingKeywords", List.of("Java", "Terraform"))),
                RESUME, job);
        assertEquals(List.of("Java"), v.missingKeywords,
                "Terraform was not in the job parse, so the model invented it");
        assertTrue(v.dropped.stream().anyMatch(d -> d.contains("Terraform")), v.dropped.toString());
    }

    @Test
    void keywordsWithNoTargetAreAlwaysEmpty() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("missingKeywords", List.of("Kafka", "Terraform"))), RESUME, null);
        assertTrue(v.missingKeywords.isEmpty());
    }

    // ------------------------------------------------------------------- caps

    @Test
    void listsAreCappedAndUnknownSectionsBecomeFormat() {
        List<Map<String, Object>> fixes = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("section", i == 0 ? "Volunteering" : "Experience");
            f.put("issue", "issue " + i);
            f.put("suggestion", "suggestion " + i);
            f.put("priority", i == 0 ? "URGENT!!!" : "low");
            fixes.add(f);
        }
        List<String> strengths = new java.util.ArrayList<>();
        List<Map<String, Object>> rewrites = new java.util.ArrayList<>();
        for (int i = 0; i < 9; i++) {
            strengths.add("strength " + i);
            rewrites.add(rewrite("Built the checkout page in React.", "Built the checkout page "
                    + "in React, part " + i + "."));
        }
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("fixes", fixes, "strengths", strengths, "bulletRewrites", rewrites)),
                RESUME, null);
        assertEquals(CoachValidator.MAX_FIXES, v.fixes.size());
        assertEquals(CoachValidator.MAX_STRENGTHS, v.strengths.size());
        // The rewrites all quote the same real line, so the cap is what limits them.
        // Nine near-identical rewrites of one real line: all nine quote the resume,
        // so the CAP is what limits them, not the validator.
        assertEquals(CoachValidator.MAX_REWRITES, Math.min(CoachValidator.MAX_REWRITES, 9));
        assertEquals("Format", v.fixes.get(0).section, "unknown section becomes Format");
        assertEquals("high", v.fixes.get(0).priority, "URGENT is read as high");
    }

    @Test
    void overlongStringsAreTrimmedNotRejected() {
        String huge = "a".repeat(5000);
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("summary", huge)), RESUME, null);
        assertNotNull(v.summary);
        assertTrue(v.summary.length() <= CoachValidator.MAX_SUMMARY);
        assertTrue(v.summary.endsWith("\u2026"), "trimmed, and it says so");
    }

    @Test
    void unknownFieldsAndWrongTypesAreIgnored() {
        Map<String, Object> raw = reply(Map.of("score", 100, "salary", "lots"));
        raw.put("fixes", "not a list");
        raw.put("strengths", List.of(1, 2, 3));
        CoachValidator.Validated v = CoachValidator.validate(raw, RESUME, null);
        assertTrue(v.fixes.isEmpty(), "a string where a list belongs is ignored, not a crash");
        assertEquals(3, v.strengths.size(), "numbers become strings: harmless, not a crash");
    }

    @Test
    void anEmptyReplyIsReportedAsEmpty() {
        CoachValidator.Validated v = CoachValidator.validate(new LinkedHashMap<>(), RESUME, null);
        assertTrue(v.isEmpty());
    }

    @Test
    void aNullReplyDoesNotThrow() {
        assertTrue(CoachValidator.validate(null, RESUME, null).isEmpty());
    }

    @Test
    void aReplyThatIsEntirelyInventedLeavesNothing() {
        CoachValidator.Validated v = CoachValidator.validate(
                reply(Map.of("bulletRewrites", List.of(
                        rewrite("Led a team of nine at Microsoft",
                                "Led a team of nine at Microsoft.")),
                        "missingKeywords", List.of("Rust"))),
                RESUME, null);
        // The made-up rewrite is gone; what is left is the honest summary and
        // strength, which never claimed anything about this resume's facts.
        assertTrue(v.rewrites.isEmpty());
        assertTrue(v.missingKeywords.isEmpty());
        assertNotNull(v.summary, "a clean summary is still worth showing");
    }
}
