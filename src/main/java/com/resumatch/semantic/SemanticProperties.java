package com.resumatch.semantic;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Every number that shapes the hybrid score lives here, nowhere else.
 * All values are overridable with environment variables.
 *
 * <p><b>Calibration status: UNCALIBRATED.</b> The FLOOR / CEIL /
 * SKILL_THRESHOLD defaults were chosen from published cosine ranges for
 * {@code gemini-embedding-001} (unrelated text ≈ 0.4-0.6, paraphrases ≈
 * 0.75-0.9), NOT from measurements on ResuMatch data in this build - no
 * Gemini key was available while writing it. Run the calibration procedure in
 * the README ("Calibrating the semantic matcher") with a real key before
 * trusting the semantic numbers. See {@code PHASE2-NOTES.md} for the
 * procedure and the table to fill in.</p>
 */
@Component
@ConfigurationProperties(prefix = "resumatch.semantic")
public class SemanticProperties {

    /** Master switch. When false the app behaves exactly as it did before Phase 2. */
    private boolean enabled = true;

    /** Weight of the semantic score in the hybrid: hybrid = (1-W)*rule + W*semantic. */
    private double hybridWeight = 0.30;

    /** Raw cosine mapped to 0 points. At or below this, docSimilarityScales to 0. */
    private double floor = 0.55;

    /** Raw cosine mapped to 100 points. At or above this, docSimilarityScaled is 100. */
    private double ceil = 0.85;

    /** Minimum cosine for a skill phrase to "rescue" a chunk (semantic support). */
    private double skillThreshold = 0.65;

    /** Credit given to a skill that is semantically (not exactly) supported. */
    private double semanticCredit = 0.60;

    /** semanticScore = docWeight * docSimilarity + coverageWeight * skillCoverage. */
    private double docWeight = 0.40;

    /** Companion of {@link #docWeight}; the two should sum to 1. */
    private double coverageWeight = 0.60;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public double getHybridWeight() {
        return hybridWeight;
    }

    public void setHybridWeight(double hybridWeight) {
        this.hybridWeight = hybridWeight;
    }

    public double getFloor() {
        return floor;
    }

    public void setFloor(double floor) {
        this.floor = floor;
    }

    public double getCeil() {
        return ceil;
    }

    public void setCeil(double ceil) {
        this.ceil = ceil;
    }

    public double getSkillThreshold() {
        return skillThreshold;
    }

    public void setSkillThreshold(double skillThreshold) {
        this.skillThreshold = skillThreshold;
    }

    public double getSemanticCredit() {
        return semanticCredit;
    }

    public void setSemanticCredit(double semanticCredit) {
        this.semanticCredit = semanticCredit;
    }

    public double getDocWeight() {
        return docWeight;
    }

    public void setDocWeight(double docWeight) {
        this.docWeight = docWeight;
    }

    public double getCoverageWeight() {
        return coverageWeight;
    }

    public void setCoverageWeight(double coverageWeight) {
        this.coverageWeight = coverageWeight;
    }

    /** CEIL must stay above FLOOR or every document would score 0 - clamp defensively. */
    public double safeCeil() {
        return ceil > floor ? ceil : floor + 0.01;
    }
}
