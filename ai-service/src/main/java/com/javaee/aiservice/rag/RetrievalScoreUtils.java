package com.javaee.aiservice.rag;

/**
 * Normalizes vector-backend scores before they enter reranking or answer synthesis.
 */
public final class RetrievalScoreUtils {

    private RetrievalScoreUtils() {
    }

    /**
     * Converts cosine distance in [0, 2] to a bounded similarity where larger values are better.
     * Missing or non-finite distances are treated as unrelated instead of as a perfect match.
     */
    public static float cosineDistanceToSimilarity(double distance) {
        if (!Double.isFinite(distance)) {
            return 0.0f;
        }
        return (float) Math.max(0.0d, Math.min(1.0d, 1.0d - distance / 2.0d));
    }
}
