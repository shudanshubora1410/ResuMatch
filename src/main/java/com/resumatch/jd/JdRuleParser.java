package com.resumatch.jd;

import com.resumatch.ats.AliasIndex;
import com.resumatch.ats.TextNormalizer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a pasted job description into skills, experience and education using
 * nothing but the project's existing skill dictionary and a few patterns.
 *
 * <p>This parser is the floor, not the ceiling: it is what runs when there is no
 * AI key, when the AI reply is unusable, and when a caller explicitly asks for
 * rules only. It therefore has to be boring and predictable - it only ever
 * reports a skill whose text it actually found in the JD, using the same
 * alias map the ATS and the semantic layer use.</p>
 */
@Component
public class JdRuleParser {

    private final com.resumatch.skills.AliasIndexService aliasIndexService;

    public JdRuleParser(com.resumatch.skills.AliasIndexService aliasIndexService) {
        this.aliasIndexService = aliasIndexService;
    }

    // ------------------------------------------------------------- cue words

    /**
     * Words that mark the text after them as required. Kept lowercase and
     * matched on normalised text, so punctuation around them does not matter.
     */
    private static final List<String> REQUIRED_CUES = List.of(
            "must have", "must-have", "required", "requires", "requirements", "mandatory",
            "you will need", "proficien", "strong knowledge", "strong experience",
            "expertise in", "expert in", "hands-on experience with",
            "minimum qualifications", "essential", "is required", "are required");

    /**
     * Words that mark the text after them as a nice-to-have. Checked BEFORE the
     * required cues for a given skill, because "nice to have" is a narrower and
     * more specific signal than "requirements" (and both appear in the same JD).
     */
    private static final List<String> BONUS_CUES = List.of(
            "nice to have", "nice-to-have", "good to have", "preferred", "bonus",
            "plus", "familiarity with", "an advantage", "advantageous",
            "it is a plus", "desirable");

    // ---------------------------------------------------------------- section

    /**
     * A heading is a set phrase that starts a section. We do not try to match it
     * with one giant regex: the patterns below just find the phrase anywhere, and
     * {@link #sectionAt} decides which one is nearest. That keeps the tricky part
     * (position arithmetic) in readable Java instead of in a lookbehind.
     */
    private static final Pattern REQUIRED_HEADING = Pattern.compile(
            "(?i)\\b(requirements?|required skills?|must[- ]haves?"
                    + "|minimum qualifications|what you.?ll need|what we.?re looking for"
                    + "|qualifications)\\b");

    private static final Pattern BONUS_HEADING = Pattern.compile(
            "(?i)\\b(nice[- ]to[- ]haves?|good[- ]to[- ]haves?|preferred skills?"
                    + "|bonus points?|advantages?)\\b");

    private static final Pattern OTHER_HEADING = Pattern.compile(
            "(?i)\\b(responsibilities|what you.?ll do|the role|benefits|perks|we offer"
                    + "|how to apply|apply now|salary)\\b");

    /** Text between a skill and one of these characters is not part of its cue window. */
    private static final Pattern SENTENCE_BREAK = Pattern.compile("[.\\n;|•]");

    // ------------------------------------------------------------- experience

    /** "3+ years", "2-4 years", "minimum 5 years", "at least 4 yrs". */
    private static final Pattern YEARS_RANGE = Pattern.compile(
            "(?i)(\\d{1,2})\\s*(?:-|–|to)\\s*(\\d{1,2})\\s*\\+?\\s*(?:years?|yrs?)");
    /**
     * "3+ years", "minimum 5 years", "at least 4 yrs".
     *
     * <p>Deliberately does NOT require the word "experience" to follow: "a
     * minimum of 5 years building production systems" is a normal sentence, and
     * an earlier version that demanded "years of experience" missed it. The
     * optional qualifier before the number is what keeps this from firing on
     * "5 years ago we were founded".</p>
     */
    private static final Pattern YEARS_PLUS = Pattern.compile(
            "(?i)(?:minimum(?: of)?|at least|min\\.?)\\s*(\\d{1,2})\\s*\\+?\\s*(?:years?|yrs?)"
                    + "|(\\d{1,2})\\s*\\+\\s*(?:years?|yrs?)"
                    + "|(\\d{1,2})\\s*(?:years?|yrs?)\\s+(?:of\\s+)?(?:relevant|professional|hands-on|industry|work|building|developing)"
                    + "|(\\d{1,2})\\s*(?:years?|yrs?)\\s+(?:of\\s+)?experience");
    /** "fresher", "entry level", "intern", "0-1 year". */
    private static final Pattern ENTRY_LEVEL = Pattern.compile(
            "(?i)\\b(fresher|fresh graduate|entry[- ]level|intern(?:ship)?|graduate trainee"
                    + "|no experience required|0\\s*(?:-|–|to)\\s*1\\s*years?)\\b");

