package com.resumatch.ats;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "company_scores")
public class CompanyScoreEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    @Column(name = "application_id", nullable = false)
    public Long applicationId;

    @Column(name = "general_score_id")
    public Long generalScoreId;

    /**
     * The score that ranking and sorting use. Before Phase 2 this was the pure
     * rule score; now it is the hybrid (rule + semantic when available).
     * Always equal to {@link #ruleScore} when semantic data is missing.
     */
    @Column(name = "total_score", nullable = false)
    public double totalScore;

    // ---- Phase 2: hybrid scoring ----
    // All three are nullable so rows written before Phase 2 stay valid. When
    // they are null the semantics are "no semantic data": total == rule score.

    /** The pure rule-engine score, unchanged from Phase 1. */
    @Column(name = "rule_score")
    public Double ruleScore;

    /** Semantic sub-score (0-100), null when embeddings were unavailable. */
    @Column(name = "semantic_score")
    public Double semanticScore;

    /** True only when a real semantic score contributed to {@link #totalScore}. */
    @Column(name = "semantic_available")
    public Boolean semanticAvailable;

    @Column(name = "must_have_score", nullable = false) public double mustHaveScore;
    @Column(name = "nice_to_have_score", nullable = false) public double niceToHaveScore;
    @Column(name = "experience_score", nullable = false) public double experienceScore;
    @Column(name = "education_score", nullable = false) public double educationScore;
    @Column(name = "formatting_score", nullable = false) public double formattingScore;

    @Lob @Column(name = "matched_skills_json", columnDefinition = "LONGTEXT")
    public String matchedSkillsJson;

    @Lob @Column(name = "missing_skills_json", columnDefinition = "LONGTEXT")
    public String missingSkillsJson;

    @Lob @Column(name = "recommendations_json", columnDefinition = "LONGTEXT")
    public String recommendationsJson;

    @jakarta.persistence.Transient
    public java.util.Map<String, Object> getMatchedSkills() {
        return parseMap(matchedSkillsJson);
    }
    @jakarta.persistence.Transient
    public java.util.Map<String, Object> getMissingSkills() {
        return parseMap(missingSkillsJson);
    }
    @jakarta.persistence.Transient
    public java.util.List<String> getRecommendations() {
        if (recommendationsJson == null || recommendationsJson.isBlank()) return java.util.List.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(recommendationsJson,
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (Exception e) { return java.util.List.of(); }
    }
    private java.util.Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return java.util.Map.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (Exception e) { return java.util.Map.of(); }
    }

    @Lob @Column(name = "explanation_json", columnDefinition = "LONGTEXT")
    public String explanationJson;

    @Column(name = "computed_at", nullable = false)
    public Instant computedAt = Instant.now();

    // ---- Phase 2e: staleness ------------------------------------------------
    // Purely additive. Older rows keep NULL and are treated as "older version",
    // which is exactly what they are: scoring_version did not exist when they
    // were written. Nothing about how a score is computed depends on these.

    /** The scoring formula version that produced this row. Null = pre-2e. */
    @Column(name = "scoring_version")
    public Integer scoringVersion;

    /**
     * The rule-score contribution, stored separately so a later version can
     * re-blend without re-running the rule engine. Null on old rows.
     */
    @Column(name = "base_score")
    public Double baseScore;

    /**
     * The pre-2e rule engine's own recommendation list, kept verbatim.
     *
     * <p>{@link #recommendationsJson} is now the plain-language list the seeker
     * page shows; this column preserves what the engine produced so nothing is
     * lost and older code paths still find it.</p>
     */
    @Lob @Column(name = "legacy_recommendations_json", columnDefinition = "LONGTEXT")
    public String legacyRecommendationsJson;

    /** The AI-found skills with their evidence quotes, as shown on the page. */
    @Lob @Column(name = "ai_skills_json", columnDefinition = "LONGTEXT")
    public String aiSkillsJson;

    /** Why the AI part of this row is missing, when it is. Null when it ran. */
    @Column(name = "ai_note", length = 300)
    public String aiNote;
}
