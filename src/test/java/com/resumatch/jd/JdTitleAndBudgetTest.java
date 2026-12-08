package com.resumatch.jd;

import com.resumatch.ai.AiProvider;
import com.resumatch.ai.AiService;
import com.resumatch.ai.RetryPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two promises made to the seeker on the Check-a-job page: the rule result is
 * ready before any waiting starts, and a pasted advert with no title still gets
 * a recognisable one in Recent checks.
 */
class JdTitleAndBudgetTest {

    // ------------------------------------------------------------- title

    @Test
    void theFirstLineBecomesTheTitle() {
        assertEquals("Senior Java Engineer",
                JdCheckService.titleFromText("Senior Java Engineer\nWe are hiring.\nRequirements: Java."));
    }

    @Test
    void blankLinesAndMarkdownMarksAreSkipped() {
        assertEquals("Backend Developer",
                JdCheckService.titleFromText("\n\n  \n## Backend Developer\nRequirements: Java"));
        assertEquals("Bakery Assistant",
                JdCheckService.titleFromText("* Bakery Assistant\nMust enjoy early starts."));
    }

    @Test
    void aVeryLongFirstLineIsTrimmedToSixtyCharacters() {
        String longLine = "Senior Principal Staff Backend Platform Infrastructure Engineer";
        String title = JdCheckService.titleFromText(longLine + "\nmore text");
        assertTrue(title.length() <= ParsedJob.TITLE_FROM_TEXT_MAX, "got " + title.length());
        assertTrue(longLine.startsWith(title), title);
    }

    @Test
    void emptyTextFallsBackToThePlaceholder() {
        assertEquals(ParsedJob.UNTITLED, JdCheckService.titleFromText("\n\n   \n"));
        assertEquals(ParsedJob.UNTITLED, JdCheckService.titleFromText(null));
    }

    // ------------------------------------------------------- rule result first

    /** A provider that never answers, so the AI parse cannot produce anything. */
    private static class DeadProvider implements AiProvider {
        int calls;
        @Override public String name() { return "gemini"; }
        @Override public boolean isConfigured() { return true; }
        @Override public Optional<String> generate(String s, String u, double t, int m) {
            calls++;
            return Optional.empty();
        }
        @Override public Optional<String> generate(String s, String u, double t, int m, int timeoutSeconds) {
            return generate(s, u, t, m);
        }
        @Override public Optional<String> generate(String s, String u, double t, int m,
                                                   int timeoutSeconds, RetryPolicy.Budget budget) {
            return generate(s, u, t, m);
        }
        @Override public void reportFailure(com.resumatch.ai.AiFailureRecorder recorder, String op) {
            recorder.record(op, "HTTP 503: high demand", 503);
        }
        @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
    }

    @Test
    void whenBothProvidersFailTheRuleResultComesBackWithRulesMethod() {
        DeadProvider dead = new DeadProvider();
        AiService ai = AiService.forTests(List.of(dead), "gemini", "gemini", true, 8, 20);
        JdAiParser parser = new JdAiParser(ai, new JdRuleParser(JdRuleParserTest.aliasService()),
                JdRuleParserTest.aliasService());

        String jd = "Senior Java Engineer\nRequirements: Java and Spring Boot. "
                + "Nice to have: Docker. 3+ years of experience.";
        ParsedJob job = parser.parse(jd, null, null);

        assertEquals("rules", job.parseMethod);
        assertTrue(job.requiredSkills.contains("Java"), job.toString());
        assertTrue(job.requiredSkills.contains("Spring Boot"), job.toString());
        assertEquals(1, dead.calls, "one attempt, then the budget/retry rules stop it");
    }

    @Test
    void theRuleResultIsReusedRatherThanRecomputed() {
        DeadProvider dead = new DeadProvider();
        AiService ai = AiService.forTests(List.of(dead), "gemini", "gemini", true, 8, 20);
        JdRuleParser rules = new JdRuleParser(JdRuleParserTest.aliasService());
        JdAiParser parser = new JdAiParser(ai, rules, JdRuleParserTest.aliasService());

        String jd = "Requirements: Java and Docker.";
        // The caller (JdParserService) always computes this first, so the fallback
        // is finished before the network call starts.
        ParsedJob ruled = rules.parse(jd, null, null);
        ParsedJob out = parser.parse(jd, null, null, ruled);

        assertSame(ruled, out, "the ready-made rule result must be the one returned");
        assertEquals("rules", out.parseMethod);
    }

    @Test
    void theParserServiceComputesRulesBeforeAskingTheAi() {
        DeadProvider dead = new DeadProvider();
        AiService ai = AiService.forTests(List.of(dead), "gemini", "gemini", true, 8, 20);
        JdRuleParser rules = new JdRuleParser(JdRuleParserTest.aliasService());
        JdAiParser aiParser = new JdAiParser(ai, rules, JdRuleParserTest.aliasService());
        JdParserService svc = new JdParserService(aiParser, rules, new JdParseCache(4));

        ParsedJob job = svc.parse("Requirements: Java and Docker. 2-4 years of experience.",
                null, null, false);

        assertEquals("rules", job.parseMethod);
        assertTrue(job.requiredSkills.contains("Java"), job.toString());
        assertEquals(2, job.minYearsExperience);
    }
}
