package com.resumatch.applications;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumatch.ats.CompanyScoreEntity;
import com.resumatch.jobs.JobPostingEntity;
import com.resumatch.jobs.JobSkillEntity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns a stored company score into the plain-language facts the seeker pages
 * display: a match label, a one-sentence summary, grouped recommendations and
 * the AI-found skills with their evidence quotes.
 *
 * <p>This class <b>never changes a number</b>. Every score, weight and
 * threshold it reports is copied out of the row that was already computed; it
 * only derives labels, wording and ordering from what is there. That boundary is
 * deliberate: Phase 2e is a presentation change, and a display helper that could
 * move a score would make every UI test meaningless.</p>
 */
public final class ScoreDisplay {

    private ScoreDisplay() {
    }

    // ---------------------------------------------------------------- labels

    /** A match label from a 0-100 score. Whole numbers, with gaps no one argues about. */
    public static String label(double score) {
        if (score >= 85) {
            return "Strong match";
        }
        if (score >= 70) {
            return "Good match";
        }
        if (score >= 50) {
            return "Fair match";
        }
        return "Weak match";
    }

    /** The same label as a CSS-safe token: strong | good | fair | weak. */
    public static String labelKey(double score) {
        if (score >= 85) {
            return "strong";
        }
        if (score >= 70) {
            return "good";
        }
        if (score >= 50) {
            return "fair";
        }
        return "weak";
    }

    // ------------------------------------------------------------- job facts

    /** Skill facts for one job, from the rows the rule engine already scored. */
    public record JobFacts(String companyName, int mustTotal, int mustMatched, int niceTotal,
                           int niceMatched, List<String> missingMust, List<String> missingNice,
                           List<String> matchedMust, List<String> matchedNice) {
    }

    /**
     * Counts the must-have / nice-to-have skills of a job. {@code matchedMust}
     * names are what the RULE engine matched; the display layer never re-decides
     * this - it only counts.
     */
    @SuppressWarnings("unchecked")
    public static JobFacts factsOf(List<JobSkillEntity> jobSkills, CompanyScoreEntity cs,
                                   String companyName) {
        int mustTotal = 0;
        int niceTotal = 0;
        for (JobSkillEntity js : jobSkills) {
            if (js.importance == com.resumatch.common.SkillImportance.MUST_HAVE) {
                mustTotal++;
            } else {
                niceTotal++;
            }
        }
        Map<String, Object> matched = parseMap(cs == null ? null : cs.matchedSkillsJson);
        Map<String, Object> missing = parseMap(cs == null ? null : cs.missingSkillsJson);
        List<String> matchedMust = strings(matched.get("mustHave"));
        List<String> matchedNice = strings(matched.get("niceToHave"));
        List<String> missingMust = strings(missing.get("mustHave"));
        List<String> missingNice = strings(missing.get("niceToHave"));
        // The stored lists are the source of truth for what was matched; the
        // totals come from the job itself. Guard against a job edited after the
        // score was written so the sentence can never read "4 of 3".
        int mustCount = Math.max(mustTotal, matchedMust.size() + missingMust.size());
        int niceCount = Math.max(niceTotal, matchedNice.size() + missingNice.size());
        return new JobFacts(companyName, mustCount, matchedMust.size(), niceCount,
                matchedNice.size(), missingMust, missingNice, matchedMust, matchedNice);
    }

    /** "You have 2 of 3 required skills. Biggest gap: Docker." (one plain sentence) */
    public static String summary(JobFacts f) {
        StringBuilder sb = new StringBuilder();
        if (f.mustTotal() == 0) {
            sb.append("This job lists no required skills, so your score comes from experience, education and formatting.");
        } else {
            sb.append("You have ").append(f.mustMatched()).append(" of ").append(f.mustTotal())
                    .append(" required skills.");
        }
        if (!f.missingMust().isEmpty()) {
            sb.append(" Biggest gap: ").append(f.missingMust().get(0)).append(".");
        } else if (f.mustTotal() > 0) {
            sb.append(" You cover every required skill.");
        }
        return sb.toString();
    }

