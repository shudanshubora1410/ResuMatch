package com.resumatch.coach;

import com.resumatch.ats.AliasIndex;
import com.resumatch.ats.SectionDetector;
import com.resumatch.ats.TextNormalizer;
import com.resumatch.jd.ParsedJob;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The resume coach that always works: no key, no network, no model.
 *
 * <p>Every finding here is a comparison between the resume text and something a
 * reader could point at in the text - a missing section, an address it does not
 * contain, a line with no number in it. That makes each one explainable, which
 * is the point: a student should be able to see why the coach said it, and
 * disagree.</p>
 *
 * <p>This class runs <b>first</b>, before any AI call, for two reasons. It gives
 * the AI something concrete to react to instead of asking it to start from
 * nothing, and it means an answer is already finished before the first network
 * call goes out - so an AI timeout costs the wait, never the result.</p>
 *
 * <p>It never changes a score. It reads the resume text and returns advice.</p>
 */
@Component
public class RuleCoach {

    // ------------------------------------------------------------------ limits

    /** Words below which a resume reads as too thin to say much about. */
    public static final int MIN_WORDS = 150;
    /** Words above which a reader (and most parsers) start losing track. */
    public static final int MAX_WORDS = 900;
    /** A bullet longer than this stops being a bullet and becomes a paragraph. */
    public static final int MAX_BULLET_WORDS = 30;
    /** How many advice items one run may return. */
    public static final int MAX_FIXES = 8;
    /** How many strengths. */
    public static final int MAX_STRENGTHS = 4;
    /** How many rewritten lines. */
    public static final int MAX_REWRITES = 5;
    /** Longest a single piece of displayed text may be. */
    public static final int MAX_TEXT = 260;

    /** Openers that describe a duty instead of a result. */
    private static final List<String> WEAK_OPENERS = List.of(
            "responsible for", "worked on", "helped", "assisted with", "duties included",
            "tasked with", "involved in", "participated in");

    /** A digit anywhere means the line carries a number, which is most of "shows a result". */
    private static final Pattern HAS_DIGIT = Pattern.compile("\\d");

    /** Lines that look like bullets: start with a marker, or are simply a full sentence. */
    private static final Pattern BULLET_PREFIX =
            Pattern.compile("^\\s*(?:[-*•·▪◦●]|\\d+[.)])\\s+");

    private final com.resumatch.skills.AliasIndexService aliasIndexService;

    public RuleCoach(com.resumatch.skills.AliasIndexService aliasIndexService) {
        this.aliasIndexService = aliasIndexService;
    }

    /** Test hook: a coach that answers with an empty dictionary (no keyword checks). */
    public static RuleCoach withoutDictionary() {
        return new RuleCoach(null);
    }

    // ------------------------------------------------------------------- input

    /**
     * One run's inputs. Everything the coach may look at, so a test can build it
     * without a database and the service can build it from one.
     */
    public static class Input {
        public String resumeText = "";
        public String resumeFileName;
        /** Parsed target job, or null for general advice. */
        public ParsedJob target;
        /** Title of the job this is tuned to, when there is one. */
        public String targetTitle;

        public static Input of(String resumeText) {
            Input i = new Input();
            i.resumeText = resumeText == null ? "" : resumeText;
            return i;
        }

        public Input target(ParsedJob p, String title) {
            this.target = p;
            this.targetTitle = title;
            return this;
        }
    }

    // -------------------------------------------------------------------- run

    /**
     * The whole rule-based opinion of one resume. Never throws, never returns
     * null, always returns something a person can act on.
     */
    public CoachResult coach(Input in) {
        CoachResult out = new CoachResult();
        out.source = CoachResult.SOURCE_RULES;
        String text = in == null || in.resumeText == null ? "" : in.resumeText;
        String norm = normaliseWhitespace(text);
        out.resumeFileName = in == null ? null : in.resumeFileName;
        out.targetTitle = in == null ? null : in.targetTitle;

        SectionDetector.SectionMap sections = SectionDetector.detect(text);
        List<String> lines = experienceBullets(text, sections);
        int words = wordCount(text);

        buildFixes(in, lines, sections, words, out);
        buildStrengths(lines, sections, words, out);
        buildRewrites(lines, out);
        buildSummary(sections, words, in == null ? null : in.target, out);
        return out;
    }