    // -------------------------------------------------------------- education

    private static final Pattern MASTER = Pattern.compile(
            "(?i)\\b(m\\.?tech|m\\.?e\\b|m\\.?sc|master'?s?|post[- ]?graduate|mba|ph\\.?d|doctorate)\\b");
    private static final Pattern BACHELOR = Pattern.compile(
            "(?i)\\b(b\\.?tech|b\\.?e\\b|b\\.?sc|bachelor'?s?|under[- ]?graduate|degree"
                    + "|b\\.?c\\.?a|b\\.?com|b\\.?a\\b)\\b");

    // ------------------------------------------------------------------ parse

    /**
     * Parses {@code jdText}. Never throws on strange input: an empty or garbage
     * JD comes back with empty lists and a warning, not an exception.
     */
    public ParsedJob parse(String jdText, String title, String company) {
        ParsedJob out = new ParsedJob();
        out.title = blankToNull(title);
        out.company = blankToNull(company);
        out.parseMethod = "rules";
        String text = jdText == null ? "" : jdText;
        if (text.isBlank()) {
            out.warnings.add("The job description was empty, so no skills could be read.");
            return out;
        }

        // Two views of the same text, on purpose:
        //   scanText - normalised the way the ATS normalises, used only to ask
        //              the dictionary "which skills appear here".
        //   lowText  - a plain lowercase copy with its newlines and hyphens
        //              intact, used for cue words and section headings.
        // TextNormalizer.normalize() turns punctuation into spaces, which both
        // flattens "2-4 years" into "2 4 years" and deletes the line breaks that
        // headings are anchored to. Perfect for matching skills, useless for
        // reading structure.
        String scanText = TextNormalizer.normalize(text);
        // Position-preserving lowercase: every punctuation mark becomes a space,
        // one character for one character, so offsets stay comparable with the
        // original string. TextNormalizer.normalize() cannot be used here because
        // it collapses runs (":"->" " plus a whitespace squeeze), which shifts
        // every position after the first colon.
        String lowText = positionSafe(text);
        List<Mention> mentions = findSkills(scanText, lowText);

        Map<String, Boolean> required = new LinkedHashMap<>();
        // A skill mentioned twice, once as required and once as a bonus, is
        // required - the stricter reading is the safer one for the seeker, who
        // would otherwise think they had cleared a bar they had not. So a single
        // required mention wins over any number of bonus mentions.
        for (Mention m : mentions) {
            // Order of evidence, strongest first:
            //   1. an explicit cue word touching this mention ("... is required")
            //   2. the section heading above it
            //   3. required, because that is the safer default
            // Checking bonus and required cues symmetrically matters: an earlier
            // version only looked for a bonus cue when there was no required
            // heading, so "Docker is nice to have. Java is required." made the
            // required heading at position 0 win over Java's own cue.
            boolean isBonus;
            // A mention that sits under a required heading is required no matter
            // what a cue from the previous sentence says. This is what makes
            // "Nice to have: Docker.\nRequirements: Docker and Java." classify the
            // second Docker by its own heading instead of borrowing the first one's.
            if (isInRequiredSection(lowText, m.start)) {
                required.put(m.skill, true);
                continue;
            }
            boolean bonusCue = hasBonusCue(lowText, m);
            boolean requiredCue = hasCue(lowText, m, REQUIRED_CUES);
            if (bonusCue && !requiredCue) {
                isBonus = true;
            } else if (requiredCue && !bonusCue) {
                isBonus = false;
            } else if (bonusCue) {
                // Both cues nearby: the closer one wins.
                isBonus = isInBonusSection(lowText, m.start)
                        || (!isInRequiredSection(lowText, m.start)
                            && closerCueIsBonus(lowText, m));
            } else {
                isBonus = isInBonusSection(lowText, m.start);
            }
            boolean prev = required.getOrDefault(m.skill, false);
            required.put(m.skill, prev || !isBonus);
        }

        for (Map.Entry<String, Boolean> e : required.entrySet()) {
            if (e.getValue()) {
                out.requiredSkills.add(e.getKey());
            } else {
                out.bonusSkills.add(e.getKey());
            }
        }

        out.minYearsExperience = parseYears(lowText);
        out.educationLevel = parseEducation(lowText);

        if (out.requiredSkills.isEmpty() && out.bonusSkills.isEmpty()) {
            out.warnings.add("No known skills were found in this text.");
        }
        return out.sanitise();
    }

