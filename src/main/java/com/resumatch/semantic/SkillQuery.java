package com.resumatch.semantic;

import com.resumatch.common.SkillImportance;

import java.math.BigDecimal;

/** A job skill as the semantic matcher sees it: display name, weight, importance. */
public class SkillQuery {

    public final String name;
    public final double weight;
    public final SkillImportance importance;

    public SkillQuery(String name, double weight, SkillImportance importance) {
        this.name = name;
        this.weight = weight;
        this.importance = importance == null ? SkillImportance.MUST_HAVE : importance;
    }

    public static SkillQuery of(String name, BigDecimal weight, SkillImportance importance) {
        return new SkillQuery(name, weight == null ? 1.0 : weight.doubleValue(), importance);
    }
}