    // ------------------------------------------------------------------ fixes

    private void buildFixes(Input in, List<String> lines, SectionDetector.SectionMap sections,
                            int words, CoachResult out) {
        List<CoachResult.Fix> fixes = new ArrayList<>();

        // 1. Sections a reader expects to find.
        if (!sections.found.contains("skills")) {
            fixes.add(new CoachResult.Fix("Skills",
                    "There is no Skills section, so a reader has to hunt for your tools.",
                    "Add a short Skills section listing the languages, tools and frameworks you "
                            + "actually use. Keep it to things you could talk about for five minutes.",
                    "high"));
        }
        boolean hasExperience = sections.found.contains("experience");
        boolean hasProjects = sections.found.contains("projects");
        if (!hasExperience && !hasProjects) {
            fixes.add(new CoachResult.Fix("Experience",
                    "There is no Experience section and no Projects section.",
                    "Add one of them. Projects count: a thing you built, what it did, and what "
                            + "was hard about it is experience a reader can judge.",
                    "high"));
        }
        if (!sections.found.contains("education")) {
            fixes.add(new CoachResult.Fix("Education",
                    "There is no Education section.",
                    "Add your degree, the institution and the years, even if you are still "
                            + "studying. Say \"expected 2026\" if you have not finished.",
                    "medium"));
        }

        // 2. Contact details, checked on the raw text rather than the parsed fields
        //    so the advice is true even before anything was extracted.
        if (!sections.hasEmail) {
            fixes.add(new CoachResult.Fix("Format",
                    "No email address was found.",
                    "Put a professional email address in the first few lines. Without one a "
                            + "reader has nowhere to reply.",
                    "high"));
        }
        if (!sections.hasPhone) {
            fixes.add(new CoachResult.Fix("Format",
                    "No phone number was found.",
                    "Add a phone number, digits only with a country code if you are applying "
                            + "abroad.",
                    "medium"));
        }

        // 3. Bullets.
        List<String> weak = new ArrayList<>();
        List<String> unquantified = new ArrayList<>();
        List<String> tooLong = new ArrayList<>();
        for (String line : lines) {
            String lower = line.toLowerCase(Locale.ROOT);
            boolean isWeak = WEAK_OPENERS.stream().anyMatch(lower::startsWith);
            if (isWeak) {
                weak.add(line);
            } else if (!HAS_DIGIT.matcher(line).find()) {
                unquantified.add(line);
            }
            if (wordCount(line) > MAX_BULLET_WORDS) {
                tooLong.add(line);
            }
        }
        if (!weak.isEmpty()) {
            fixes.add(new CoachResult.Fix("Experience",
                    weak.size() + " bullet" + (weak.size() == 1 ? "" : "s")
                            + " start with a phrase like \"responsible for\", \"worked on\" or "
                            + "\"helped\", which describes a duty rather than a result.",
                    "Rewrite each one to start with what you did and end with what changed: "
                            + "\"Built X, which did Y\". The before-and-after section shows a "
                            + "rewriting of one of these.",
                    "high"));
        }
        if (!unquantified.isEmpty() && lines.size() >= 3) {
            fixes.add(new CoachResult.Fix("Experience",
                    unquantified.size() + " bullet" + (unquantified.size() == 1 ? "" : "s")
                            + " contain no number at all - no size, count, percentage or time.",
                    "Add the scale you honestly know: number of users, rows, requests, how long "
                            + "it took, how many people used it. If you do not know a number, "
                            + "describe the scale in words instead of inventing one.",
                    "medium"));
        }
        if (!tooLong.isEmpty()) {
            fixes.add(new CoachResult.Fix("Experience",
                    tooLong.size() + " bullet" + (tooLong.size() == 1 ? "" : "s")
                            + " run past about " + MAX_BULLET_WORDS + " words.",
                    "Split each long bullet in two, or cut the setup and keep the result. A "
                            + "reader skimming 40 resumes will not finish a paragraph.",
                    "low"));
        }

        // 4. Length.
        if (words < MIN_WORDS) {
            fixes.add(new CoachResult.Fix("Format",
                    "The resume is short: about " + words + " words.",
                    "That is thin even for one page. Add what each project or role actually "
                            + "involved - the part you built, the tools, and what changed - rather "
                            + "than padding with adjectives.",
                    "medium"));
        } else if (words > MAX_WORDS) {
            fixes.add(new CoachResult.Fix("Format",
                    "The resume is long: about " + words + " words.",
                    "Cut what a reader cannot use: coursework lists, old internships, every "
                            + "tool you have ever touched. Two pages is a ceiling, one page is "
                            + "the target.",
                    "medium"));
        }

        // 5. Target job: skills the job asks for that the resume does not show.
        //    Read from the SAME parse the score would use, so the coach can never
        //    disagree with "Check a job" about what the job wants.
        List<String> missing = missingKeywords(in, sections, fixKeywordsFromTarget(in));
        if (!missing.isEmpty()) {
            String title = in != null && in.targetTitle != null ? in.targetTitle : "this job";
            fixes.add(new CoachResult.Fix("Skills",
                    "This resume does not show " + joinShort(missing)
                            + ", which \"" + title + "\" asks for.",
                    "Add the ones you genuinely have, in the Skills section and in a bullet where "
                            + "you used them. " + CoachResult.KEYWORD_NOTE + ".",
                    "high"));
        }

        out.fixes = capFixes(fixes);
        out.missingKeywords = missing;
    }

