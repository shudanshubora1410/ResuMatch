package com.resumatch.semantic;

import com.resumatch.ai.AiService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Meaning-based matching on top of the unchanged rule engine.
 *
 * <p>Two signals are combined:</p>
 * <ol>
 *   <li><b>Document similarity</b> — resume chunk vectors vs the job text,
 *       cosine of the means, calibrated into 0-100 with FLOOR / CEIL.</li>
 *   <li><b>Skill coverage</b> — weighted exact + semantically-rescued skills
 *       over ALL must-have and nice-to-have skills.</li>
 * </ol>
 *
 * <p>Rescue is deliberately strict after seeing real Gemini numbers: a skill is
 * only "semantically supported" when its best chunk beats SKILL_THRESHOLD
 * <em>and</em> beats the mean chunk cosine by SKILL_MARGIN. Without the margin
 * every skill that sounds like the document scored 0.69-0.74 and "Baking" was
 * rescued for a Java developer.</p>
 *
 * <p>If embeddings are unavailable at ANY point this returns
 * {@link SemanticResult#unavailable} and never throws — the caller keeps the
 * rule score.</p>
 */
@Service
public class SemanticMatchService {

    private static final Logger log = LoggerFactory.getLogger(SemanticMatchService.class);

    /** Job text is capped before embedding; well inside the model's token limit. */
    static final int MAX_JOB_TEXT_CHARS = 6000;
    /** Snippets are for display only. */
    static final int SNIPPET_CHARS = TextChunker.SNIPPET_CHARS;
    /**
     * A single-chunk resume makes the margin test meaningless, so the threshold
     * is raised by this much instead.
     */
    static final double SINGLE_CHUNK_THRESHOLD_BUMP = 0.05;

    /** The three query forms the calibration endpoint scores side by side. */
    public static final List<String> BUILT_IN_QUERY_TEMPLATES =
            List.of("{skill}", "Experience with {skill}", "Skills and experience: {skill}");

    private final AiService ai;
    private final SemanticProperties props;

    public SemanticMatchService(AiService ai, SemanticProperties props) {
        this.ai = ai;
        this.props = props;
    }

    public SemanticProperties properties() {
        return props;
    }

    /**
     * @param jobSkills               every must-have and nice-to-have skill of the job
     * @param exactMatchedSkillNames  names the RULE engine already matched (case-insensitive)
     */
    public SemanticResult analyse(String resumeText, String jobText, List<SkillQuery> jobSkills,
                                  Set<String> exactMatchedSkillNames) {
        if (!props.isEnabled()) {
            return SemanticResult.unavailable("disabled");
        }
        if (!ai.isEmbeddingConfigured()) {
            return SemanticResult.unavailable("no-provider");
        }
        if (resumeText == null || resumeText.isBlank() || jobText == null || jobText.isBlank()) {
            return SemanticResult.unavailable("empty-text");
        }

        List<String> chunks = TextChunker.chunk(resumeText);
        if (chunks.isEmpty()) {
            return SemanticResult.unavailable("no-chunks");
        }
        String job = jobText.length() > MAX_JOB_TEXT_CHARS
                ? jobText.substring(0, MAX_JOB_TEXT_CHARS)
                : jobText;

        List<SkillQuery> skills = jobSkills == null ? List.of() : jobSkills;
        Set<String> exact = exactMatchedSkillNames == null ? Set.of() : exactMatchedSkillNames;

        // Skill phrases that still need rescuing. Embedding them in the same
        // batch as the chunks + job text keeps a new application to ONE call.
        List<SkillQuery> unresolved = new ArrayList<>();
        for (SkillQuery s : skills) {
            if (s == null || s.name == null || s.name.isBlank()) {
                continue;
            }
            if (!isExact(s.name, exact)) {
                unresolved.add(s);
            }
        }

        List<String> toEmbed = new ArrayList<>(chunks.size() + 1 + unresolved.size());
        toEmbed.addAll(chunks);
        toEmbed.add(job);
        for (SkillQuery s : unresolved) {
            toEmbed.add(queryPhrase(s.name));
        }

        Optional<List<double[]>> embedded = ai.embedBatch(toEmbed);
        if (embedded.isEmpty() || embedded.get().size() != toEmbed.size()) {
            log.warn("semantic: embeddings unavailable (provider={}) - falling back to rule score",
                    ai.embeddingProviderName());
            return SemanticResult.unavailable("embed-failed");
        }
        List<double[]> vectors = embedded.get();

        // ---- a) document similarity -----------------------------------------
        List<double[]> chunkVectors = vectors.subList(0, chunks.size());
        double[] resumeVector = VectorMath.mean(chunkVectors);
        double[] jobVector = vectors.get(chunks.size());
        if (resumeVector == null) {
            return SemanticResult.unavailable("embed-failed");
        }
        double rawCos = VectorMath.cosine(resumeVector, jobVector);
        double scaled = calibrate(rawCos);

        // ---- b) skill rescue -------------------------------------------------
        boolean singleChunk = chunkVectors.size() == 1;
        double threshold = props.getSkillThreshold() + (singleChunk ? SINGLE_CHUNK_THRESHOLD_BUMP : 0.0);
        List<SemanticResult.SemanticMatch> matches = new ArrayList<>();
        java.util.Map<String, SemanticResult.SemanticMatch> bySkill = new java.util.HashMap<>();
        for (int i = 0; i < unresolved.size(); i++) {
            SkillQuery skill = unresolved.get(i);
            double[] skillVector = vectors.get(chunks.size() + 1 + i);
            Score score = scoreAgainstChunks(skillVector, chunkVectors);
            if (score.rescued(threshold, props.getSkillMargin(), singleChunk)) {
                SemanticResult.SemanticMatch match = new SemanticResult.SemanticMatch(
                        skill.name, skill.importance, score.best, TextChunker.snippet(chunks.get(score.bestIndex)));
                matches.add(match);
                bySkill.put(normalise(skill.name), match);
            }
        }
        matches.sort((a, b) -> Double.compare(b.cosine, a.cosine));

        // ---- c) weighted skill coverage over ALL skills ----------------------
        double totalWeight = 0.0;
        double earned = 0.0;
        for (SkillQuery s : skills) {
            if (s == null || s.name == null || s.name.isBlank()) {
                continue;
            }
            double w = s.weight <= 0 ? 1.0 : s.weight;
            totalWeight += w;
            if (isExact(s.name, exact)) {
                earned += w;
            } else if (bySkill.containsKey(normalise(s.name))) {
                earned += w * props.getSemanticCredit();
            }
        }
        double coverage = totalWeight <= 0 ? 0.0 : (earned / totalWeight) * 100.0;

        // ---- d) blend --------------------------------------------------------
        double semanticScore = props.getDocWeight() * scaled
                + props.getCoverageWeight() * coverage;

        SemanticResult result = new SemanticResult();
        result.available = true;
        result.docSimilarityRaw = round4(rawCos);
        result.docSimilarityScaled = round1(scaled);
        result.skillCoverage = round1(clamp(coverage, 0, 100));
        result.semanticScore = round1(clamp(semanticScore, 0, 100));
        result.matches = matches;
        return result;
    }

    // ------------------------------------------------------------- calibration

    /**
     * Best / mean cosine of one skill phrase against the chunks, every query form
     * and every chunk. Batched: one call for chunks + all forms of all skills.
     * Used by the calibration endpoint, which is why it is public.
     */
    public SkillForms scoreSkillForms(List<String> chunks, String skillName) {
        SkillForms out = new SkillForms(skillName);
        if (chunks == null || chunks.isEmpty() || skillName == null || skillName.isBlank()) {
            return out;
        }
        List<double[]> chunkVectors = embedAll(chunks);
        if (chunkVectors == null) {
            out.failed = true;
            return out;
        }
        return scoreWithVectors(chunks, chunkVectors, skillName);
    }

    /** Same as {@link #scoreSkillForms} but reuses chunk vectors the caller already has. */
    public SkillForms scoreSkillForms(List<String> chunks, List<double[]> chunkVectors, String skillName) {
        if (chunks == null || chunks.isEmpty() || chunkVectors == null
                || chunkVectors.isEmpty() || skillName == null || skillName.isBlank()) {
            SkillForms empty = new SkillForms(skillName);
            if (chunkVectors == null) {
                empty.failed = true;
            }
            return empty;
        }
        return scoreWithVectors(chunks, chunkVectors, skillName);
    }

    /** Embeds the chunks once; the calibration endpoint reuses this across skills. */
    public List<double[]> embedChunks(List<String> chunks) {
        return embedAll(chunks);
    }

    /** Raw batch embed through the shared cache (calibration endpoint only). */
    public Optional<List<double[]>> embedBatch(List<String> texts) {
        return ai.embedBatch(texts);
    }

    private List<double[]> embedAll(List<String> texts) {
        Optional<List<double[]>> embedded = ai.embedBatch(texts);
        if (embedded.isEmpty() || embedded.get().size() != texts.size()) {
            return null;
        }
        return embedded.get();
    }

    private SkillForms scoreWithVectors(List<String> chunks, List<double[]> chunkVectors, String skillName) {
        SkillForms out = new SkillForms(skillName);
        List<String> forms = new ArrayList<>();
        for (String template : BUILT_IN_QUERY_TEMPLATES) {
            forms.add(applyTemplate(template, skillName));
        }
        Optional<List<double[]>> embedded = ai.embedBatch(forms);
        if (embedded.isEmpty() || embedded.get().size() != forms.size()) {
            out.failed = true;
            return out;
        }
        boolean single = chunkVectors.size() == 1;
        double threshold = props.getSkillThreshold() + (single ? SINGLE_CHUNK_THRESHOLD_BUMP : 0.0);
        for (int f = 0; f < forms.size(); f++) {
            Score score = scoreAgainstChunks(embedded.get().get(f), chunkVectors);
            out.byForm.add(new SkillForm(
                    BUILT_IN_QUERY_TEMPLATES.get(f),
                    forms.get(f),
                    round4(score.best),
                    round4(score.mean),
                    round4(score.best - score.mean),
                    TextChunker.snippet(chunks.get(score.bestIndex)),
                    score.rescued(threshold, props.getSkillMargin(), single)));
        }
        return out;
    }

    /** Embed text of one query form for a skill. */
    public static String applyTemplate(String template, String skill) {
        String t = template == null || template.isBlank() ? "{skill}" : template;
        String safeSkill = skill == null ? "" : skill.trim();
        return t.contains("{skill}") ? t.replace("{skill}", safeSkill) : t + " " + safeSkill;
    }

    /** The form actually used for scoring (configurable). */
    String queryPhrase(String skill) {
        return applyTemplate(props.getSkillQueryTemplate(), skill);
    }

    /** clamp((cos - FLOOR) / (CEIL - FLOOR)) * 100. */
    double calibrate(double cos) {
        double floor = props.getFloor();
        double ceil = props.safeCeil();
        double t = (cos - floor) / (ceil - floor);
        return clamp(t, 0.0, 1.0) * 100.0;
    }

    // ----------------------------------------------------------------- helpers

    /** Best and mean cosine of one vector against every chunk. */
    static Score scoreAgainstChunks(double[] skillVector, List<double[]> chunkVectors) {
        Score score = new Score();
        double sum = 0.0;
        for (int c = 0; c < chunkVectors.size(); c++) {
            double cos = VectorMath.cosine(skillVector, chunkVectors.get(c));
            sum += cos;
            if (cos > score.best) {
                score.best = cos;
                score.bestIndex = c;
            }
        }
        score.mean = chunkVectors.isEmpty() ? 0.0 : sum / chunkVectors.size();
        return score;
    }

    /** The rescue decision, in one place so tests and callers agree. */
    static final class Score {
        double best = -1.0;
        double mean = 0.0;
        int bestIndex = 0;

        boolean rescued(double threshold, double margin, boolean singleChunk) {
            if (best < threshold) {
                return false;
            }
            // With one chunk every query is its own mean, so the margin test
            // cannot discriminate; the caller already bumped the threshold.
            return singleChunk || (best - mean) >= margin;
        }
    }

    /** Per-skill result across the built-in query forms (calibration only). */
    public static final class SkillForms {
        public final String skill;
        public final List<SkillForm> byForm = new ArrayList<>();
        public boolean failed;

        SkillForms(String skill) {
            this.skill = skill;
        }
    }

    /** One query form's numbers for one skill. */
    public static final class SkillForm {
        public final String template;
        public final String query;
        public final double bestChunkCosine;
        public final double meanChunkCosine;
        public final double margin;
        public final String bestChunkSnippet;
        public final boolean wouldRescue;

        SkillForm(String template, String query, double best, double mean, double margin,
                  String snippet, boolean wouldRescue) {
            this.template = template;
            this.query = query;
            this.bestChunkCosine = best;
            this.meanChunkCosine = mean;
            this.margin = margin;
            this.bestChunkSnippet = snippet;
            this.wouldRescue = wouldRescue;
        }
    }

    private static boolean isExact(String skillName, Set<String> exactNames) {
        String key = normalise(skillName);
        for (String n : exactNames) {
            if (n != null && normalise(n).equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static String normalise(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String snippet(String chunk) {
        return TextChunker.snippet(chunk);
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
