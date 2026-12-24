package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RrfFusionTest {

    @Test
    void fusesByWeightedRanksAndKeepsDiagnosticsAndMetadata() {
        List<Map<String, Object>> vectorResults = List.of(
                vector("a", 0.92f, "A 内容"),
                vector("b", 0.80f, "B 内容"),
                vector("c", 0.70f, "C 内容")
        );
        List<Map<String, Object>> bm25Results = List.of(
                bm25("b", 0.91f, "doc-b", "B 内容"),
                bm25("d", 0.63f, "doc-d", "D 内容"),
                bm25("a", 0.42f, "doc-a", "A 内容")
        );

        List<Map<String, Object>> fused = RrfFusion.fuse(vectorResults, bm25Results, 4);

        assertThat(fused).extracting(item -> item.get("id")).containsExactly("b", "a", "c", "d");
        assertThat(fused).extracting(item -> item.get("source"))
                .containsExactly("hybrid", "hybrid", "vector", "bm25");
        assertThat(fused.get(0).get("vectorRank")).isEqualTo(2);
        assertThat(fused.get(0).get("bm25Rank")).isEqualTo(1);
        assertThat(fused.get(2).get("bm25Rank")).isEqualTo(0);
        assertThat(fused.get(3).get("vectorRank")).isEqualTo(0);
        assertThat(fused.get(3).get("documentId")).isEqualTo("doc-d");
        assertThat(fused.get(3).get("content")).isEqualTo("D 内容");

        float expectedBest = (float) (RrfFusion.VECTOR_WEIGHT / (RrfFusion.RANK_CONSTANT + 2)
                + RrfFusion.BM25_WEIGHT / (RrfFusion.RANK_CONSTANT + 1));
        assertThat(((Number) fused.get(0).get("retrievalScore")).floatValue()).isCloseTo(expectedBest, within(0.000001f));
        assertThat(fused.get(0).get("similarity")).isEqualTo(0.80f);
        assertThat(fused.get(3).get("similarity")).isEqualTo(0.63f);
    }

    @Test
    void skipsDuplicateIdsWithinARouteAndAppliesTopKAfterFusion() {
        List<Map<String, Object>> vectorResults = List.of(
                vector("a", 0.90f, "A"),
                vector("a", 0.80f, "A duplicate"),
                vector("b", 0.70f, "B")
        );
        List<Map<String, Object>> bm25Results = List.of(bm25("a", 0.5f, "doc-a", "A"));

        List<Map<String, Object>> fused = RrfFusion.fuse(vectorResults, bm25Results, 2);

        assertThat(fused).extracting(item -> item.get("id")).containsExactly("a", "b");
        assertThat(fused.get(1).get("vectorRank")).isEqualTo(2);
        assertThat(RrfFusion.fuse(vectorResults, bm25Results, 0)).isEmpty();
        assertThat(RrfFusion.fuse(List.of(), List.of(), 3)).isEmpty();
    }

    private Map<String, Object> vector(String id, float similarity, String content) {
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("id", id);
        candidate.put("content", content);
        candidate.put("vectorSimilarity", similarity);
        candidate.put("similarity", similarity);
        return candidate;
    }

    private Map<String, Object> bm25(String id, float score, String documentId, String content) {
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("id", id);
        candidate.put("content", content);
        candidate.put("documentId", documentId);
        candidate.put("bm25Score", score);
        candidate.put("similarity", score);
        return candidate;
    }
}
