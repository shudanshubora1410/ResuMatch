package com.resumatch.semantic;

import com.resumatch.common.SkillImportance;

import java.util.List;

/**
 * Outcome of one semantic analysis. When embeddings are unavailable for any
 * reason {@code available} is false and every numeric field is null, so the
 * caller falls back to the rule score untouched.
 */
public class SemanticResult {

    /** False when embeddings were disabled, unavailable, or failed. */
    public boolean available;

    /**
     * Document similarity: mean of the top-K chunk-to-job cosines
     * ({@code resumatch.semantic.doc-top-k}). Null if unavailable.
     */
    public Double docSimilarityRaw;

    /**
     * Plain mean of every chunk-to-job cosine. Kept for the calibration report
     * because it is length-dependent; it does not drive the score.
     */
    public Double docSimilarityMeanPool;

    /** K actually used for {@link #docSimilarityRaw}. */
    public Integer docTopK;

    /** {@link #docSimilarityRaw} mapped to 0-100 between FLOOR and CEIL. */
    public Double docSimilarityScaled;

    /** Weighted skill coverage, 0-100 (exact = 1.0, semantic = SEMANTIC_CREDIT, else 0). */
    public Double skillCoverage;

    /** DOC_WEIGHT * docSimilarityScaled + COVERAGE_WEIGHT * skillCoverage. */
    public Double semanticScore;

    /** Skills that are semantically supported but were NOT matched by the rule engine. */
    public List<SemanticMatch> matches = List.of();

    /** Why this result is unavailable ("disabled", "no-provider", "embed-failed", ...). */
    public String unavailableReason;

    public static SemanticResult unavailable(String reason) {
        SemanticResult r = new SemanticResult();
        r.available = false;
        r.unavailableReason = reason;
        return r;
    }

    /** One semantically supported skill and the evidence for it. */
    public static class SemanticMatch {
        public String skill;
        public SkillImportance importance;
        public double cosine;

        /**
         * The model's evidence quote (verbatim from the resume, at most 120
         * chars) for verified matches. Display only - never parsed again.
         */
        public String snippet;

        /** True when the chat model confirmed this and quoted the resume. */
        public boolean verified;

        public SemanticMatch() {
        }

        public SemanticMatch(String skill, SkillImportance importance, double cosine, String snippet) {
            this(skill, importance, cosine, snippet, true);
        }

        public SemanticMatch(String skill, SkillImportance importance, double cosine, String snippet,
                             boolean verified) {
            this.skill = skill;
            this.importance = importance;
            this.cosine = cosine;
            this.snippet = snippet;
            this.verified = verified;
        }
    }
}