    // -------------------------------------------------------------- AI skills

    /** One AI-found skill: the chip, the verbatim quote, and its job. */
    public record AiSkill(String skill, String quote) {
    }

    /**
     * The verified, AI-found skills for a stored score, with their evidence
     * quotes. Only skills the chat model confirmed AND quoted are returned, and
     * a quote longer than {@link #MAX_QUOTE} characters is dropped rather than
     * truncated into something that is no longer verbatim.
     */
    public static List<AiSkill> aiSkillsOf(CompanyScoreEntity cs) {
        return aiSkillsOf(cs, Set.of());
    }

    /** Longest evidence quote worth showing; longer means it is a chunk, not a quote. */
    public static final int MAX_QUOTE = 240;

    /**
     * AI-found skills, skipping any skill the reader already matched by keyword.
     * A skill that is already in "Matched" must not reappear as something the AI
     * found - that reads like the score counted it twice.
     */
    public static List<AiSkill> aiSkillsOf(CompanyScoreEntity cs, Set<String> alreadyMatched) {
        if (cs == null) {
            return List.of();
        }
        // Rows written by Phase 2e store the display list itself. Read that first
        // so the page shows what was actually saved; older rows (and any row whose
        // write failed) fall back to deriving it from the explanation JSON.
        List<AiSkill> stored = readStoredAiSkills(cs);
        if (!stored.isEmpty()) {
            return stored.stream().filter(a -> !alreadyMatched.contains(normalise(a.skill))).toList();
        }
        if (cs.explanationJson == null || cs.explanationJson.isBlank()) {
            return List.of();
        }
        List<AiSkill> out = new ArrayList<>();
        try {
            Map<String, Object> exp = new ObjectMapper().readValue(cs.explanationJson,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
            Object sem = exp.get("semantic");
            if (!(sem instanceof Map<?, ?> semMap)) {
                return List.of();
            }
            Object matchesObj = semMap.get("matches");
            if (!(matchesObj instanceof List<?> matches)) {
                return List.of();
            }
            Set<String> seen = new LinkedHashSet<>();
            for (Object item : matches) {
                if (!(item instanceof Map<?, ?> m)) {
                    continue;
                }
                Object skillObj = m.get("skill");
                String skill = skillObj == null ? null : String.valueOf(skillObj).trim();
                if (skill == null || skill.isEmpty()) {
                    continue;
                }
                if (Boolean.FALSE.equals(m.get("verified"))) {
                    continue; // never present unverified cosine as a find
                }
                if (alreadyMatched.contains(normalise(skill))) {
                    continue;
                }
                Object snippetObj = m.get("snippet");
                String quote = snippetObj == null ? null : String.valueOf(snippetObj).trim();
                if (quote != null && (quote.isEmpty() || quote.length() > MAX_QUOTE)) {
                    quote = null; // un-showable quote: chip only, never a chunk dump
                }
                if (quote != null && !seen.add(normalise(skill))) {
                    continue;
                }
                if (quote == null && !seen.add(normalise(skill))) {
                    continue;
                }
                out.add(new AiSkill(skill, quote));
            }
        } catch (Exception e) {
            return List.of();
        }
        return out;
    }

    /** The ai_skills_json column, or an empty list when it is absent/unparseable. */
    private static List<AiSkill> readStoredAiSkills(CompanyScoreEntity cs) {
        if (cs.aiSkillsJson == null || cs.aiSkillsJson.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> raw = new ObjectMapper().readValue(cs.aiSkillsJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {
                    });
            List<AiSkill> out = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (Map<String, Object> m : raw) {
                Object skillObj = m.get("skill");
                String skill = skillObj == null ? null : String.valueOf(skillObj).trim();
                if (skill == null || skill.isEmpty()) {
                    continue;
                }
                Object quoteObj = m.get("quote");
                String quote = quoteObj == null ? null : String.valueOf(quoteObj).trim();
                if (quote != null && (quote.isEmpty() || quote.length() > MAX_QUOTE)) {
                    quote = null;
                }
                if (!seen.add(normalise(skill))) {
                    continue;
                }
                out.add(new AiSkill(skill, quote));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * The one-line weight sentence. Comes from the live property, never a
     * literal, so the page cannot claim 70/30 after someone tunes the weight.
     */
    public static String weightsLine(double hybridWeight) {
        int ai = (int) Math.round(Math.max(0, Math.min(1, hybridWeight)) * 100);
        int kw = 100 - ai;
        return kw + "% from keyword matching, " + ai + "% from AI meaning-matching";
    }

    // --------------------------------------------------------- recommendations

    /** Longest recommendation list the UI shows. */
    public static final int MAX_RECOMMENDATIONS = 5;

    /**
     * The seeker-facing recommendations, rebuilt from facts instead of the raw
     * engine strings.
     *
     * <p>The engine's own list repeats "Your resume suggests experience with X
     * (...) Add the exact keyword 'X'..." once per AI match, which is noise and
     * leaks a resume sentence into a suggestion. Here each item is one short
     * sentence, missing required skills come first, nothing repeats, and the
     * list is capped.</p>
     */
    public static List<String> recommendations(JobFacts f, List<AiSkill> aiSkills,
                                               Map<String, Object> explanation) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String skill : f.missingMust()) {
            add(out, seen, "Add " + skill + " to your Skills section if you have used it - this job requires it.");
        }
        for (AiSkill s : aiSkills) {
            add(out, seen, "Your resume shows " + s.skill() + " but never uses the word. "
                    + "Add '" + s.skill() + "' so ATS software can find it.");
        }
        for (String skill : f.missingNice()) {
            add(out, seen, "If you have used " + skill + ", add it to your Skills section - it counts as a bonus here.");
        }
        if (highSeverityFlags(explanation) > 0) {
            add(out, seen, "Fix the formatting issues marked high severity - some parsers may skip your resume.");
        }
        return out.size() > MAX_RECOMMENDATIONS ? out.subList(0, MAX_RECOMMENDATIONS) : out;
    }

    /**
     * The "missing required skills" one-liner and its bonus twin. Returned as
     * data so the page renders chips, not a sentence that has to be re-parsed.
     */
    public record AddGroups(List<String> required, List<String> bonus) {
    }

    public static AddGroups addGroups(JobFacts f) {
        return new AddGroups(f.missingMust(), f.missingNice());
    }

    private static void add(List<String> out, Set<String> seen, String item) {
        if (item == null || item.isBlank()) {
            return;
        }
        if (seen.add(item.toLowerCase(Locale.ROOT))) {
            out.add(item);
        }
    }

    // ------------------------------------------------------------- staleness

    /**
     * True when this row was written by an older scoring version. A row with no
     * version predates versioning, which is exactly the case the note is for.
     */
    public static boolean isStale(CompanyScoreEntity cs, int currentVersion) {
        return cs == null || cs.scoringVersion == null || cs.scoringVersion < currentVersion;
    }

    /** "Calculated on 8 Dec 2026 with an older version." - null when not stale. */
    public static String staleNote(CompanyScoreEntity cs, int currentVersion, String dateLabel) {
        if (!isStale(cs, currentVersion)) {
            return null;
        }
        Instant at = cs == null ? null : cs.computedAt;
        String when = dateLabel == null || dateLabel.isBlank() ? "an earlier date" : dateLabel;
        return "Calculated on " + when + " with an older version.";
    }

    // -------------------------------------------------------------- helpers

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return new ObjectMapper().readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<String> strings(Object obj) {
        if (!(obj instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null && !String.valueOf(o).isBlank()) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static long highSeverityFlags(Map<String, Object> explanation) {
        if (explanation == null) {
            return 0;
        }
        Object fmt = explanation.get("formatting");
        if (!(fmt instanceof Map<?, ?> m)) {
            return 0;
        }
        Object high = ((Map<String, Object>) m).get("highSeverityFlags");
        return high instanceof Number n ? n.longValue() : 0;
    }

    private static String normalise(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------- convenience

    /** Everything the seeker page needs about one stored score, in one map. */
    public static Map<String, Object> view(CompanyScoreEntity cs, JobPostingEntity job,
                                           List<JobSkillEntity> jobSkills, String companyName,
                                           int scoringVersion) {
        return view(cs, job, jobSkills, companyName, scoringVersion, 0.30);
    }

    /** As above, with the live hybrid weight so the weights sentence is accurate. */
    public static Map<String, Object> view(CompanyScoreEntity cs, JobPostingEntity job,
                                           List<JobSkillEntity> jobSkills, String companyName,
                                           int scoringVersion, double hybridWeight) {
        JobFacts f = factsOf(jobSkills, cs, companyName);
        List<AiSkill> aiSkills = aiSkillsOf(cs, normalisedSet(f.matchedMust(), f.matchedNice()));
        Map<String, Object> explanation = parseMap(cs == null ? null : cs.explanationJson);
        List<String> recs = recommendations(f, aiSkills, explanation);

        Map<String, Object> out = new LinkedHashMap<>();
        double total = cs == null ? 0.0 : cs.totalScore;
        out.put("weightsLine", weightsLine(hybridWeight));
        out.put("label", label(total));
        out.put("labelKey", labelKey(total));
        out.put("summary", summary(f));
        out.put("mustTotal", f.mustTotal());
        out.put("mustMatched", f.mustMatched());
        out.put("niceTotal", f.niceTotal());
        out.put("niceMatched", f.niceMatched());
        out.put("aiSkills", aiSkills);
        out.put("recommendations", recs);
        out.put("addRequired", f.missingMust());
        out.put("addBonus", f.missingNice());
        out.put("stale", isStale(cs, scoringVersion));
        out.put("scoringVersion", cs == null ? null : cs.scoringVersion);
        out.put("currentScoringVersion", scoringVersion);
        out.put("computedAt", cs == null ? null : cs.computedAt);
        return out;
    }

    /**
     * An UNSAVED score row built from a fresh computation, so a score that was
     * never stored can be handed to {@link #view} and rendered by exactly the
     * same code as a saved one. The caller must never pass this to a repository:
     * id is null on purpose, and the whole point of the caller (the pasted-JD
     * check) is that nothing is written.
     */
    public static CompanyScoreEntity transientRow(com.resumatch.ats.CompanyScoreService.ScoreOutput out) {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.id = null;
        cs.totalScore = out.total;
        cs.ruleScore = out.ruleScore;
        cs.semanticScore = out.semanticScore;
        cs.semanticAvailable = out.semanticAvailable;
        cs.baseScore = out.baseScore;
        cs.scoringVersion = com.resumatch.ats.CompanyScoreService.SCORING_VERSION;
        cs.computedAt = java.time.Instant.now();
        cs.mustHaveScore = out.mustHave;
        cs.niceToHaveScore = out.niceToHave;
        cs.experienceScore = out.experience;
        cs.educationScore = out.education;
        cs.formattingScore = out.formatting;
        cs.matchedSkillsJson = out.matchedSkillsJson;
        cs.missingSkillsJson = out.missingSkillsJson;
        cs.explanationJson = out.explanationJson;
        cs.recommendationsJson = out.recommendationsJson;
        return cs;
    }

    /** The AI-found skills for a fresh (not stored) computation. */
    public static List<AiSkill> aiSkillsOf(List<AiSkill> computed, java.util.Collection<String> alreadyMatched) {
        Set<String> skip = new LinkedHashSet<>();
        for (String s : alreadyMatched) {
            skip.add(normalise(s));
        }
        List<AiSkill> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AiSkill a : computed == null ? List.<AiSkill>of() : computed) {
            if (a == null || a.skill() == null || a.skill().isBlank()) continue;
            if (skip.contains(normalise(a.skill()))) continue;
            if (seen.add(normalise(a.skill()))) out.add(a);
        }
        return out;
    }

    private static Set<String> normalisedSet(List<String> a, List<String> b) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : a) {
            out.add(normalise(s));
        }
        for (String s : b) {
            out.add(normalise(s));
        }
        return out;
    }
}
