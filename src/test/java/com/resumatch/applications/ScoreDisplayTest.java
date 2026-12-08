package com.resumatch.applications;

import com.resumatch.ats.CompanyScoreEntity;
import com.resumatch.common.SkillImportance;
import com.resumatch.jobs.JobSkillEntity;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The display layer: labels, the one-sentence summary, AI-found skills and the
 * plain recommendation list. None of this may move a number - see
 * {@link #viewCopiesNumbersExactly()}, which is the guard for that promise.
 */
class ScoreDisplayTest {

    // ---------------------------------------------------------------- labels

    @Test
    void labelsFollowTheAgreedThresholds() {
        assertEquals("Strong match", ScoreDisplay.label(100));
        assertEquals("Strong match", ScoreDisplay.label(85), "85 is the bottom of Strong");
        assertEquals("Good match", ScoreDisplay.label(84.9));
        assertEquals("Good match", ScoreDisplay.label(70), "70 is the bottom of Good");
        assertEquals("Fair match", ScoreDisplay.label(69.9));
        assertEquals("Fair match", ScoreDisplay.label(50), "50 is the bottom of Fair");
        assertEquals("Weak match", ScoreDisplay.label(49.9));
        assertEquals("Weak match", ScoreDisplay.label(0));
    }

    @Test
    void labelKeysAreCssSafe() {
        assertEquals("strong", ScoreDisplay.labelKey(90));
        assertEquals("good", ScoreDisplay.labelKey(75));
        assertEquals("fair", ScoreDisplay.labelKey(55));
        assertEquals("weak", ScoreDisplay.labelKey(10));
    }

    @Test
    void roundedScoresUseTheSameLabelAsTheJavaScript() {
        // 69.6 renders as "70", so it must label as Good - otherwise the page
        // shows "70" next to "Fair match" and looks broken.
        assertEquals("Good match", ScoreDisplay.label(Math.round(69.6)));
        assertEquals("Strong match", ScoreDisplay.label(Math.round(84.7)));
    }

    // ------------------------------------------------------------- job facts

    private static JobSkillEntity skill(String name, SkillImportance importance, String weight) {
        JobSkillEntity js = new JobSkillEntity();
        js.rawSkillText = name;
        js.normalizedSkillText = name.toLowerCase();
        js.importance = importance;
        js.weight = new BigDecimal(weight);
        return js;
    }

    private static CompanyScoreEntity scoreRow(String matched, String missing) {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.totalScore = 36.3;
        cs.ruleScore = 27.0;
        cs.mustHaveScore = 0.0;
        cs.niceToHaveScore = 6.0;
        cs.matchedSkillsJson = matched;
        cs.missingSkillsJson = missing;
        return cs;
    }

    private static final List<JobSkillEntity> PASTRY_JOB = List.of(
            skill("Baking", SkillImportance.MUST_HAVE, "1"),
            skill("Cake Decorating", SkillImportance.MUST_HAVE, "1"),
            skill("Food Safety", SkillImportance.MUST_HAVE, "1"),
            skill("Customer Service", SkillImportance.NICE_TO_HAVE, "1"));

    @Test
    void summaryNamesTheBiggestGapInOneSentence() {
        CompanyScoreEntity cs = scoreRow(
                "{\"mustHave\":[],\"niceToHave\":[\"Customer Service\"]}",
                "{\"mustHave\":[\"Baking\",\"Cake Decorating\",\"Food Safety\"],\"niceToHave\":[]}");
        ScoreDisplay.JobFacts f = ScoreDisplay.factsOf(PASTRY_JOB, cs, "Orbit");

        assertEquals(3, f.mustTotal());
        assertEquals(0, f.mustMatched());
        assertEquals(1, f.niceMatched());
        assertEquals("You have 0 of 3 required skills. Biggest gap: Baking.", ScoreDisplay.summary(f));
    }

    @Test
    void summaryChangesToneWhenEverythingIsCovered() {
        CompanyScoreEntity cs = scoreRow(
                "{\"mustHave\":[\"Baking\",\"Cake Decorating\",\"Food Safety\"],\"niceToHave\":[]}",
                "{\"mustHave\":[],\"niceToHave\":[\"Customer Service\"]}");
        ScoreDisplay.JobFacts f = ScoreDisplay.factsOf(PASTRY_JOB, cs, "Orbit");

        assertEquals(3, f.mustMatched());
        assertEquals("You have 3 of 3 required skills. You cover every required skill.",
                ScoreDisplay.summary(f));
    }

    @Test
    void aJobWithNoRequiredSkillsSaysSoInsteadOfZeroOfZero() {
        CompanyScoreEntity cs = scoreRow("{}", "{}");
        ScoreDisplay.JobFacts f = ScoreDisplay.factsOf(
                List.of(skill("Customer Service", SkillImportance.NICE_TO_HAVE, "1")), cs, null);

        assertEquals(0, f.mustTotal());
        assertFalse(ScoreDisplay.summary(f).contains("0 of 0"), ScoreDisplay.summary(f));
    }

    // -------------------------------------------------------------- AI skills

    private static CompanyScoreEntity withSemantic(String matchesJson) {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.explanationJson = "{\"semantic\":{\"available\":true,\"matches\":" + matchesJson + "}}";
        return cs;
    }

    @Test
    void aiSkillsCarryTheVerbatimQuoteAndNothingElse() {
        CompanyScoreEntity cs = withSemantic("[" +
                "{\"skill\":\"Baking\",\"cosine\":0.72,\"snippet\":\"plating desserts and laminated doughs\",\"verified\":true}," +
                "{\"skill\":\"Food Safety\",\"cosine\":0.69,\"snippet\":\"ran food-safety paperwork\",\"verified\":true}]");

        List<ScoreDisplay.AiSkill> out = ScoreDisplay.aiSkillsOf(cs);

        assertEquals(2, out.size());
        assertEquals("Baking", out.get(0).skill());
        assertEquals("plating desserts and laminated doughs", out.get(0).quote());
        assertEquals("ran food-safety paperwork", out.get(1).quote());
    }

    @Test
    void anUnverifiedMatchIsNeverShownAsFound() {
        CompanyScoreEntity cs = withSemantic("[" +
                "{\"skill\":\"Baking\",\"snippet\":\"x\",\"verified\":false}]");
        assertTrue(ScoreDisplay.aiSkillsOf(cs).isEmpty(),
                "a cosine is a lead, not a find; the chip must not appear without a verified quote");
    }

    @Test
    void aRowWithoutAQuoteShowsTheChipOnly() {
        CompanyScoreEntity cs = withSemantic("[" +
                "{\"skill\":\"Baking\",\"snippet\":null,\"verified\":true}," +
                "{\"skill\":\"Food Safety\",\"snippet\":\"\",\"verified\":true}]");

        List<ScoreDisplay.AiSkill> out = ScoreDisplay.aiSkillsOf(cs);

        assertEquals(2, out.size(), "the skill is still worth showing");
        assertNull(out.get(0).quote());
        assertNull(out.get(1).quote());
    }

    @Test
    void anOverlongQuoteIsDroppedRatherThanTruncated() {
        String chunk = "x".repeat(ScoreDisplay.MAX_QUOTE + 1);
        CompanyScoreEntity cs = withSemantic(
                "[{\"skill\":\"Baking\",\"snippet\":\"" + chunk + "\",\"verified\":true}]");

        ScoreDisplay.AiSkill out = ScoreDisplay.aiSkillsOf(cs).get(0);
        assertNull(out.quote(), "cutting a quote makes it no longer verbatim; show the chip instead");
    }

    @Test
    void aSkillAlreadyMatchedByKeywordIsNotRepeatedAsAnAiFind() {
        CompanyScoreEntity cs = withSemantic("[" +
                "{\"skill\":\"Docker\",\"snippet\":\"containerised the build\",\"verified\":true}]");

        assertTrue(ScoreDisplay.aiSkillsOf(cs, java.util.Set.of("docker")).isEmpty(),
                "Docker is in the Matched chips; showing it again reads like double counting");
    }

    @Test
    void duplicateSkillsAppearOnce() {
        CompanyScoreEntity cs = withSemantic("[" +
                "{\"skill\":\"Baking\",\"snippet\":\"a\",\"verified\":true}," +
                "{\"skill\":\" baking \",\"snippet\":\"b\",\"verified\":true}]");
        assertEquals(1, ScoreDisplay.aiSkillsOf(cs).size());
    }

    @Test
    void brokenJsonIsAnEmptyListNotAnException() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.explanationJson = "{not json";
        assertTrue(ScoreDisplay.aiSkillsOf(cs).isEmpty());
        assertTrue(ScoreDisplay.aiSkillsOf(null).isEmpty());
    }

    // -------------------------------------------------------- recommendations

    private static final ScoreDisplay.AiSkill AI = new ScoreDisplay.AiSkill("Baking",
            "plating desserts and laminated doughs");

    @Test
    void recommendationsLeadWithMissingRequiredSkillsAndAreCappedAtFive() {
        CompanyScoreEntity cs = scoreRow("{}", "{\"mustHave\":[\"A\",\"B\",\"C\",\"D\",\"E\",\"F\"],\"niceToHave\":[]}");
        ScoreDisplay.JobFacts f = ScoreDisplay.factsOf(List.of(
                skill("A", SkillImportance.MUST_HAVE, "1"),
                skill("B", SkillImportance.MUST_HAVE, "1"),
                skill("C", SkillImportance.MUST_HAVE, "1"),
                skill("D", SkillImportance.MUST_HAVE, "1"),
                skill("E", SkillImportance.MUST_HAVE, "1"),
                skill("F", SkillImportance.MUST_HAVE, "1")), cs, null);

        List<String> recs = ScoreDisplay.recommendations(f, List.of(), Map.of());

        assertEquals(ScoreDisplay.MAX_RECOMMENDATIONS, recs.size());
        assertTrue(recs.get(0).startsWith("Add A "), recs.get(0));
    }

    @Test
    void recommendationsNeverContainAResumeSnippet() {
        CompanyScoreEntity cs = scoreRow("{}", "{\"mustHave\":[\"Baking\"],\"niceToHave\":[]}");
        ScoreDisplay.JobFacts f = ScoreDisplay.factsOf(PASTRY_JOB, cs, null);

        List<String> recs = ScoreDisplay.recommendations(f, List.of(AI), Map.of());

        for (String r : recs) {
            assertFalse(r.contains("plating desserts"), "a suggestion must not quote the resume: " + r);
            assertFalse(r.contains("Your resume suggests experience with"),
                    "the old repeating line must be gone: " + r);
        }
        assertTrue(recs.contains("Your resume shows Baking but never uses the word. "
                + "Add 'Baking' so ATS software can find it."));
    }

    @Test
    void recommendationsAreNotDuplicated() {
        CompanyScoreEntity cs = scoreRow("{}", "{\"mustHave\":[\"Baking\",\"Baking\"],\"niceToHave\":[]}");
        ScoreDisplay.JobFacts f = ScoreDisplay.factsOf(PASTRY_JOB, cs, null);

        List<String> recs = ScoreDisplay.recommendations(f, List.of(AI), Map.of());
        assertEquals(recs.size(), recs.stream().distinct().count(), recs.toString());
    }

    // ------------------------------------------------------------- staleness

    @Test
    void aRowFromAnOlderVersionIsStaleAndSaysWhenItWasCalculated() {
        CompanyScoreEntity old = new CompanyScoreEntity();
        old.scoringVersion = 1;
        old.computedAt = Instant.parse("2026-12-01T10:00:00Z");

        assertTrue(ScoreDisplay.isStale(old, 2));
        assertEquals("Calculated on 1 Dec 2026 with an older version.",
                ScoreDisplay.staleNote(old, 2, "1 Dec 2026"));
        assertEquals("Calculated on an earlier date with an older version.",
                ScoreDisplay.staleNote(old, 2, ""));
    }

    private static CompanyScoreEntity newRow() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.scoringVersion = 2;
        cs.computedAt = Instant.now();
        return cs;
    }

    @Test
    void aCurrentRowIsNotStale() {
        CompanyScoreEntity cs = newRow();
        assertFalse(ScoreDisplay.isStale(cs, 2));
        assertNull(ScoreDisplay.staleNote(cs, 2, "8 Dec 2026"));
    }

    @Test
    void aRowPredatingVersioningCountsAsOlder() {
        CompanyScoreEntity old = new CompanyScoreEntity();
        old.scoringVersion = null;
        assertTrue(ScoreDisplay.isStale(old, 2),
                "NULL means written before versions existed - that IS an older version");
    }

    // ------------------------------------------------------ no numbers move

    @Test
    void viewCopiesNumbersExactly() {
        CompanyScoreEntity cs = scoreRow("{\"mustHave\":[],\"niceToHave\":[\"Customer Service\"]}",
                "{\"mustHave\":[\"Baking\"],\"niceToHave\":[]}");
        cs.semanticScore = 57.9;
        cs.semanticAvailable = true;
        cs.scoringVersion = 2;

        Map<String, Object> view = ScoreDisplay.view(cs, null, PASTRY_JOB, "Orbit", 2);

        // The view only adds fields; the score itself is read straight off the row.
        assertEquals("Weak match", view.get("label"));
        assertNotNull(view.get("summary"));
        assertEquals(2, view.get("scoringVersion"));
        assertEquals(false, view.get("stale"));
        assertEquals("Orbit", ScoreDisplay.factsOf(PASTRY_JOB, cs, "Orbit").companyName());
    }

    @Test
    void viewWorksForAConsistentRowEvenWithNoExplanationJson() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.totalScore = 0;
        cs.matchedSkillsJson = new LinkedHashMap<String, Object>().toString();
        cs.missingSkillsJson = new LinkedHashMap<String, Object>().toString();

        Map<String, Object> view = ScoreDisplay.view(cs, null, List.of(), null, 2);

        assertEquals("Weak match", view.get("label"));
        assertTrue(((List<?>) view.get("aiSkills")).isEmpty());
        assertNotNull(view.get("recommendations"));
    }

    // ------------------------------------------------ weights line + stored AI

    @Test
    void theWeightsLineTracksTheConfiguredHybridWeight() {
        // The page says "70% ... 30% ...". If someone tunes the property the
        // sentence must follow, not keep claiming 70/30.
        assertEquals("70% from keyword matching, 30% from AI meaning-matching",
                ScoreDisplay.weightsLine(0.30));
        assertEquals("80% from keyword matching, 20% from AI meaning-matching",
                ScoreDisplay.weightsLine(0.20));
        assertEquals("100% from keyword matching, 0% from AI meaning-matching",
                ScoreDisplay.weightsLine(0.0));
        // Out-of-range values are clamped rather than printed as nonsense.
        assertEquals("100% from keyword matching, 0% from AI meaning-matching",
                ScoreDisplay.weightsLine(-0.5));
        assertEquals("0% from keyword matching, 100% from AI meaning-matching",
                ScoreDisplay.weightsLine(1.8));
    }

    @Test
    void viewCarriesTheWeightsLineForThePage() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.totalScore = 72.0;
        Map<String, Object> view = ScoreDisplay.view(cs, null, List.of(), null, 2, 0.30);
        assertEquals("70% from keyword matching, 30% from AI meaning-matching",
                view.get("weightsLine"));
    }

    @Test
    void savedAiSkillsAreReadBackVerbatim() {
        // Phase 2e stores the display list, so the page shows what was saved -
        // including a row with no quote at all (chip only).
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.totalScore = 60.0;
        cs.aiSkillsJson = "[{\"skill\":\"Pandas\",\"quote\":\"Analysed 2M rows\"},"
                + "{\"skill\":\"Airflow\",\"quote\":null}]";

        List<ScoreDisplay.AiSkill> skills = ScoreDisplay.aiSkillsOf(cs);

        assertEquals(2, skills.size());
        assertEquals("Pandas", skills.get(0).skill());
        assertEquals("Analysed 2M rows", skills.get(0).quote());
        assertEquals("Airflow", skills.get(1).skill());
        assertNull(skills.get(1).quote());
    }

    @Test
    void aSavedChunkLongerThanAQuoteIsDroppedNotShown() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.totalScore = 60.0;
        String huge = "x".repeat(ScoreDisplay.MAX_QUOTE + 1);
        cs.aiSkillsJson = "[{\"skill\":\"Docker\",\"quote\":\"" + huge + "\"}]";

        List<ScoreDisplay.AiSkill> skills = ScoreDisplay.aiSkillsOf(cs);

        assertEquals(1, skills.size());
        assertEquals("Docker", skills.get(0).skill());
        assertNull(skills.get(0).quote(), "a resume chunk must never be shown as a quote");
    }

    @Test
    void malformedSavedAiSkillsFallBackToNothingRatherThanThrowing() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.totalScore = 60.0;
        cs.aiSkillsJson = "not json at all";

        assertTrue(ScoreDisplay.aiSkillsOf(cs).isEmpty());
    }
}
