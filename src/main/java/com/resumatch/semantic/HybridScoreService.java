package com.resumatch.semantic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Blends the unchanged rule score with the semantic score.
 *
 * <pre>hybrid = clamp((1 - W) * ruleScore + W * semanticScore, 0, 100)</pre>
 *
 * <p>When semantic data is unavailable (or the feature is disabled) the hybrid
 * is the rule score <em>exactly</em> — not a re-rounded copy — so nothing
 * downstream can drift.</p>
 */
@Service
public class HybridScoreService {

    private static final Logger log = LoggerFactory.getLogger(HybridScoreService.class);

    /**
     * How far the hybrid may rise above the rule score before we log it. A
     * semantic component that lifts a score by more than this usually means
     * FLOOR/CEIL are too permissive (a miscalibrated semantic score inflating
     * a weak match), so it is worth being able to grep for.
     */
    static final double OVERSHOOT_WARN_POINTS = 15.0;

    private final SemanticProperties props;

    public HybridScoreService(SemanticProperties props) {
        this.props = props;
    }

    public HybridScore blend(double ruleScore, SemanticResult semantic) {
        double rule = clamp(ruleScore);
        if (!props.isEnabled()) {
            return new HybridScore(round1(rule), rule, null, false);
        }
        if (semantic == null || !semantic.available || semantic.semanticScore == null) {
            // Exactly the rule score, no re-rounding.
            return new HybridScore(rule, rule, null, false);
        }
        double w = clampWeight(props.getHybridWeight());
        double hybrid = (1.0 - w) * rule + w * semantic.semanticScore;
        double finalScore = round1(clamp(hybrid));
        double semScore = round1(semantic.semanticScore);
        if (finalScore - rule > OVERSHOOT_WARN_POINTS) {
            // DEBUG, not WARN: this is a calibration hint, not a fault. Seeing it
            // repeatedly means FLOOR is too low or the semantic score is inflated.
            log.debug("semantic: hybrid {} exceeds rule {} by {} points "
                            + "(semantic={}, W={}) - check FLOOR/CEIL calibration",
                    finalScore, rule, round1(finalScore - rule), semScore, w);
        }
        return new HybridScore(finalScore, rule, semScore, true);
    }

    private static double clamp(double v) {
        if (Double.isNaN(v)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(100.0, v));
    }

    private static double clampWeight(double w) {
        if (Double.isNaN(w)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, w));
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    /** finalScore is what gets stored as total_score; ruleScore is the pure rule engine. */
    public static class HybridScore {
        public final double finalScore;
        public final double ruleScore;
        public final Double semanticScore;
        public final boolean semanticAvailable;

        public HybridScore(double finalScore, double ruleScore, Double semanticScore, boolean semanticAvailable) {
            this.finalScore = finalScore;
            this.ruleScore = ruleScore;
            this.semanticScore = semanticScore;
            this.semanticAvailable = semanticAvailable;
        }
    }
}
