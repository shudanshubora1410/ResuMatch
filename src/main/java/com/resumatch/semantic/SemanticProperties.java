package com.resumatch.semantic;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Every number that shapes the hybrid score lives here, nowhere else.
 * All values are overridable with environment variables.
 *
 * <p><b>Calibration status: PROVISIONAL.</b> These numbers come from a handful
 * of real {@code gemini-embedding-001} measurements on demo resumes (a strong
 * Java-to-Java pair scored ~0.835, an unrelated resume-to-Pastry-Chef pair
 * ~0.71), not from a full calibration sweep. They are conservative on purpose:
 * unrelated pairs must land low and unrelated skills must not be "rescued".
 * Use {@code GET /api/admin/semantic/calibration}
 * ({@code SEMANTIC_CALIBRATION=true}) to produce the table, then set FLOOR /
 * CEIL / SKILL_THRESHOLD from the output. See {@code PHASE2-NOTES.md}.</p>
 */
@Component
@ConfigurationProperties(prefix = "resumatch.semantic")
public class SemanticProperties {

    /** Master switch. When false the app behaves exactly as it did before Phase 2. */
    private boolean enabled = true;

    /** Weight of the semantic score in the hybrid: hybrid = (1-W)*rule + W*semantic. */
    private double hybridWeight = 0.30;

    /**
     * PROVISIONAL. Raw cosine mapped to 0 points. Real Gemini puts an unrelated
     * resume/job pair around 0.71, so the old 0.55 made unrelated jobs score ~55.
     */
    private double floor = 0.70;

    /** PROVISIONAL. Raw cosine mapped to 100 points. A strong Java pair measured ~0.835. */
    private double ceil = 0.86;

    /**
     * PROVISIONAL. Minimum cosine for a skill phrase to "rescue" a chunk.
     * Unrelated skills measured 0.69-0.74 against a Java resume, hence 0.78.
     */
    private double skillThreshold = 0.78;

    /**
     * PROVISIONAL. A rescued skill must also beat the mean chunk cosine by this
     * margin, so a phrase that is merely "resume-shaped" (matches every chunk a
     * little) never gets rescued. With a single chunk the margin is untestable,
     * so the threshold is raised by the same amount instead.
     */
    private double skillMargin = 0.05;

    /**
     * Query form used to embed a skill. {@code {skill}} is replaced by the skill
     * name. The calibration endpoint scores all three built-in forms, so pick
     * whichever separates best.
     */
    private String skillQueryTemplate = "{skill}";

    /** Exposes GET /api/admin/semantic/calibration. Off by default. */
    private boolean calibrationEndpoint = false;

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

    public double getSkillMargin() {
        return skillMargin;
    }

    public void setSkillMargin(double skillMargin) {
        this.skillMargin = skillMargin;
    }

    public String getSkillQueryTemplate() {
        return skillQueryTemplate == null || skillQueryTemplate.isBlank() ? "{skill}" : skillQueryTemplate;
    }

    public void setSkillQueryTemplate(String skillQueryTemplate) {
        this.skillQueryTemplate = skillQueryTemplate;
    }

    public boolean isCalibrationEndpoint() {
        return calibrationEndpoint;
    }

    public void setCalibrationEndpoint(boolean calibrationEndpoint) {
        this.calibrationEndpoint = calibrationEndpoint;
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
