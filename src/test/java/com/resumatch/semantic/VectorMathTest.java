package com.resumatch.semantic;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VectorMathTest {

    @Test
    void cosineOfIdenticalVectorsIsOne() {
        assertEquals(1.0, VectorMath.cosine(new double[]{1, 2, 3}, new double[]{1, 2, 3}), 1e-9);
    }

    @Test
    void cosineOfOrthogonalVectorsIsZero() {
        assertEquals(0.0, VectorMath.cosine(new double[]{1, 0}, new double[]{0, 1}), 1e-9);
    }

    @Test
    void cosineOfOppositeVectorsIsMinusOne() {
        assertEquals(-1.0, VectorMath.cosine(new double[]{1, 2}, new double[]{-1, -2}), 1e-9);
    }

    @Test
    void cosineWithZeroVectorIsZeroNotNaN() {
        assertEquals(0.0, VectorMath.cosine(new double[]{0, 0}, new double[]{1, 2}), 0.0);
        assertEquals(0.0, VectorMath.cosine(new double[]{1, 2}, new double[]{0, 0}), 0.0);
    }

    @Test
    void cosineWithMismatchedLengthIsZero() {
        assertEquals(0.0, VectorMath.cosine(new double[]{1, 2, 3}, new double[]{1, 2}), 0.0);
    }

    @Test
    void cosineWithNullsIsZero() {
        assertEquals(0.0, VectorMath.cosine(null, new double[]{1}));
        assertEquals(0.0, VectorMath.cosine(new double[]{1}, null));
    }

    @Test
    void cosineIsScaleInvariant() {
        // Cosine ignores magnitude - important because we never pre-normalise.
        assertEquals(1.0, VectorMath.cosine(new double[]{1, 2, 3}, new double[]{10, 20, 30}), 1e-9);
    }

    @Test
    void meanAveragesElementWise() {
        double[] m = VectorMath.mean(List.of(new double[]{1, 2}, new double[]{3, 4}));
        assertArrayEquals(new double[]{2, 3}, m, 1e-9);
    }

    @Test
    void meanOfEmptyIsNull() {
        assertNull(VectorMath.mean(List.of()));
        assertNull(VectorMath.mean(null));
    }

    @Test
    void meanSkipsNullAndMismatchedLengthVectors() {
        double[] m = VectorMath.mean(Arrays.asList(new double[]{1, 1}, null, new double[]{3, 3}, new double[]{9}));
        assertArrayEquals(new double[]{2, 2}, m, 1e-9);
    }

    @Test
    void meanOfOnlyBadVectorsIsNull() {
        assertNull(VectorMath.mean(Arrays.asList(null, new double[0])));
    }

    // ------------------------------------------------------------- top-K pool

    @Test
    void topKMeanAveragesTheHighestCosines() {
        double[] job = {0, 1};
        List<double[]> chunks = List.of(
                new double[]{1, 0},    // cos 0
                new double[]{0.5, 0.866},  // cos 0.866
                new double[]{0, 1});   // cos 1
        assertEquals(1.0, VectorMath.topKMean(chunks, job, 1), 1e-6);
        assertEquals(0.933, VectorMath.topKMean(chunks, job, 2), 1e-3);
        assertEquals(0.622, VectorMath.topKMean(chunks, job, 3), 1e-3);
    }

    @Test
    void topKAboveChunkCountUsesEveryChunk() {
        double[] job = {0, 1};
        List<double[]> chunks = List.of(new double[]{0, 1}, new double[]{1, 0});
        assertEquals(0.5, VectorMath.topKMean(chunks, job, 10), 1e-9);
    }

    @Test
    void singleChunkTopKIsJustThatChunk() {
        assertEquals(1.0, VectorMath.topKMean(List.of(new double[]{0, 1}), new double[]{0, 1}, 3), 1e-9);
    }

    @Test
    void topKOfNothingIsZero() {
        assertEquals(0.0, VectorMath.topKMean(List.of(), new double[]{1, 0}, 3), 1e-12);
        assertEquals(0.0, VectorMath.topKMean(null, new double[]{1, 0}, 3), 1e-12);
        assertEquals(0.0, VectorMath.topKMean(List.of(new double[]{1, 0}), null, 3), 1e-12);
    }

    @Test
    void topKSkipsNullChunks() {
        assertEquals(1.0, VectorMath.topKMean(Arrays.asList(null, new double[]{0, 1}), new double[]{0, 1}, 2), 1e-9);
    }

    @Test
    void meanPoolIsThePlainMeanCosine() {
        double[] job = {0, 1};
        List<double[]> chunks = List.of(new double[]{1, 0}, new double[]{0, 1});
        // Mean vector is (0.5, 0.5): cosine with (0,1) is 0.7071.
        assertEquals(0.7071, VectorMath.meanPool(chunks, job), 1e-3);
    }

    @Test
    void meanPoolOfNothingIsZero() {
        assertEquals(0.0, VectorMath.meanPool(List.of(), new double[]{1, 0}), 1e-12);
    }
}
