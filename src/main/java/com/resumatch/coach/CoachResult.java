package com.resumatch.coach;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything one coaching run says, in the shape the page draws.
 *
 * <p>The record is deliberately boring: lists of small value objects, each one
 * already validated and capped by the time it gets here. Both the rule coach and
 * the AI coach fill the same shape, so the page has no idea - and no reason to
 * care - which of the two produced it. The only difference the page is allowed
 * to see is {@link #source}.</p>
 *
 * <p>Nothing here is stored. A CoachResult exists for the length of one request
 * and is then dropped; see PHASE4-NOTES.md for why that is on purpose.</p>
 */
public class CoachResult {

    /** Badge text on the page: "AI tips" or "Quick checks". */
    public String source = SOURCE_RULES;
    public static final String SOURCE_AI = "ai";
    public static final String SOURCE_RULES = "rules";

    /** The friendly sentence shown when the AI could not be used. Null when it could. */
    public String note;

    /** Two or three plain sentences about the resume. */
    public String summary = "";

    /** Up to four short points. */
    public List<String> strengths = new ArrayList<>();

    /** Up to eight fixes, grouped by priority on the page. */
    public List<Fix> fixes = new ArrayList<>();

    /** Up to five before/after line rewrites. */
    public List<Rewrite> rewrites = new ArrayList<>();

    /** Skills the target job asks for that the resume does not show. Empty without a target. */
    public List<String> missingKeywords = new ArrayList<>();

    /** The sentence that must sit beside the missing-keyword chips. Always the same. */
    public static final String KEYWORD_NOTE = "Add only if you really have this";

    /** The file name a person recognises, e.g. "Backend focus v1.txt". */
    public String resumeFileName;

    /** Title of the job this was tuned to, or null for general advice. */
    public String targetTitle;

    public Instant generatedAt = Instant.now();

    /** One thing to fix. */
    public static class Fix {
        /** Summary | Skills | Experience | Projects | Education | Format */
        public String section;
        public String issue;
        public String suggestion;
        /** high | medium | low */
        public String priority;

        public Fix() {
        }

        public Fix(String section, String issue, String suggestion, String priority) {
            this.section = section;
            this.issue = issue;
            this.suggestion = suggestion;
            this.priority = priority;
        }
    }

    /** One line, as written, and a stronger version of it. */
    public static class Rewrite {
        /** An exact line from the resume (whitespace-normalised). */
        public String original;
        public String improved;
        /** One short sentence: what the change does and why it helps. */
        public String why;

        public Rewrite() {
        }

        public Rewrite(String original, String improved, String why) {
            this.original = original;
            this.improved = improved;
            this.why = why;
        }
    }

    // ------------------------------------------------------------------ output

    /**
     * The JSON body the page receives. Field names are camelCase and stable;
     * the page is written against exactly these.
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", source);
        out.put("note", note);
        out.put("summary", summary);
        out.put("strengths", strengths);

        List<Map<String, Object>> fixList = new ArrayList<>();
        for (Fix f : fixes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("section", f.section);
            m.put("issue", f.issue);
            m.put("suggestion", f.suggestion);
            m.put("priority", f.priority);
            fixList.add(m);
        }
        out.put("fixes", fixList);

        List<Map<String, Object>> reList = new ArrayList<>();
        for (Rewrite r : rewrites) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("original", r.original);
            m.put("improved", r.improved);
            m.put("why", r.why);
            reList.add(m);
        }
        out.put("bulletRewrites", reList);

        out.put("missingKeywords", missingKeywords);
        out.put("missingKeywordsNote", missingKeywords.isEmpty() ? null : KEYWORD_NOTE);
        out.put("resumeFileName", resumeFileName);
        out.put("targetTitle", targetTitle);
        out.put("generatedAt", generatedAt);
        return out;
    }

    /** A deep copy, so the AI path can start from the rule result without sharing lists. */
    public CoachResult copy() {
        CoachResult c = new CoachResult();
        c.source = source;
        c.note = note;
        c.summary = summary;
        c.strengths = new ArrayList<>(strengths);
        c.fixes = new ArrayList<>(fixes);
        c.rewrites = new ArrayList<>(rewrites);
        c.missingKeywords = new ArrayList<>(missingKeywords);
        c.resumeFileName = resumeFileName;
        c.targetTitle = targetTitle;
        c.generatedAt = generatedAt;
        return c;
    }
}
