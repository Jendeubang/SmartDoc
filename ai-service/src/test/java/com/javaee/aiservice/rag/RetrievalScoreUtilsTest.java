package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetrievalScoreUtilsTest {

    @Test
    void convertsCosineDistanceToBoundedHigherIsBetterSimilarity() {
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(0.0d)).isEqualTo(1.0f);
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(1.0d)).isEqualTo(0.5f);
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(2.0d)).isEqualTo(0.0f);
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(0.1d))
                .isGreaterThan(RetrievalScoreUtils.cosineDistanceToSimilarity(0.8d));
    }

    @Test
    void clampsOutOfRangeDistancesAndDoesNotTreatMissingDistanceAsPerfectMatch() {
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(-1.0d)).isEqualTo(1.0f);
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(3.0d)).isEqualTo(0.0f);
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(Double.NaN)).isEqualTo(0.0f);
        assertThat(RetrievalScoreUtils.cosineDistanceToSimilarity(Double.POSITIVE_INFINITY)).isEqualTo(0.0f);
    }
}
