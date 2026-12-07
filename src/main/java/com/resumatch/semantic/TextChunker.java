package com.resumatch.semantic;

import com.resumatch.ats.SectionDetector;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns resume text into the units that get embedded and quoted back at the user.
 *
 * <p>Why this is not a plain character window any more: with real Gemini
 * embeddings the 1200-character window made the resume HEADER ("Priya Sharma
 * Backend Developer Email: ... Phone: ... SUMMARY") the best-matching chunk for
 * almost every skill, so unrelated skills like "Baking" were "semantically
 * supported" by a block of contact details. Two changes fix that:</p>
 *
 * <ol>
 *   <li><b>Contact and header lines are removed</b> before chunking — emails,
 *       phone numbers, URLs, profile links, and the name line at the top.</li>
 *   <li><b>Chunks are built from bullet / line groups</b> of
 *       {@value #TARGET_MIN}\u2013{@value #TARGET_MAX} characters instead of
 *       fixed windows, preferring the substance sections (summary, experience,
 *       skills, projects) that {@link SectionDetector} finds.</li>
 * </ol>
 *
 * <p>Whatever happens, a chunk never contains an email address, a phone number
 * or a URL: {@link #stripContactInfo(String)} is applied to the final chunk text
 * as a backstop, and {@link #snippet(String)} is the only thing that reaches the
 * UI.</p>
 */
public final class TextChunker {

    /** Hard ceiling for one chunk. */
    public static final int MAX_CHARS = 700;
    /** Preferred lower bound; shorter groups are merged with the next one. */
    public static final int TARGET_MIN = 200;
    /** Preferred upper bound; we split once a group passes this. */
    public static final int TARGET_MAX = 450;
    /** Never emit a chunk below this; it is merged into its neighbour instead. */
    public static final int MIN_CHARS = 40;
    /** Most chunks we will embed for one resume (keeps quota and memory flat). */
    public static final int MAX_CHUNKS = 30;
    /** Snippets are for display only and are cut at a word boundary. */
    public static final int SNIPPET_CHARS = 140;

    /** Sections that carry skill evidence, in preference order. */
    private static final List<String> SUBSTANCE_SECTIONS =
            List.of("summary", "experience", "projects", "skills", "certifications");

    private static final Pattern EMAIL =
            Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE =
            Pattern.compile("(?:\\+?\\d[\\d\\s().\\-]{7,}\\d)");
    private static final Pattern URL =
            Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+|\\b(?:github|linkedin|gitlab|bitbucket|"
                    + "portfolio|twitter|x)\\.(?:com|io|dev|me|net|org)\\S*");
    private static final Pattern HANDLE =
            Pattern.compile("@[A-Za-z0-9_.\\-]{3,}");
    /** "Phone: ...", "Email: ...", "Mobile - ...", "Contact: ..." label prefixes. */
    private static final Pattern CONTACT_LABEL =
            Pattern.compile("(?i)^\\s*(e-?mail|phone|mobile|tel|contact|cell|address|linkedin|"
                    + "github|website|portfolio)\\s*[:\\-\u2013]\\s*.*$");

    private TextChunker() {
    }

    /** Chunks in resume order, contact-free, each between MIN_CHARS and MAX_CHARS. */
    public static List<String> chunk(String text) {
        return chunkBody(text, true);
    }

    /**
     * @param preferSubstance when true, only the summary / experience / projects
     *                        / skills / certifications sections are used if
     *                        {@link SectionDetector} finds any of them. The
     *                        calibration endpoint sets this false so a document
     *                        with no detected sections is still measured.
     */
    public static List<String> chunkBody(String text, boolean preferSubstance) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String cleaned = stripHeaderBlock(text);
        String body = preferSubstance ? substanceOnly(cleaned) : cleaned;
        if (body.isBlank()) {
            body = cleaned;
        }
        return group(cleanedLines(body));
    }

    // ------------------------------------------------------------------ header

    /**
     * Drops contact lines anywhere in the document plus the leading identity
     * block (name line(s) before the first real content).
     */
    static String stripHeaderBlock(String text) {
        String normalised = text.replace("\r\n", "\n").replace('\r', '\n')
                .replace('\u00a0', ' ');
        String[] raw = normalised.split("\n", -1);

        List<String> kept = new ArrayList<>(raw.length);
        int firstContent = -1;
        for (int i = 0; i < raw.length; i++) {
            String line = raw[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            if (isContactLine(line)) {
                firstContent = -2; // mark that we have seen noise, not content
                continue;
            }
            if (firstContent != -1) {
                kept.add(line);
                continue;
            }
            // Still in the top block: a short line with no sentence punctuation and
            // few words is a name / headline, not content.
            if (isIdentityLine(line)) {
                continue;
            }
            firstContent = i;
            kept.add(line);
        }
        return String.join("\n", kept);
    }

    private static boolean isContactLine(String line) {
        if (EMAIL.matcher(line).find() || PHONE.matcher(line).find()
                || URL.matcher(line).find() || HANDLE.matcher(line).find()) {
            return true;
        }
        return CONTACT_LABEL.matcher(line).matches();
    }

    /** Short, punctuation-free, word-poor lines at the very top are names/titles. */
    private static boolean isIdentityLine(String line) {
        if (line.length() > 60) {
            return false;
        }
        int words = line.split("\\s+").length;
        boolean sentenceish = line.matches(".*[.!?;:].*");
        return !sentenceish && words <= 6;
    }

    /** Re-run the contact filter on arbitrary text (backstop for snippets). */
    static String stripContactInfo(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n", -1)) {
            if (!isContactLine(line.trim())) {
                out.append(line).append('\n');
            }
        }
        return EMAIL.matcher(PHONE.matcher(URL.matcher(out.toString()).replaceAll(" ")).replaceAll(" "))
                .replaceAll(" ")
                .replaceAll("[ \\t]{2,}", " ")
                .trim();
    }

    // --------------------------------------------------------------- sections

    private static String substanceOnly(String text) {
        SectionDetector.SectionMap map = SectionDetector.detect(text);
        StringBuilder sb = new StringBuilder();
        for (String key : SUBSTANCE_SECTIONS) {
            String section = map.textOf(key);
            if (section != null && !section.isBlank()) {
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                if ("skills".equals(key)) {
                    // Keep the "Skills" label out of the chunk text: it tells the
                    // embedding nothing and otherwise becomes the whole chunk.
                    String content = section.replaceAll("(?i)^\\s*skills?\\s*[:\\-]?\\s*", "")
                            .replaceAll("^[,\\s]+", "");
                    sb.append(content);
                } else {
                    sb.append(section);
                }
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- grouping

    /**
     * Joins consecutive lines into groups in the {@link #TARGET_MIN}..{@link
     * #TARGET_MAX} range, splitting only on line boundaries so a chunk is always
     * a whole bullet or a whole sentence.
     */
    private static List<String> group(List<String> lines) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            boolean wouldOverflow = current.length() > 0
                    && current.length() + 1 + line.length() > TARGET_MAX;
            if (wouldOverflow) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            if (current.length() > 0) {
                current.append('\n');
            }
            current.append(line);
            if (current.length() >= TARGET_MIN) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }

        // Merge a tiny tail into its neighbour; split anything over the ceiling.
        List<String> fixed = new ArrayList<>();
        for (String c : chunks) {
            if (c.length() < MIN_CHARS && !fixed.isEmpty()) {
                String merged = fixed.get(fixed.size() - 1) + " " + c;
                if (merged.length() <= MAX_CHARS) {
                    fixed.set(fixed.size() - 1, merged);
                    continue;
                }
            }
            fixed.addAll(splitOverlong(c));
        }
        List<String> out = new ArrayList<>();
        for (String c : fixed) {
            String trimmed = c.trim();
            if (trimmed.length() >= MIN_CHARS || out.isEmpty()) {
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            } else {
                out.set(out.size() - 1, out.get(out.size() - 1) + " " + trimmed);
            }
            if (out.size() >= MAX_CHUNKS) {
                break;
            }
        }
        return out.size() > MAX_CHUNKS ? out.subList(0, MAX_CHUNKS) : out;
    }

    /** Breaks a monster line (a pasted paragraph) on sentence-ish boundaries. */
    private static List<String> splitOverlong(String chunk) {
        if (chunk.length() <= MAX_CHARS) {
            return List.of(chunk);
        }
        List<String> out = new ArrayList<>();
        String rest = chunk;
        while (rest.length() > MAX_CHARS) {
            int cut = lastBoundary(rest, MAX_CHARS);
            out.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty()) {
            out.add(rest);
        }
        return out;
    }

    /**
     * Cut point for an over-long line. Two passes: prefer a sentence / bullet
     * end, and only fall back to a word boundary (never mid-word) when the
     * window has no sentence end in it.
     */
    private static int lastBoundary(String s, int limit) {
        int from = Math.min(limit, s.length()) - 1;
        int low = Math.max(0, limit / 2);
        for (int i = from; i > low; i--) {
            char c = s.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == ';' || c == '\n' || c == '\u2022') {
                return i + 1;
            }
        }
        for (int i = from; i > low; i--) {
            if (s.charAt(i) == ' ') {
                return i + 1; // word boundary: never cut a word in half
            }
        }
        return Math.min(limit, s.length());
    }

    private static List<String> cleanedLines(String text) {
        List<String> lines = new ArrayList<>();
        for (String raw : text.split("\n", -1)) {
            String line = raw.replace('\t', ' ').replaceAll(" {2,}", " ").trim();
            if (line.isEmpty() || isContactLine(line)) {
                continue;
            }
            lines.add(line);
        }
        return lines;
    }

    // ---------------------------------------------------------------- snippets

    /**
     * Display text for one match: at most {@value #SNIPPET_CHARS} characters,
     * cut at a word boundary, contact details removed, ellipsis when truncated.
     * This is the only chunk text that reaches the API/UI.
     */
    public static String snippet(String chunk) {
        return snippet(chunk, SNIPPET_CHARS);
    }

    /** Same rules at a caller-chosen length (the verifier uses 450 for excerpts). */
    public static String snippet(String chunk, int maxChars) {
        if (chunk == null) {
            return "";
        }
        int limit = Math.max(1, maxChars);
        String clean = stripContactInfo(chunk).replaceAll("\\s+", " ").trim();
        if (clean.length() <= limit) {
            return clean;
        }
        String cut = clean.substring(0, limit);
        int space = cut.lastIndexOf(' ');
        if (space > limit / 2) {
            cut = cut.substring(0, space);
        }
        return cut.replaceAll("[,;:\\-]$", "").trim() + "\u2026";
    }

    /** True when the text still carries an email, phone, URL or handle. */
    public static boolean containsContactInfo(String text) {
        return text != null
                && (EMAIL.matcher(text).find() || PHONE.matcher(text).find()
                || URL.matcher(text).find() || HANDLE.matcher(text).find());
    }

    /** Distinct chunks, first occurrence wins. Used to de-duplicate batch texts. */
    public static List<String> distinct(List<String> chunks) {
        return new ArrayList<>(new LinkedHashSet<>(chunks));
    }

    /** Section keys {@link SectionDetector} found, for diagnostics and tests. */
    public static Set<String> detectedSections(String text) {
        return SectionDetector.detect(stripHeaderBlock(text)).found;
    }
}