    // -------------------------------------------------------------- skill scan

    private record Mention(String skill, int start, int end) {
    }

    /**
     * Finds every dictionary skill mentioned in the text. Uses the shared
     * {@link AliasIndex} so "JS" resolves to JavaScript here exactly as it does
     * in the ATS and the semantic matcher - there is one dictionary in this
     * project, not two.
     *
     * <p>Positions are reported against {@code lowText}, the structure-preserving
     * copy, because they are only used to find cue words near them.</p>
     */
    private List<Mention> findSkills(String scanText, String lowText) {
        AliasIndex index = aliasIndexService.get();
        List<Mention> found = new ArrayList<>();
        if (index == null || index.isEmpty()) {
            return found;
        }
        // The index's own greedy scan decides WHICH skills appear, so this parser
        // never keeps a second copy of the alias list.
        AliasIndex.SkillScan scan = index.scan(scanText);
        if (scan.canonicalNames.isEmpty()) {
            return found;
        }
        // Every mention, not just the first: a skill can appear under "nice to
        // have" and again under "requirements", and the stricter reading wins.
        for (String canonical : scan.canonicalNames) {
            for (int at : index.allMentionIndices(lowText, canonical)) {
                int end = at + canonical.length();
                // The text may spell it with a synonym ("JS"), which is shorter
                // than the canonical name. Clamp so the window stays inside the
                // string instead of throwing.
                if (end > lowText.length()) {
                    end = lowText.length();
                }
                found.add(new Mention(canonical, at, end));
            }
        }
        // Order of appearance, so the JD's own ordering survives.
        found.sort(Comparator.comparingInt(Mention::start));
        return found;
    }

    // ---------------------------------------------------------------- cue math

    /** How far back and forward from a skill a cue word still counts. */
    static final int CUE_WINDOW = 90;

    private boolean hasBonusCue(String norm, Mention m) {
        return hasCue(norm, m, BONUS_CUES);
    }

    /** When both a bonus and a required cue are in range, whichever is nearer wins. */
    private boolean closerCueIsBonus(String norm, Mention m) {
        String window = windowAround(norm, m);
        int bestBonus = nearestCueDistance(window, m, BONUS_CUES);
        int bestReq = nearestCueDistance(window, m, REQUIRED_CUES);
        return bestBonus >= 0 && (bestReq < 0 || bestBonus <= bestReq);
    }

    private static int nearestCueDistance(String window, Mention m, List<String> cues) {
        // windowAround() starts at the sentence start, so re-anchor on the skill.
        int skillAt = window.indexOf(m.skill);
        int best = -1;
        for (String cue : cues) {
            int at = window.indexOf(cue);
            while (at >= 0) {
                int d = skillAt >= 0 ? Math.abs(at - skillAt) : at;
                if (best < 0 || d < best) best = d;
                at = window.indexOf(cue, at + 1);
            }
        }
        return best;
    }

