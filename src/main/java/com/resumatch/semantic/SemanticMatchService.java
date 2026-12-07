package com.resumatch.semantic;

import com.resumatch.ai.AiService;
import com.resumatch.common.SkillImportance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Meaning-based matching on top of the unchanged rule engine.
 *
 * <p>Two signals are combined:</p>
 * <ol>
 *   <li><b>Document similarity</b> — resume chunks vs the job text, cosine of
 *       the means, calibrated from raw cosine into 0-100 with FLOOR / CEIL.</li>
 *   <li><b>Skill coverage</b> — weighted exact + semantically-rescued skills
 *       over ALL must-have and nice-to-have skills.</li>
 * </ol>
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
    static final int SNIPPET_CHARS = 140;

    private final AiService ai;
    private final SemanticProperties props;

    public SemanticMatchService(AiService ai, SemanticProperties props) {
        this.ai = ai;
        this.props = props;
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
            toEmbed.add(s.name);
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
        List<SemanticResult.SemanticMatch> matches = new ArrayList<>();
        java.util.Map<String, SemanticResult.SemanticMatch> bySkill = new java.util.HashMap<>();
        for (int i = 0; i < unresolved.size(); i++) {
            SkillQuery skill = unresolved.get(i);
            double[] skillVector = vectors.get(chunks.size() + 1 + i);
            int bestChunk = -1;
            double bestCos = -1.0;
            for (int c = 0; c < chunkVectors.size(); c++) {
                double cos = VectorMath.cosine(skillVector, chunkVectors.get(c));
                if (cos > bestCos) {
                    bestCos = cos;
                    bestChunk = c;
                }
            }
            if (bestChunk >= 0 && bestCos >= props.getSkillThreshold()) {
                SemanticResult.SemanticMatch match = new SemanticResult.SemanticMatch(
                        skill.name, skill.importance, bestCos, snippet(chunks.get(bestChunk)));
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

    /** clamp((cos - FLOOR) / (CEIL - FLOOR)) * 100. */
    double calibrate(double cos) {
        double floor = props.getFloor();
        double ceil = props.safeCeil();
        double t = (cos - floor) / (ceil - floor);
        return clamp(t, 0.0, 1.0) * 100.0;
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
        return s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String snippet(String chunk) {
        String oneLine = chunk.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= SNIPPET_CHARS ? oneLine : oneLine.substring(0, SNIPPET_CHARS).trim() + "…";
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
