package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VectorStoreScoreTest {

    @Test
    void redisFallbackExposesHigherSimilarityForCloserDocuments() {
        org.springframework.ai.vectorstore.VectorStore redisVectorStore =
                mock(org.springframework.ai.vectorstore.VectorStore.class);
        when(redisVectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("closest", "closest content", Map.of("distance", 0.04d)),
                new Document("farther", "farther content", Map.of("distance", 0.8d)),
                new Document("missing-distance", "unknown distance", Map.of())
        ));
        VectorStore vectorStore = new VectorStore(redisVectorStore);

        List<Map<String, Object>> results = vectorStore.search("test query", 3, Map.of());

        assertThat(results).extracting(item -> item.get("id"))
                .containsExactly("closest", "farther", "missing-distance");
        assertThat(((Number) results.get(0).get("similarity")).floatValue()).isCloseTo(0.98f, within(0.0001f));
        assertThat(((Number) results.get(1).get("similarity")).floatValue()).isCloseTo(0.6f, within(0.0001f));
        assertThat(((Number) results.get(2).get("similarity")).floatValue()).isEqualTo(0.0f);
        assertThat(results.get(0).get("distance")).isEqualTo(0.04d);
        assertThat(results).allSatisfy(item ->
                assertThat(item.get("vectorSimilarity")).isEqualTo(item.get("similarity")));
    }
}