    /** Required skills from the target parse, best first, capped. */
    private static List<String> fixKeywordsFromTarget(Input in) {
        if (in == null || in.target == null) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : in.target.requiredSkills) {
            if (s != null && !s.isBlank()) {
                out.add(s.trim());
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Skills the target asks for that the resume text does not mention, read
     * through the shared alias dictionary so "k8s" in the resume counts as
     * Kubernetes. This is the only place keywords come from - never from a model.
     */
    public List<String> missingKeywords(Input in, SectionDetector.SectionMap sections,
                                        List<String> required) {
        List<String> out = new ArrayList<>();
        if (required == null || required.isEmpty() || in == null) {
            return out;
        }
        AliasIndex index = aliasIndexService == null ? null : aliasIndexService.get();
        String normResume = TextNormalizer.normalize(in.resumeText);
        Set<String> shown = new java.util.HashSet<>();
        if (index != null && !index.isEmpty()) {
            for (String canonical : index.scan(in.resumeText).canonicalNames) {
                if (canonical != null) {
                    shown.add(canonical.toLowerCase(Locale.ROOT));
                }
            }
        }
        for (String skill : required) {
            if (skill == null || skill.isBlank()) {
                continue;
            }
            String plain = TextNormalizer.normalize(skill);
            boolean present = !plain.isEmpty() && containsWord(normResume, plain);
            if (!present && index != null && !index.isEmpty()) {
                // Fall back to the dictionary for both sides: the job may say
                // "Kubernetes" while the resume says "k8s".
                for (String canonical : index.scan(skill).canonicalNames) {
                    if (shown.contains(canonical.toLowerCase(Locale.ROOT))) {
                        present = true;
                        break;
                    }
                }
            }
            if (!present) {
                out.add(skill.trim());
            }
            if (out.size() >= ParsedJob.MAX_REQUIRED) {
                break;
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- strengths

    private void buildStrengths(List<String> lines, SectionDetector.SectionMap sections,
                                int words, CoachResult out) {
        List<String> strengths = new ArrayList<>();
        Set<String> found = sections.found;
        if (found.contains("summary")) {
            strengths.add("It opens with a summary, so a reader knows what you are in one "
                    + "glance.");
        }
        if (found.contains("skills") && found.contains("experience")) {
            strengths.add("It has both a Skills and an Experience section - the two a "
                    + "screening reader looks for first.");
        } else if (found.contains("skills") || found.contains("experience")) {
            strengths.add("It has a clear " + (found.contains("skills") ? "Skills" : "Experience")
                    + " section, which is where a reader starts.");
        }
        if (found.contains("projects") && !found.contains("experience")) {
            strengths.add("You lead with projects instead of leaving the page empty before your "
                    + "first job - that reads well for a student.");
        }
        long numbered = lines.stream().filter(l -> HAS_DIGIT.matcher(l).find()).count();
        if (lines.size() >= 3 && numbered * 2 >= lines.size()) {
            strengths.add("Most bullets carry a number, so your results are visible rather than "
                    + "implied.");
        }
        if (sections.hasEmail && sections.hasPhone) {
            strengths.add("A reader can reach you: both an email and a phone number are there.");
        }
        if (strengths.isEmpty()) {
            // Something true rather than something encouraging. Every resume that
            // has text has a length and at least one line.
            strengths.add(words >= MIN_WORDS
                    ? "There is enough here to work with - the fixes below are edits, not a "
                            + "rewrite."
                    : "There is something to work with here; the fixes below start from the "
                            + "first line.");
        }
        out.strengths = strengths.subList(0, Math.min(MAX_STRENGTHS, strengths.size()));
    }

    // ---------------------------------------------------------------- rewrites

    /**
     * Deterministic rewrites of the clearest offenders: a weak opener first, then
     * the longest bullets. Each rewrite only rearranges words that are already
     * there - it never adds a number or a tool, which is exactly the rule the AI
     * path is held to as well.
     */
    private void buildRewrites(List<String> lines, CoachResult out) {
        List<CoachResult.Rewrite> rewrites = new ArrayList<>();
        List<String> weakFirst = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        for (String line : lines) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (WEAK_OPENERS.stream().anyMatch(lower::startsWith)) {
                weakFirst.add(line);
            } else if (wordCount(line) > MAX_BULLET_WORDS) {
                rest.add(line);
            }
        }
        for (String line : weakFirst) {
            if (rewrites.size() >= MAX_REWRITES) {
                break;
            }
            String stripped = stripWeakOpener(line);
            if (stripped.isBlank()) {
                continue;
            }
            String improved = capitalise(stripped);
            String why = "Starting with the action instead of \"" + openerOf(line)
                    + "\" puts what you did in the first three words.";
            rewrites.add(new CoachResult.Rewrite(truncate(line, MAX_TEXT),
                    truncate(improved, MAX_TEXT), why));
        }
        for (String line : rest) {
            if (rewrites.size() >= MAX_REWRITES) {
                break;
            }
            String shortened = shorten(line);
            if (shortened.isBlank() || shortened.equals(line)) {
                continue;
            }
            rewrites.add(new CoachResult.Rewrite(truncate(line, MAX_TEXT),
                    truncate(shortened, MAX_TEXT),
                    "Shorter, so a reader skimming the page reaches the result."));
        }
        out.rewrites = rewrites;
    }

    /** The exact opener found in the line, so the reason can quote it. */
    static String openerOf(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        for (String opener : WEAK_OPENERS) {
            if (lower.startsWith(opener)) {
                return opener;
            }
        }
        return "";
    }

    /**
     * Drops the weak opener and fixes the verb that follows it.
     *
     * <p>"Responsible for building the API" becomes "Built the API", not
     * "Building the API": a resume bullet is past tense, and leaving the -ing form
     * behind is the half-fix that makes rewrites look machine-made.</p>
     */
    static String stripWeakOpener(String line) {
        String rest = line.trim();
        String lower = rest.toLowerCase(Locale.ROOT);
        String opener = null;
        for (String candidate : WEAK_OPENERS) {
            if (lower.startsWith(candidate)) {
                // Longest match wins, so "assisted with" is not read as "helped".
                if (opener == null || candidate.length() > opener.length()) {
                    opener = candidate;
                }
            }
        }
        if (opener == null) {
            return rest;
        }
        String after = rest.substring(opener.length()).trim();
        // "responsible for" and friends are often followed by a comma or colon.
        after = after.replaceFirst("^[,:\\-–—\\s]+", "").trim();
        if (after.isEmpty()) {
            return "";
        }
        // Only rewrite the verb form we can rewrite safely.
        String[] firstWord = after.split("\\s+", 2);
        String verb = firstWord[0];
        String tail = firstWord.length > 1 ? firstWord[1] : "";
        String past = toPastSimple(verb);
        String rebuilt = past == null ? after : (past + (tail.isEmpty() ? "" : " " + tail));
        return rebuilt.trim();
    }

    /**
     * The -ing form of a common resume verb to its past tense. Deliberately a
     * short table, not a conjugation engine: guessing for unknown words produces
     * "implimented", and leaving the word alone is honest.
     */
    static String toPastSimple(String word) {
        if (word == null || word.isEmpty()) {
            return null;
        }
        String w = word.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        if (!w.endsWith("ing") || w.length() < 5) {
            return null;
        }
        String stem = w.substring(0, w.length() - 3);
        return switch (stem) {
            case "build", "built" -> "Built";
            case "work", "working" -> "Worked";
            case "help" -> "Helped";
            case "lead", "leade" -> "Led";
            case "writ", "write" -> "Wrote";
            case "design" -> "Designed";
            case "develop" -> "Developed";
            case "creat", "create" -> "Created";
            case "manag" -> "Managed";
            case "improv" -> "Improved";
            case "maintain" -> "Maintained";
            case "test", "testin" -> "Tested";
            case "deploy" -> "Deployed";
            case "support" -> "Supported";
            case "implement", "implementin" -> "Implemented";
            case "collaborat" -> "Collaborated";
            case "configur" -> "Configured";
            case "document" -> "Documented";
            case "analys", "analyz" -> "Analysed";
            case "optimis", "optimiz" -> "Optimised";
            default -> null;
        };
    }

    /**
     * A first-pass shortening: keep the first clause plus the result if there is
     * one. Only used on bullets already over the length limit.
     */
    static String shorten(String line) {
        String trimmed = line.trim();
        String[] halves = trimmed.split("(?<=[.;:])\\s+", 2);
        if (halves.length < 2) {
            return trimmed;
        }
        String first = halves[0].trim();
        if (wordCount(first) < 4 || wordCount(first) > MAX_BULLET_WORDS) {
            return trimmed;
        }
        return first;
    }

    // ----------------------------------------------------------------- summary

    private void buildSummary(SectionDetector.SectionMap sections, int words,
                              ParsedJob target, CoachResult out) {
        // Say what the resume is, not what it feels like. Three sentences at most.
        StringBuilder sb = new StringBuilder();
        Set<String> found = sections.found;
        sb.append("This resume is about ").append(words).append(" words");
        if (found.contains("skills") && found.contains("experience")) {
            sb.append(" with skills, experience");
            if (found.contains("projects")) {
                sb.append(" and projects");
            }
            sb.append(" sections.");
        } else if (!found.isEmpty()) {
            sb.append(" and it names ").append(joinShort(new ArrayList<>(found)))
                    .append(" sections.");
        } else {
            sb.append(" and it does not name any section a reader would look for.");
        }
        int high = 0;
        for (CoachResult.Fix f : out.fixes) {
            if ("high".equals(f.priority)) {
                high++;
            }
        }
        if (out.fixes.isEmpty()) {
            sb.append(" Nothing in the quick checks needs fixing - the advice below is about "
                    + "sharpening, not repairing.");
        } else {
            sb.append(' ').append(out.fixes.size()).append(" thing")
                    .append(out.fixes.size() == 1 ? "" : "s")
                    .append(" came up in the quick checks");
            if (high > 0) {
                sb.append(", ").append(high).append(" of them worth fixing before you apply");
            }
            sb.append('.');
        }
        if (target != null) {
            sb.append(" This run is tuned to the job you picked, so it also lists skills that "
                    + "job asks for that the resume does not show.");
        }
        out.summary = truncate(sb.toString(), 600);
    }

    // ----------------------------------------------------------------- helpers

    /** Whitespace-normalised text. The same rule the AI validator uses. */
    static String normaliseWhitespace(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    static int wordCount(String text) {
        String n = normaliseWhitespace(text);
        return n.isEmpty() ? 0 : n.split(" ").length;
    }

    /**
     * The lines a reader would call bullets: the body of the Experience and
     * Projects sections.
     *
     * <p>Deliberately NOT every sentence in the file. A summary line like "Final
     * year student with strong Java fundamentals" carries no number and should
     * never be told off for that - it is a summary, not a bullet. When neither
     * section exists the coach falls back to marked lines anywhere, so a resume
     * with unusual headings still gets analysed instead of silently passing.</p>
     */
    static List<String> experienceBullets(String text, SectionDetector.SectionMap sections) {
        List<String> fromSections = new ArrayList<>();
        if (sections != null) {
            fromSections.addAll(bullets(sections.textOf("experience")));
            fromSections.addAll(bullets(sections.textOf("projects")));
        }
        if (!fromSections.isEmpty()) {
            return fromSections;
        }
        // No recognisable sections: only lines the author marked as bullets.
        List<String> marked = new ArrayList<>();
        if (text != null) {
            for (String raw : text.split("\\R")) {
                String line = raw == null ? "" : raw.trim();
                if (line.isEmpty() || !BULLET_PREFIX.matcher(line).find()) {
                    continue;
                }
                String bare = BULLET_PREFIX.matcher(line).replaceFirst("").trim();
                if (!bare.isEmpty()) {
                    marked.add(bare);
                }
            }
        }
        return marked;
    }

    /**
     * The lines that read as bullets. A bullet here is a line that either starts
     * with a marker or is a sentence-length line inside the body - headings,
     * contact lines and single words are ignored.
     */
    static List<String> bullets(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        for (String raw : text.split("\\R")) {
            String line = raw == null ? "" : raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            boolean marked = BULLET_PREFIX.matcher(line).find();
            String bare = BULLET_PREFIX.matcher(line).replaceFirst("").trim();
            if (bare.isEmpty()) {
                continue;
            }
            // An unmarked line counts only when it reads like a sentence; that
            // keeps "SKILLS" and "Email: priya@demo.com" out of the analysis.
            boolean sentence = wordCount(bare) >= 5 || bare.endsWith(".");
            if (!marked && !sentence) {
                continue;
            }
            if (marked || sentence) {
                out.add(bare);
            }
            if (out.size() >= 200) {
                break;
            }
        }
        return out;
    }

    /** Cap and order: high, then medium, then low; ties keep their discovery order. */
    static List<CoachResult.Fix> capFixes(List<CoachResult.Fix> in) {
        List<CoachResult.Fix> ordered = new ArrayList<>();
        for (String p : List.of("high", "medium", "low")) {
            for (CoachResult.Fix f : in) {
                if (p.equals(f.priority) && ordered.size() < MAX_FIXES) {
                    ordered.add(f);
                }
            }
        }
        return ordered;
    }

    static boolean containsWord(String haystack, String needle) {
        if (haystack == null || needle == null || needle.isEmpty()) {
            return false;
        }
        int from = 0;
        while (true) {
            int idx = haystack.indexOf(needle, from);
            if (idx < 0) {
                return false;
            }
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
            int right = idx + needle.length();
            boolean rightOk = right == haystack.length()
                    || !Character.isLetterOrDigit(haystack.charAt(right));
            if (leftOk && rightOk) {
                return true;
            }
            from = idx + Math.max(1, needle.length());
        }
    }

    static String joinShort(List<String> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        List<String> capped = new ArrayList<>();
        for (String s : items) {
            if (s == null || s.isBlank()) {
                continue;
            }
            capped.add(s.trim());
            if (capped.size() >= 5) {
                break;
            }
        }
        if (capped.isEmpty()) {
            return "";
        }
        if (capped.size() == 1) {
            return capped.get(0);
        }
        String joined = String.join(", ", capped.subList(0, capped.size() - 1))
                + " and " + capped.get(capped.size() - 1);
        if (items.size() > capped.size()) {
            joined += " (and " + (items.size() - capped.size()) + " more)";
        }
        return joined;
    }

    static String capitalise(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)).trim() + "\u2026";
    }
}
