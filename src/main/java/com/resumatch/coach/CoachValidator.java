package com.resumatch.coach;

import com.resumatch.jd.ParsedJob;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides which parts of an AI coaching reply are allowed to reach the seeker.
 *
 * <p>The model is asked for strict JSON, and then almost none of it is taken on
 * trust. The rules below are the whole point of this class:</p>
 *
 * <ul>
 *   <li><b>A rewrite must quote the resume.</b> {@code bulletRewrites.original}
 *       has to be a real substring of the resume text after whitespace is
 *       normalised. A line the model made up is dropped, because a "before" that
 *       is not in the resume is advice about a resume that does not exist.</li>
 *   <li><b>A rewrite must not invent facts.</b> If the improved line contains a
 *       number, percentage, year, company or technology that the original line -
 *       or the resume as a whole - does not contain, the rewrite is dropped. A
 *       metric the seeker does not have cannot be written into their resume.</li>
 *   <li><b>Missing keywords come from the job parse, never from the model.</b>
 *       The validator intersects whatever the model lists against the skills the
 *       job parser actually found. A skill that survives this check is, by
 *       construction, one the job asked for.</li>
 *   <li><b>Everything is capped and trimmed.</b> List sizes, string lengths,
 *       unknown fields and unknown sections are all discarded quietly. A model
 *       that answers in the wrong shape degrades to "less advice", never to a
 *       broken page.</li>
 * </ul>
 *
 * <p>Nothing here throws on bad input; the caller treats an empty result as "the
 * AI added nothing" and keeps the rule-based answer.</p>
 */
public final class CoachValidator {

    /** Caps. Same numbers the prompt asks for; the prompt is a request, this is the rule. */
    public static final int MAX_STRENGTHS = 4;
    public static final int MAX_FIXES = 8;
    public static final int MAX_REWRITES = 5;
    public static final int MAX_KEYWORDS = 12;

    /** Longest strings kept from the model. */
    public static final int MAX_SUMMARY = 700;
    public static final int MAX_STRENGTH = 200;
    public static final int MAX_ISSUE = 300;
    public static final int MAX_SUGGESTION = 400;
    public static final int MAX_WHY = 220;
    public static final int MAX_REWRITE_TEXT = 500;

    /** The only sections a fix may name. Anything else becomes "Format". */
    public static final List<String> SECTIONS =
            List.of("Summary", "Skills", "Experience", "Projects", "Education", "Format");
    /** The only priorities a fix may carry. */
    public static final List<String> PRIORITIES = List.of("high", "medium", "low");

    /**
     * A placeholder the model is allowed to use where a real number should go:
     * {@code [X%]}, {@code [number]}, {@code [N]}, {@code [count]}. Any other
     * new digit sequence is treated as an invented fact.
     */
    private static final Pattern PLACEHOLDER =
            Pattern.compile("\\[\\s*(?:x|n|number|count|value|amount|qty|percent(?:age)?)\\s*%?\\s*\\]",
                    Pattern.CASE_INSENSITIVE);

    private static final Pattern ANY_DIGIT_GROUP = Pattern.compile("\\d[\\d,.]*\\s*%?");
    /**
     * A word, plus the characters a technology name may contain (.NET, C++, C#,
     * Node.js). Trailing punctuation is stripped after the match - otherwise
     * "React." at the end of a sentence becomes the token "react." and a rewrite
     * that legitimately says "React" looks like an invented name.
     */
    private static final Pattern WORD = Pattern.compile("[A-Za-z][A-Za-z0-9+#.\\-]*");

