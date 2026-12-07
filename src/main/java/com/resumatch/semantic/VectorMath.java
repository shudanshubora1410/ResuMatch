package com.resumatch.semantic;

import java.util.List;

/** Vector helpers used by the semantic matcher. All operations are defensive. */
public final class VectorMath {

    private VectorMath() {
    }

    /**
     * Cosine similarity in [-1, 1]. Returns 0 when either vector is null/empty,
     * the lengths differ, or either magnitude is 0 (a zero vector has no
     * direction, so "similarity" is undefined — 0 is the safe answer).
     */
    public static double cosine(double[] a, double[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA <= 0.0 || normB <= 0.0) {
            return 0.0;
        }
        double cos = dot / (Math.sqrt(normA) * Math.sqrt(normB));
        // Guard against floating point drifting just outside the domain.
        if (Double.isNaN(cos)) {
            return 0.0;
        }
        return Math.max(-1.0, Math.min(1.0, cos));
    }

    /**
     * Element-wise mean. Skips null entries; vectors of a different length than
     * the first one are ignored rather than corrupting the result. Returns null
     * when there is nothing to average.
     */
    public static double[] mean(List<double[]> vectors) {
        if (vectors == null || vectors.isEmpty()) {
            return null;
        }
        int dim = -1;
        int used = 0;
        double[] sum = null;
        for (double[] v : vectors) {
            if (v == null || v.length == 0) {
                continue;
            }
            if (dim == -1) {
                dim = v.length;
                sum = new double[dim];
            }
            if (v.length != dim) {
                continue;
            }
            for (int i = 0; i < dim; i++) {
                sum[i] += v[i];
            }
            used++;
        }
        if (used == 0) {
            return null;
        }
        for (int i = 0; i < sum.length; i++) {
            sum[i] /= used;
        }
        return sum;
    }
}
