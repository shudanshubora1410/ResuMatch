package com.resumatch.ats;

import java.util.*;

/**
 * In-memory alias index built once at startup from skills + skill_aliases tables.
 * Each alias maps to a canonical skill id and a normalized name.
 */
public class AliasIndex {
    private final Map<String, Long> aliasToSkillId = new HashMap<>();
    private final Map<Long, String> skillIdToName = new HashMap<>();
    private final Map<Long, Set<String>> skillIdToAliases = new HashMap<>();
    private final Map<String, Long> canonicalToSkillId = new HashMap<>();
    private final List<String> sortedAliases = new ArrayList<>();

    public void load(List<AliasRow> rows) {
        aliasToSkillId.clear();
        skillIdToName.clear();
        skillIdToAliases.clear();
        canonicalToSkillId.clear();
        for (AliasRow r : rows) {
            aliasToSkillId.put(r.normalizedAlias, r.skillId);
            skillIdToName.putIfAbsent(r.skillId, r.canonicalName);
            canonicalToSkillId.putIfAbsent(r.canonicalName, r.skillId);
            skillIdToAliases.computeIfAbsent(r.skillId, k -> new HashSet<>()).add(r.normalizedAlias);
        }
        sortedAliases.clear();
        sortedAliases.addAll(aliasToSkillId.keySet());
        // longest first so multi-word skills are matched greedily
        sortedAliases.sort((a, b) -> Integer.compare(b.length(), a.length()));
    }

    public boolean isEmpty() { return aliasToSkillId.isEmpty(); }

    public List<String> sortedAliases() { return sortedAliases; }

    /** Returns the set of distinct canonical names in the dictionary. */
    public Set<String> canonicalNames() { return new HashSet<>(skillIdToName.values()); }

    public Set<String> skillIdToAliases(long id) {
        return skillIdToAliases.getOrDefault(id, Set.of());
    }

    public String canonicalName(long id) {
        return skillIdToName.getOrDefault(id, "");
    }

    /**
     * Scan resume text and return the set of skill ids that are mentioned.
     * Greedy longest-match scan so "spring boot" is preferred over "spring".
     */
    public SkillScan scan(String text) {
        String norm = TextNormalizer.normalize(text);
        SkillScan scan = new SkillScan();
        // Mask out matched spans to prevent overlapping. We process aliases in
        // length-descending order, so a longer alias (e.g. "spring boot") claims
        // its characters first and a shorter alias (e.g. "java") can no longer
        // match inside that span. The mask alone handles the overlap problem.
        //
        // Do NOT reintroduce a monotonic cursor here. A previous version kept a
        // cursor that only moved forward, which meant a long alias matching late
        // in the text (e.g. "spring data jpa" in a trailing skills list) caused
        // every shorter alias appearing EARLIER in the resume to be skipped.
        // Resumes scored far too low on skills for that reason. The mask already
        // gives us the overlap protection the cursor was meant to provide.
        char[] mask = norm.toCharArray();
        for (String alias : sortedAliases) {
            // Scan the whole text for this alias; skip only spans that a
            // previous (longer) alias has already claimed.
            int from = 0;
            while (true) {
                int idx = norm.indexOf(alias, from);
                if (idx < 0) break;
                // the character at idx has been masked by a previous longer match
                if (mask[idx] == ' ') {
                    from = idx + 1;
                    continue;
                }
                // require whole-word-ish boundaries (space or boundary)
                boolean leftOk = idx == 0 || mask[idx - 1] == ' ';
                boolean rightOk = (idx + alias.length() == mask.length) || mask[idx + alias.length()] == ' ';
                if (leftOk && rightOk) {
                    for (int k = idx; k < idx + alias.length(); k++) {
                        if (mask[k] != ' ') mask[k] = ' ';
                    }
                    Long skillId = aliasToSkillId.get(alias);
                    if (skillId != null) {
                        scan.skillIds.add(skillId);
                        scan.canonicalNames.add(skillIdToName.get(skillId));
                    }
                }
                from = idx + Math.max(1, alias.length());
            }
        }
        return scan;
    }

    /** Same logic as scan but applied to a synthetic set of hypothetical skills. */
    public SkillScan scanHypothetical(List<String> hypothetical) {
        SkillScan scan = new SkillScan();
        if (hypothetical == null) return scan;
        for (String s : hypothetical) {
            String key = TextNormalizer.skillKey(s);
            Long skillId = aliasToSkillId.get(key);
            if (skillId != null) {
                scan.skillIds.add(skillId);
                scan.canonicalNames.add(skillIdToName.get(skillId));
            } else {
                // accept as raw token if unknown
                scan.canonicalNames.add(s.trim());
            }
        }
        return scan;
    }