    /**
     * Words that appear in nearly every rewrite and mean nothing as "a new
     * technology". Deliberately short and literal: a verb that is capitalised in
     * the middle of a sentence is suspicious ({@code Built}, {@code Reduced}) and
     * deserves the same scrutiny as a noun. Only words that are genuinely
     * unavoidable - articles, prepositions, the pronoun "I" - are exempt.
     */
    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "for", "with", "by",
            "to", "of", "in", "on", "at", "as", "is", "was", "were", "are", "be", "been",
            "it", "its", "this", "that", "these", "those", "which", "who", "what", "when",
            "where", "while", "from", "into", "over", "under", "then", "than", "also",
            "my", "our", "we", "i", "you", "they", "he", "she", "their", "there",
            "more", "most", "less", "fewer", "many", "much", "some", "all", "any", "each",
            "every", "across", "through", "within", "during", "after", "before", "between",
            "up", "down", "out", "off", "so", "such", "very", "just", "only", "new", "key",
            "responsibility", "responsibilities", "responsible", "duties", "duty");

    private CoachValidator() {
    }

    /** Everything the validator needs to know, plus what it decided to keep. */
    public static class Validated {
        public String summary;
        public List<String> strengths = new ArrayList<>();
        public List<CoachResult.Fix> fixes = new ArrayList<>();
        public List<CoachResult.Rewrite> rewrites = new ArrayList<>();
        public List<String> missingKeywords = new ArrayList<>();

        /** Human-readable reasons things were dropped. Diagnostics and the notes file. */
        public List<String> dropped = new ArrayList<>();

        /** True when the reply produced nothing at all worth showing. */
        public boolean isEmpty() {
            return (summary == null || summary.isBlank())
                    && strengths.isEmpty() && fixes.isEmpty() && rewrites.isEmpty();
        }
    }

    /**
     * The whole check.
     *
     * @param raw      the model's parsed JSON
     * @param resumeText    the resume the advice is about
     * @param jobParse the job parse when a target was given, else null
     */
    public static Validated validate(Map<?, ?> raw, String resumeText, ParsedJob jobParse) {
        Validated v = new Validated();
        if (raw == null) {
            return v;
        }
        String normResume = normalise(resumeText);

        v.summary = trimText(raw.get("summary"), MAX_SUMMARY, v, "summary");
        v.strengths = strengths(raw.get("strengths"), v);
        v.fixes = fixes(raw.get("fixes"), v);
        v.rewrites = rewrites(raw.get("bulletRewrites"), resumeText, normResume, v);
        v.missingKeywords = keywords(raw.get("missingKeywords"), jobParse, v);
        return v;
    }

    // --------------------------------------------------------------- sections

    private static List<String> strengths(Object raw, Validated v) {
        List<String> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            String s = trimText(item, MAX_STRENGTH, v, "a strength");
            if (s != null && !out.contains(s)) {
                out.add(s);
            }
            if (out.size() >= MAX_STRENGTHS) {
                break;
            }
        }
        return out;
    }

    private static List<CoachResult.Fix> fixes(Object raw, Validated v) {
        List<CoachResult.Fix> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        int index = 0;
        for (Object item : list) {
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                v.dropped.add("fix " + index + ": not an object");
                continue;
            }
            String section = canonicalSection(map.get("section"));
            String issue = trimText(map.get("issue"), MAX_ISSUE, v, "fix " + index + " issue");
            String suggestion = trimText(map.get("suggestion"), MAX_SUGGESTION, v,
                    "fix " + index + " suggestion");
            String priority = canonicalPriority(map.get("priority"));
            if (issue == null || suggestion == null) {
                v.dropped.add("fix " + index + ": missing issue or suggestion");
                continue;
            }
            out.add(new CoachResult.Fix(section, issue, suggestion, priority));
            if (out.size() >= MAX_FIXES) {
                break;
            }
        }
        return out;
    }

    /** Unknown sections become Format rather than inventing a heading. */
    static String canonicalSection(Object raw) {
        if (raw == null) {
            return "Format";
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        for (String known : SECTIONS) {
            if (known.toLowerCase(Locale.ROOT).equals(s)) {
                return known;
            }
        }
        // Common near-misses the model writes instead of the exact word.
        if (s.contains("skill")) {
            return "Skills";
        }
        if (s.contains("experience") || s.contains("work")) {
            return "Experience";
        }
        if (s.contains("project")) {
            return "Projects";
        }
        if (s.contains("educat") || s.contains("academic")) {
            return "Education";
        }
        if (s.contains("summary") || s.contains("profile") || s.contains("objective")) {
            return "Summary";
        }
        return "Format";
    }

    /** Unknown priorities become "medium": shown, but not shouting. */
    static String canonicalPriority(Object raw) {
        if (raw == null) {
            return "medium";
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        for (String known : PRIORITIES) {
            if (known.equals(s)) {
                return known;
            }
        }
        if (s.startsWith("h") || s.contains("urgent") || s.contains("critical")) {
            return "high";
        }
        if (s.startsWith("l") || s.contains("minor")) {
            return "low";
        }
        return "medium";
    }

    // -------------------------------------------------------------- rewrites

    private static List<CoachResult.Rewrite> rewrites(Object raw, String resumeText,
                                                     String normResume, Validated v) {
        List<CoachResult.Rewrite> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        int index = 0;
        for (Object item : list) {
            index++;
            if (!(item instanceof Map<?, ?> map)) {
                v.dropped.add("rewrite " + index + ": not an object");
                continue;
            }
            String original = trimText(map.get("original"), MAX_REWRITE_TEXT, v,
                    "rewrite " + index + " original");
            String improved = trimText(map.get("improved"), MAX_REWRITE_TEXT, v,
                    "rewrite " + index + " improved");
            String why = trimText(map.get("why"), MAX_WHY, v, "rewrite " + index + " why");
            if (original == null || improved == null) {
                v.dropped.add("rewrite " + index + ": missing original or improved");
                continue;
            }
            if (!normResume.isEmpty() && !normResume.contains(normalise(original))) {
                // The "before" is not a line of this resume. Whatever the model was
                // reading, it was not the file we sent it.
                v.dropped.add("rewrite " + index + ": original is not in the resume");
                continue;
            }
            String invented = inventedFact(original, improved, resumeText);
            if (invented != null) {
                v.dropped.add("rewrite " + index + ": invents " + invented);
                continue;
            }
            out.add(new CoachResult.Rewrite(original, improved, why == null ? "" : why));
            if (out.size() >= MAX_REWRITES) {
                break;
            }
        }
        return out;
    }

    /**
     * The highest-risk guard in the file: does {@code improved} state a fact the
     * resume does not contain?
     *
     * <p>Two things count as a fact: a number (with the placeholder forms
     * exempted) and a proper noun that looks like a technology or a company. Both
     * are checked against the resume, because if the number or the name is
     * already somewhere in the resume then the seeker really does have it.</p>
     *
     * @return a short description of what was invented, or null when the rewrite is clean
     */
    public static String inventedFact(String original, String improved, String resumeText) {
        if (improved == null) {
            return null;
        }
        // ---- numbers ----
        String withoutPlaceholders = PLACEHOLDER.matcher(improved).replaceAll(" ");
        Matcher m = ANY_DIGIT_GROUP.matcher(withoutPlaceholders);
        String resumeLower = normalise(resumeText);
        while (m.find()) {
            String number = m.group().trim();
            if (!resumeLower.contains(normalise(number))) {
                return "the number " + number;
            }
        }
        // ---- names/technologies ----
        Set<String> resumeWords = new LinkedHashSet<>();
        Matcher rw = WORD.matcher(resumeText == null ? "" : resumeText);
        while (rw.find()) {
            String w = cleanToken(rw.group());
            if (!w.isEmpty()) {
                resumeWords.add(w);
            }
        }
        // Words from the original are safe by definition: they are already in the
        // resume, since the original was verified as a substring of it.
        Matcher ow = WORD.matcher(original == null ? "" : original);
        while (ow.find()) {
            String w = cleanToken(ow.group());
            if (!w.isEmpty()) {
                resumeWords.add(w);
            }
        }
        Matcher iw = WORD.matcher(improved);
        while (iw.find()) {
            String word = iw.group();
            String lower = cleanToken(word);
            if (lower.length() < 2 || STOPWORDS.contains(lower)) {
                continue;
            }
            if (resumeWords.contains(lower)) {
                continue;
            }
            // A capitalised word we have never seen is a name the model brought
            // with it - a company, a technology, a certification - UNLESS it is
            // the first word of a sentence, where the capital is just grammar.
            // ("Reduced latency by 30%" starts with a verb, not a brand.)
            boolean capitalised = Character.isUpperCase(word.charAt(0));
            boolean sentenceStart = iw.start() == 0
                    || improved.substring(0, iw.start()).matches(".*[.!?:]\\s*");
            if (capitalised && !sentenceStart) {
                return "the name \"" + word + "\"";
            }
        }
        return null;
    }

    // -------------------------------------------------------------- keywords

    /**
     * Intersects the model's keyword guesses with the job parse. When there is no
     * job parse (general advice) the list is empty no matter what the model says
     * - the page only shows this block for a target job.
     */
    private static List<String> keywords(Object raw, ParsedJob jobParse, Validated v) {
        List<String> out = new ArrayList<>();
        if (jobParse == null) {
            if (raw instanceof List<?> list && !list.isEmpty()) {
                v.dropped.add("missingKeywords: " + list.size()
                        + " ignored because no job was given");
            }
            return out;
        }
        Set<String> allowed = new LinkedHashSet<>();
        for (String s : jobParse.requiredSkills) {
            if (s != null && !s.isBlank()) {
                allowed.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String s : jobParse.bonusSkills) {
            if (s != null && !s.isBlank()) {
                allowed.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            String s = item == null ? null : trimText(item, 80, v, "a keyword");
            if (s == null) {
                continue;
            }
            if (!allowed.contains(s.toLowerCase(Locale.ROOT))) {
                v.dropped.add("keyword \"" + s + "\": not in the job parse");
                continue;
            }
            if (!out.contains(s)) {
                out.add(s);
            }
            if (out.size() >= MAX_KEYWORDS) {
                break;
            }
        }
        return out;
    }

    // --------------------------------------------------------------- helpers

    /**
     * A matched token in comparison form: lowercased, with trailing dots and
     * commas removed. "Node.js" keeps its dot, "React." loses one.
     */
    static String cleanToken(String word) {
        if (word == null) {
            return "";
        }
        String w = word.toLowerCase(Locale.ROOT).replaceAll("[.,:;]+$", "");
        return w;
    }

    /** Trims, collapses whitespace and enforces the length cap. Null when unusable. */
    private static String trimText(Object raw, int max, Validated v, String what) {
        if (!(raw instanceof String) && !(raw instanceof Number)) {
            return null;
        }
        String s = String.valueOf(raw).replaceAll("\\s+", " ").trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || "none".equalsIgnoreCase(s)) {
            return null;
        }
        if (s.length() > max) {
            s = s.substring(0, max - 1).trim() + "\u2026";
            v.dropped.add(what + ": trimmed to " + max + " characters");
        }
        return s;
    }

    static String normalise(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }
}
