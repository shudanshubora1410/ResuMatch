package com.resumatch.semantic;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Every number that shapes the hybrid score lives here, nowhere else.
 * All values are overridable with environment variables.
 *
 * <p><b>Calibration status: FINAL.</b> A full real-key run (28 pairs, 20
 * labelled cases) produced the findings behind these numbers, and a later
 * 28-pair run confirmed them - see {@code PHASE2-NOTES.md} §2a and §2c. Two
 * things changed as a result:</p>
 *
 * <ul>
 *   <li>The old "margin" rule is gone. Real paraphrase matches had margins of
 *       0.005-0.035, so a 0.05 margin rejected every true positive.</li>
 *   <li>Cosine alone cannot decide a skill (paraphrases 0.756-0.811 vs
 *       unrelated 0.692-0.762 overlap), so retrieval only nominates
 *       <em>candidates</em>; the chat model verifies them.</li>
 * </ul>
 *
 * <p>Use {@code GET /api/admin/semantic/calibration}
 * ({@code SEMANTIC_CALIBRATION=true}) to produce the numbers, then set FLOOR /
 * CEIL / CANDIDATE_THRESHOLD from its output.</p>
 */
@Component
@ConfigurationProperties(prefix = "resumatch.semantic")
public class SemanticProperties {

    /** Master switch. When false the app behaves exactly as it did before Phase 2. */
    private boolean enabled = true;

    /**
     * False since Phase 3: the thresholds are final. Kept as a property only so
     * the calibration endpoint can label which regime it is reporting on.
     */
    private boolean provisional = false;

    /** Weight of the semantic score in the hybrid: hybrid = (1-W)*rule + W*semantic. */
    private double hybridWeight = 0.30;

    /**
     * Document cosine mapped to 0 points. Measured with top-K
     * pooling on a real Gemini run: unrelated resume x job pairs peaked at 0.7677
     * over 32 pairs, so 0.77 is where the safe band starts.
     */
    private double floor = 0.77;

    /**
     * Document cosine mapped to 100 points. Genuine matches measured
     * 0.80-0.85 on the same run, so 0.85 is the top of the real range - above it
     * the map would be extrapolating.
     */
    private double ceil = 0.85;

    /**
     * Stage-1 gate: the best chunk cosine a skill needs before the
     * chat model is asked to verify it. Labelled-true paraphrases bottomed out at
     * 0.7562 and labelled-false phrases topped out at 0.7433, so 0.75 sits in
     * the gap between them. It only nominates - the verifier decides.
     */
    private double candidateThreshold = 0.75;

    /** Most candidates one application may send to the verification prompt. */
    private int maxCandidates = 8;

    /**
     * Document similarity is the mean of the TOP-K chunk-to-job cosines. A long
     * resume's plain mean drifts toward everything (a 14-chunk resume scored
     * 0.789 against a Pastry Chef job vs 0.746-0.761 for 3-chunk resumes),
     * because averaging washes out the chunks that actually matter.
     */
    private int docTopK = 3;

    /**
     * Query form used to embed a skill. {@code {skill}} is replaced by the skill
     * name. The calibration endpoint scores all three built-in forms, so pick
     * whichever separates best.
     */
    private String skillQueryTemplate = "{skill}";

    /** Timeout for the Stage-2 verification chat call, seconds. */
    private int verifyTimeoutSeconds = 20;

    /**
     * Minimum gap between chat calls in the calibration sweep, ms. A real run
     * fired ~8 chat calls in 2 seconds, drew 503s and then a 429, and rescued 0
     * of 10 skills - the free tier is rate-limited per minute, not per burst.
     * Only the calibration sweep paces itself: production makes a single
     * verification call per application, and a burst from concurrent users is
     * absorbed by the provider retry policy instead. Tests set this to 0.
     */
    private long calibrationChatGapMs = 7000L;

    /** Verification results remembered per (skill, excerpt) so What-if is free. */
    private int verifyCacheEntries = 500;

    /** First backoff step after a 429, ms; doubles each retry. */
    private long retryBaseMs = 2000L;

    /** Exposes GET /api/admin/semantic/calibration. Off by default. */
    private boolean calibrationEndpoint = false;

    /**
     * Score all three built-in query templates in the calibration sweep instead
     * of just the active one. Off by default: the comparison was a one-off
     * experiment, the plain {@code "{skill}"} form won, and three forms cost
     * three embeddings per skill.
     */
    private boolean calibrationCompareTemplates = false;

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

    public boolean isProvisional() {
        return provisional;
    }

    public void setProvisional(boolean provisional) {
        this.provisional = provisional;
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

    public double getCandidateThreshold() {
        return candidateThreshold;
    }

    public void setCandidateThreshold(double candidateThreshold) {
        this.candidateThreshold = candidateThreshold;
    }

    public int getMaxCandidates() {
        return Math.max(1, maxCandidates);
    }

    public void setMaxCandidates(int maxCandidates) {
        this.maxCandidates = maxCandidates;
    }

    public int getDocTopK() {
        return Math.max(1, docTopK);
    }

    public void setDocTopK(int docTopK) {
        this.docTopK = docTopK;
    }

    public String getSkillQueryTemplate() {
        return skillQueryTemplate == null || skillQueryTemplate.isBlank() ? "{skill}" : skillQueryTemplate;
    }

    public void setSkillQueryTemplate(String skillQueryTemplate) {
        this.skillQueryTemplate = skillQueryTemplate;
    }

    public int getVerifyTimeoutSeconds() {
        return Math.max(1, verifyTimeoutSeconds);
    }

    public long getCalibrationChatGapMs() {
        return calibrationChatGapMs;
    }

    public void setCalibrationChatGapMs(long calibrationChatGapMs) {
        this.calibrationChatGapMs = calibrationChatGapMs;
    }

    public void setVerifyTimeoutSeconds(int verifyTimeoutSeconds) {
        this.verifyTimeoutSeconds = verifyTimeoutSeconds;
    }

    public int getVerifyCacheEntries() {
        return Math.max(1, verifyCacheEntries);
    }

    public void setVerifyCacheEntries(int verifyCacheEntries) {
        this.verifyCacheEntries = verifyCacheEntries;
    }

    public long getRetryBaseMs() {
        return retryBaseMs;
    }

    public void setRetryBaseMs(long retryBaseMs) {
        this.retryBaseMs = retryBaseMs;
    }

    public boolean isCalibrationEndpoint() {
        return calibrationEndpoint;
    }

    public void setCalibrationEndpoint(boolean calibrationEndpoint) {
        this.calibrationEndpoint = calibrationEndpoint;
    }

    public boolean isCalibrationCompareTemplates() {
        return calibrationCompareTemplates;
    }

    public void setCalibrationCompareTemplates(boolean calibrationCompareTemplates) {
        this.calibrationCompareTemplates = calibrationCompareTemplates;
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
