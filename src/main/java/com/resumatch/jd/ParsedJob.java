package com.resumatch.jd;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Things a job description told us, in the smallest shape we need to score it.
 *
 * <p>Every field here came out of text the user pasted, so none of it is
 * trusted: the caller re-checks the skill lists and clamps the numbers before
 * anything reaches the scoring engine. {@code parseMethod} says which parser
 * produced this - {@code "ai"} or {@code "rules"} - so the page can be honest
 * about it, and {@code warnings} collects anything the parsers had to drop.</p>
 */
public class ParsedJob {

    public String title;
    public String company;
    public List<String> requiredSkills = new ArrayList<>();
    public List<String> bonusSkills = new ArrayList<>();
    public Integer minYearsExperience;
    public String educationLevel;
    /** {@code "ai"} or {@code "rules"}. */
    public String parseMethod = "rules";
    public List<String> warnings = new ArrayList<>();

    /** Skills listed as required, with duplicates and near-duplicates removed. */
    public List<String> required() {
        return requiredSkills;
    }

    public List<String> bonus() {
        return bonusSkills;
    }

    // ---------------------------------------------------------------- limits

    /** Most required skills one job description may contribute. */
    public static final int MAX_REQUIRED = 25;
    /** Most bonus skills one job description may contribute. */
    public static final int MAX_BONUS = 15;
    /** Least and most plausible required-experience values. Anything else is dropped. */
    public static final int MIN_YEARS = 0;
    public static final int MAX_YEARS = 30;

    /** Placeholder title when the seeker pasted a JD with no title anywhere. */
    public static final String UNTITLED = "Untitled job";
    /** Longest title we take from the description itself. */
    public static final int TITLE_FROM_TEXT_MAX = 60;

    /**
     * Clamps both lists and the years value to what the scoring layer can trust.
     * Returns the same instance so it can be chained; the caller keeps the object
     * either way.
     */
    public ParsedJob sanitise() {
        requiredSkills = cap(requiredSkills, MAX_REQUIRED);
        bonusSkills = cap(bonusSkills, MAX_BONUS);
        // A skill can only be in one list. Required wins, because it is the one
        // that moves the score.
        Set<String> reqKeys = new LinkedHashSet<>();
        for (String s : requiredSkills) {
            reqKeys.add(key(s));
        }
        List<String> bonusOut = new ArrayList<>();
        for (String s : bonusSkills) {
            if (!reqKeys.contains(key(s))) {
                bonusOut.add(s);
            }
        }
        bonusSkills = bonusOut;
        if (minYearsExperience != null
                && (minYearsExperience < MIN_YEARS || minYearsExperience > MAX_YEARS)) {
            warnings.add("Ignored an implausible experience value (" + minYearsExperience + " years).");
            minYearsExperience = null;
        }
        if (title != null && title.isBlank()) {
            title = null;
        }
        return this;
    }

    private static List<String> cap(List<String> in, int max) {
        if (in == null) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>(max);
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : in) {
            if (raw == null) {
                continue;
            }
            String s = raw.trim();
            if (s.isEmpty()) {
                continue;
            }
            String k = key(s);
            if (seen.add(k)) {
                out.add(s);
                if (out.size() >= max) {
                    break;
                }
            }
        }
        return out;
    }

    static String key(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    /** Copy, so a caller can override the lists without touching the parsed result. */
    public ParsedJob copy() {
        ParsedJob p = new ParsedJob();
        p.title = title;
        p.company = company;
        p.requiredSkills = new ArrayList<>(requiredSkills);
        p.bonusSkills = new ArrayList<>(bonusSkills);
        p.minYearsExperience = minYearsExperience;
        p.educationLevel = educationLevel;
        p.parseMethod = parseMethod;
        p.warnings = new ArrayList<>(warnings);
        return p;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("title", title);
        m.put("company", company);
        m.put("requiredSkills", requiredSkills);
        m.put("bonusSkills", bonusSkills);
        m.put("minYears", minYearsExperience);
        m.put("education", educationLevel);
        m.put("parseMethod", parseMethod);
        m.put("warnings", warnings);
        return m;
    }

    /** Sorts a skill list the way the page shows it: as written in the JD. */
    static List<String> stableSort(List<String> in) {
        List<String> out = new ArrayList<>(in);
        out.sort(Comparator.comparingInt(String::length));
        return out;
    }

    @Override
    public String toString() {
        return "ParsedJob{title='" + title + "', required=" + requiredSkills
                + ", bonus=" + bonusSkills + ", years=" + minYearsExperience
                + ", method=" + parseMethod + "}";
    }
}