    /**
     * Position of the FIRST mention of any alias of {@code canonicalName} in
     * {@code text}, or -1 when it is not there. Used by the job-description
     * parser, which needs to know WHERE a skill was mentioned so it can read the
     * cue words around it. Keeps the alias list private: callers get a position
     * back, not the dictionary.
     */
    /**
     * Position of the FIRST mention of any alias of {@code canonicalName} in
     * {@code text}, or -1 when it is not there.
     *
     * <p>The caller is responsible for passing text that is already lowercased
     * and normalised the way aliases are stored. Re-normalising here would be
     * convenient but wrong: {@link TextNormalizer#normalize} collapses runs of
     * whitespace, so every offset it reports would drift against the caller's
     * own copy of the string. That drift is what made the job-description
     * parser read cue words from the wrong sentence.</p>
     */
    public int firstMentionIndex(String text, String canonicalName) {
        if (text == null || text.isBlank() || canonicalName == null) return -1;
        Long id = canonicalToSkillId.get(canonicalName);
        if (id == null) return -1;
        int best = -1;
        for (String alias : skillIdToAliases.getOrDefault(id, Set.of())) {
            int at = indexOfWord(text, alias);
            if (at >= 0 && (best < 0 || at < best)) best = at;
        }
        return best;
    }

    /**
     * Index of {@code alias} in {@code text} where both ends sit on a word
     * boundary.
     *
     * <p>A boundary is any character that is not a letter or digit, not just a
     * space. "Java." and "Java," are how skills are actually written in prose; an
     * earlier version demanded a space and therefore missed every skill followed
     * by punctuation, which in a real job description is most of them.</p>
     */
    private static int indexOfWord(String text, String alias) {
        int from = 0;
        while (true) {
            int idx = text.indexOf(alias, from);
            if (idx < 0) return -1;
            boolean leftOk = idx == 0 || !isWordChar(text.charAt(idx - 1));
            int right = idx + alias.length();
            boolean rightOk = right == text.length() || !isWordChar(text.charAt(right));
            if (leftOk && rightOk) {
                return idx;
            }
            from = idx + Math.max(1, alias.length());
        }
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c);
    }

    /**
     * Every place {@code canonicalName} or one of its aliases appears in
     * {@code text}, in order. Used by the job-description parser, which has to
     * see a second mention of the same skill: a skill can be listed under "nice
     * to have" and again under "requirements", and the stricter reading wins.
     */
    public List<Integer> allMentionIndices(String text, String canonicalName) {
        Long id = canonicalToSkillId.get(canonicalName);
        if (id == null) {
            return List.of();
        }
        List<Integer> out = new ArrayList<>();
        for (String alias : skillIdToAliases.getOrDefault(id, Set.of())) {
            if (alias.isEmpty()) continue;
            int from = 0;
            while (true) {
                int idx = indexOfWord(text, alias, from);
                if (idx < 0) break;
                out.add(idx);
                from = idx + Math.max(1, alias.length());
            }
        }
        Collections.sort(out);
        return out;
    }

    /** indexOfWord, starting the search at {@code from}. */
    private static int indexOfWord(String text, String alias, int from) {
        while (true) {
            int idx = text.indexOf(alias, from);
            if (idx < 0) return -1;
            boolean leftOk = idx == 0 || !isWordChar(text.charAt(idx - 1));
            int right = idx + alias.length();
            boolean rightOk = right == text.length() || !isWordChar(text.charAt(right));
            if (leftOk && rightOk) return idx;
            from = idx + Math.max(1, alias.length());
        }
    }

    public static class SkillScan {
        public final Set<Long> skillIds = new HashSet<>();
        public final Set<String> canonicalNames = new HashSet<>();
        public int size() { return skillIds.size(); }
    }

    public static class AliasRow {
        public final long skillId;
        public final String canonicalName;
        public final String normalizedAlias;
        public AliasRow(Long skillId, String canonicalName, String normalizedAlias) {
            this.skillId = skillId == null ? 0L : skillId;
            this.canonicalName = canonicalName;
            this.normalizedAlias = normalizedAlias;
        }
    }
}
