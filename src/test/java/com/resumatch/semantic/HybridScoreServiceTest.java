package com.resumatch.semantic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HybridScoreServiceTest {

    private SemanticProperties props() {
        SemanticProperties p = new SemanticProperties();
        p.setEnabled(true);
        p.setHybridWeight(0.30);
        return p;
    }

    private static SemanticResult semantic(double score) {
        SemanticResult r = new SemanticResult();
        r.available = true;
        r.semanticScore = score;
        return r;
    }

    @Test
    void blendsWithConfiguredWeight() {
        HybridScoreService svc = new HybridScoreService(props());
        // 0.7 * 80 + 0.3 * 60 = 74.0
        HybridScoreService.HybridScore h = svc.blend(80, semantic(60));
        assertEquals(74.0, h.finalScore, 1e-9);
        assertEquals(80.0, h.ruleScore, 1e-9);
        assertEquals(60.0, h.semanticScore, 1e-9);
        assertTrue(h.semanticAvailable);
    }

    @Test
    void roundsToOneDecimal() {
        HybridScoreService svc = new HybridScoreService(props());
        // 0.7 * 71 + 0.3 * 62 = 68.3 exactly; nudge to something repeating instead
        HybridScoreService.HybridScore h = svc.blend(71.4, semantic(62.7));
        double expected = Math.round((0.7 * 71.4 + 0.3 * 62.7) * 10) / 10.0;
        assertEquals(expected, h.finalScore, 1e-9);
        assertEquals(1, java.math.BigDecimal.valueOf(h.finalScore).scale() <= 1 ? 1 : 0,
                "at most one decimal place");
    }

    @Test
    void clampsToRange() {
        HybridScoreService svc = new HybridScoreService(props());
        assertEquals(100.0, svc.blend(150, semantic(120)).finalScore, 1e-9);
        assertEquals(0.0, svc.blend(-20, semantic(-5)).finalScore, 1e-9);
    }

    @Test
    void unavailableSemanticEqualsRuleScoreExactly() {
        HybridScoreService svc = new HybridScoreService(props());
        HybridScoreService.HybridScore h = svc.blend(73.7, SemanticResult.unavailable("embed-failed"));
        assertEquals(73.7, h.finalScore, 0.0, "must be the rule score, bit for bit");
        assertNull(h.semanticScore);
        assertFalse(h.semanticAvailable);
    }

    @Test
    void nullSemanticEqualsRuleScoreExactly() {
        HybridScoreService svc = new HybridScoreService(props());
        assertEquals(55.55, svc.blend(55.55, null).finalScore, 0.0);
    }

    @Test
    void disabledFeatureEqualsRuleScoreExactly() {
        SemanticProperties p = props();
        p.setEnabled(false);
        HybridScoreService svc = new HybridScoreService(p);
        HybridScoreService.HybridScore h = svc.blend(88.9, semantic(10));
        assertEquals(88.9, h.finalScore, 0.0, "semantic.enabled=false means rule-only");
        assertFalse(h.semanticAvailable);
    }

    @Test
    void zeroWeightIsRuleOnly() {
        SemanticProperties p = props();
        p.setHybridWeight(0.0);
        HybridScoreService svc = new HybridScoreService(p);
        assertEquals(64.2, svc.blend(64.2, semantic(100)).finalScore, 1e-9);
    }
}
