package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RerankerScoreTest {

    @Test
    void disabledRerankKeepsRetrievalOrderInsteadOfUsingKeywordHeuristic() {
        Reranker reranker = new Reranker();
        ReflectionTestUtils.setField(reranker, "rerankEnabled", false);
        ReflectionTestUtils.setField(reranker, "apiKey", "");
        List<Map<String, Object>> candidates = List.of(
                candidate("semantic-closest", "带薪休假制度：入职满一年可休五天。", 0.96f),
                candidate("keyword-only", "年假年假年假年假年假年假年假年假年假年假", 0.55f),
                candidate("keyword-lower-score", "年假制度说明", 0.30f)
        );

        List<Map<String, Object>> results = reranker.rerank(
                "年假", candidates, Reranker.RerankStrategy.HYBRID, 3);

        assertThat(results).extracting(item -> item.get("id"))
                .containsExactly("semantic-closest", "keyword-only", "keyword-lower-score");
        assertThat(results).allSatisfy(item -> {
            assertThat(item.get("rerankProvider")).isEqualTo("disabled");
            assertThat(item).doesNotContainKey("rerankScore");
            assertThat(item.get("finalScore")).isEqualTo(item.get("retrievalScore"));
        });
    }

    @Test
    void fallbackRankingUsesRrfRetrievalScoreInsteadOfDisplaySimilarity() {
        Reranker reranker = new Reranker();
        ReflectionTestUtils.setField(reranker, "rerankEnabled", false);
        Map<String, Object> first = candidate("first", "内容一", 0.96f);
        first.put("retrievalScore", 0.01620f);
        Map<String, Object> second = candidate("second", "内容二", 0.55f);
        second.put("retrievalScore", 0.01590f);

        List<Map<String, Object>> results = reranker.rerank(
                "问题", List.of(first, second), Reranker.RerankStrategy.HYBRID, 2);

        assertThat(results).extracting(item -> item.get("id")).containsExactly("first", "second");
        assertThat(results.get(0).get("finalScore")).isEqualTo(0.01620f);
        assertThat(results.get(0).get("similarity")).isEqualTo(0.96f);
        assertThat(results.get(1).get("finalScore")).isEqualTo(0.01590f);
    }

    @Test
    void missingExternalCredentialKeepsRetrievalOrderForBothSemanticStrategies() {
        Reranker reranker = new Reranker();
        ReflectionTestUtils.setField(reranker, "rerankEnabled", true);
        ReflectionTestUtils.setField(reranker, "apiKey", "");
        List<Map<String, Object>> candidates = List.of(
                candidate("first", "带薪休假制度", 0.91f),
                candidate("second", "年假年假年假年假年假", 0.42f)
        );

        for (Reranker.RerankStrategy strategy : List.of(
                Reranker.RerankStrategy.HYBRID, Reranker.RerankStrategy.CROSS_ENCODER)) {
            List<Map<String, Object>> results = reranker.rerank("年假", candidates, strategy, 2);

            assertThat(results).extracting(item -> item.get("id")).containsExactly("first", "second");
            assertThat(results).allSatisfy(item ->
                    assertThat(item.get("rerankProvider")).isEqualTo("unavailable"));
        }
    }

    private Map<String, Object> candidate(String id, String content, float similarity) {
        Map<String, Object> candidate = new HashMap<>();
        candidate.put("id", id);
        candidate.put("content", content);
        candidate.put("similarity", similarity);
        candidate.put("retrievalScore", similarity);
        return candidate;
    }
}