    private boolean hasCue(String norm, Mention m, List<String> cues) {
        String window = windowAround(norm, m);
        for (String cue : cues) {
            if (window.contains(cue)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The slice of text a cue word can live in: the sentence the skill sits in,
     * capped at {@link #CUE_WINDOW} characters either side. Capping stops a
     * "nice to have" heading at the top of a long list from marking every skill
     * below it as a bonus.
     *
     * <p>All offsets here are slice-relative. Mixing absolute and relative
     * offsets was a real bug: the left cut landed past the right cut and the
     * whole window was discarded, which silently made every skill "required".</p>
     */
    private static String windowAround(String norm, Mention m) {
        int from = Math.max(0, m.start - CUE_WINDOW);
        int to = Math.min(norm.length(), m.end + CUE_WINDOW);
        String slice = norm.substring(from, to);
        int relStart = m.start - from;
        int relEnd = Math.max(relStart, m.end - from);

        // Start: just after the last sentence break before the skill.
        int cutStart = 0;
        Matcher left = SENTENCE_BREAK.matcher(slice);
        while (left.find()) {
            if (left.end() <= relStart) {
                cutStart = left.end();
            } else {
                break;
            }
        }
        // End: just before the first sentence break after the skill.
        int cutEnd = slice.length();
        Matcher right = SENTENCE_BREAK.matcher(slice);
        right.region(relEnd, slice.length());
        if (right.find()) {
            cutEnd = right.start();
        }
        if (cutEnd <= cutStart) {
            return slice;
        }
        return slice.substring(cutStart, cutEnd);
    }

    // ----------------------------------------------------------------- sections

    /** What kind of section a position sits in, decided by the nearest heading above it. */
    static final int SECTION_NONE = 0;
    static final int SECTION_REQUIRED = 1;
    static final int SECTION_BONUS = 2;
    static final int SECTION_OTHER = 3;

    /**
     * The section a position is in, taken from the single NEAREST heading above
     * it, whatever kind that heading is.
     *
     * <p>Asking "is there a required heading above this?" and "is there a bonus
     * heading above this?" separately is wrong: in "Requirements ... Nice to
     * have: Docker" both are true, and the answer depends on which one is closer.
     * One nearest-heading lookup settles it.</p>
     *
     * <p>Headings are line-anchored, so "preferred" inside a sentence cannot flip
     * a whole section - but a heading that shares a line with prose still counts,
     * which is how job adverts are actually written.</p>
     */
    static int sectionAt(String norm, int at) {
        int bestPos = -1;
        int bestKind = SECTION_NONE;
        for (int kind = SECTION_REQUIRED; kind <= SECTION_OTHER; kind++) {
            Pattern p = switch (kind) {
                case SECTION_REQUIRED -> REQUIRED_HEADING;
                case SECTION_BONUS -> BONUS_HEADING;
                default -> OTHER_HEADING;
            };
            Matcher m = p.matcher(norm);
            while (m.find()) {
                if (m.start() > at) {
                    break;
                }
                // ">=" so that when two headings start at the same offset the
                // later (more specific) kind wins.
                if (m.start() >= bestPos) {
                    bestPos = m.start();
                    bestKind = kind;
                }
            }
        }
        return bestKind;
    }

    static boolean isInBonusSection(String norm, int at) {
        return sectionAt(norm, at) == SECTION_BONUS;
    }

    static boolean isInRequiredSection(String norm, int at) {
        return sectionAt(norm, at) == SECTION_REQUIRED;
    }

    // ------------------------------------------------------------- experience

    /** Smallest stated minimum in years, or null when the JD does not say. */
    static Integer parseYears(String lowText) {
        if (ENTRY_LEVEL.matcher(lowText).find()) {
            return 0;
        }
        Integer best = null;
        // "2-4 years" means the lower bound is the bar. Blank the matched spans
        // before the generic pass below, or the "4 years" inside "2-4 years"
        // would be reported as a separate, HIGHER minimum and the range's own
        // lower bound would lose.
        StringBuilder stripped = new StringBuilder(lowText);
        Matcher range = YEARS_RANGE.matcher(lowText);
        while (range.find()) {
            int low = Integer.parseInt(range.group(1));
            best = best == null ? low : Math.min(best, low);
            for (int i = range.start(); i < range.end(); i++) {
                stripped.setCharAt(i, ' ');
            }
        }
        Matcher plus = YEARS_PLUS.matcher(stripped.toString());
        while (plus.find()) {
            // Several alternatives, each with its own capture group; take the
            // first one that actually matched.
            for (int g = 1; g <= plus.groupCount(); g++) {
                String v = plus.group(g);
                if (v != null) {
                    int n = Integer.parseInt(v);
                    best = best == null ? n : Math.min(best, n);
                    break;
                }
            }
        }
        return best;
    }

    // -------------------------------------------------------------- education

    static String parseEducation(String lowText) {
        if (MASTER.matcher(lowText).find()) {
            return "master";
        }
        if (BACHELOR.matcher(lowText).find()) {
            return "bachelor";
        }
        return null;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /**
     * Lowercase, with every non-alphanumeric character (except a few that live
     * inside skill names) replaced by a single space - length and offsets
     * preserved. Safe to index into with positions taken from this same string.
     */
    static String positionSafe(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char lower = Character.toLowerCase(c);
            // '-' is kept so "2-4 years" still reads as a range. indexOfWord
            // treats it as a boundary, so skills are not affected.
            boolean keep = Character.isLetterOrDigit(lower) || lower == '+' || lower == '#'
                    || lower == '.' || lower == '/' || lower == '-' || lower == '\n' || lower == ' ';
            sb.append(keep ? lower : ' ');
        }
        return sb.toString();
    }
}
