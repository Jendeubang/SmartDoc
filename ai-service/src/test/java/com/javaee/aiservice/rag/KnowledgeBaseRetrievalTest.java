package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeBaseRetrievalTest {

    @Test
    void bm25MatchesChineseWithoutSpacesAndPreservesDocumentMetadata() {
        KnowledgeBase knowledgeBase = new KnowledgeBase();
        Map<String, Object> firstMetadata = new HashMap<>();
        firstMetadata.put("documentId", "doc-1");
        firstMetadata.put("knowledgeBaseId", "default");
        firstMetadata.put("documentTitle", "员工假期制度");
        Map<String, Object> secondMetadata = new HashMap<>();
        secondMetadata.put("documentId", "doc-2");
        secondMetadata.put("knowledgeBaseId", "default");
        secondMetadata.put("documentTitle", "财务报销制度");
        ReflectionTestUtils.invokeMethod(knowledgeBase, "indexText", "segment:doc-1_fixed_0",
                "doc-1_fixed_0", "员工入职满一年可享受5天年假", firstMetadata);
        ReflectionTestUtils.invokeMethod(knowledgeBase, "indexText", "segment:doc-2_fixed_0",
                "doc-2_fixed_0", "采购报销需要提供发票", secondMetadata);

        List<Map<String, Object>> results = ReflectionTestUtils.invokeMethod(knowledgeBase, "bm25Search",
                "年假有多少天", 5,
                Map.of("knowledgeBaseId", "default",
                        PermissionAwareRagService.ALLOWED_DOCUMENT_IDS_FILTER, Set.of("doc-1")));

        assertThat(results).hasSize(1);
        Map<String, Object> hit = results.get(0);
        assertThat(hit.get("id")).isEqualTo("doc-1_fixed_0");
        assertThat(hit.get("documentId")).isEqualTo("doc-1");
        assertThat(hit.get("documentTitle")).isEqualTo("员工假期制度");
        assertThat(((Number) hit.get("bm25Score")).floatValue()).isGreaterThan(0.0f);
        assertThat(hit.get("similarity")).isEqualTo(hit.get("bm25Score"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void adjacentChunksAreContextOnlyAndDoNotIncreaseMatchedResultCount() {
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        HashOperations<String, Object, Object> hashOperations = mock(HashOperations.class);
        ValueOperations<String, Object> valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(hashOperations.entries("metadata:doc-1_chapter_1"))
                .thenReturn(Map.<Object, Object>of("prevChunkId", "doc-1_chapter_0",
                        "nextChunkId", "doc-1_chapter_2"));
        when(valueOperations.get("segment:doc-1_chapter_0")).thenReturn("前一个段落");
        when(valueOperations.get("segment:doc-1_chapter_2")).thenReturn("后一个段落");
        KnowledgeBase knowledgeBase = new KnowledgeBase();
        ReflectionTestUtils.setField(knowledgeBase, "redisTemplate", redisTemplate);

        Map<String, Object> primary = new HashMap<>();
        primary.put("id", "doc-1_chapter_1");
        primary.put("documentId", "doc-1");
        primary.put("documentTitle", "员工手册");
        primary.put("content", "命中的段落");
        primary.put("retrievalScore", 0.91f);
        primary.put("similarity", 0.91f);
        List<Map<String, Object>> input = new ArrayList<>();
        input.add(primary);

        List<Map<String, Object>> results = ReflectionTestUtils.invokeMethod(
                knowledgeBase, "bridgeContext", input);

        assertThat(results).hasSize(1);
        Map<String, Object> enriched = results.get(0);
        assertThat(enriched.get("id")).isEqualTo("doc-1_chapter_1");
        assertThat(enriched.get("similarity")).isEqualTo(0.91f);
        assertThat(primary).doesNotContainKey("contextChunks");
        List<Map<String, Object>> contextChunks = (List<Map<String, Object>>) enriched.get("contextChunks");
        assertThat(contextChunks).hasSize(2);
        assertThat(contextChunks).extracting(item -> item.get("id"))
                .containsExactly("doc-1_chapter_0", "doc-1_chapter_2");
        assertThat(contextChunks).allSatisfy(item -> {
            assertThat(item.get("documentId")).isEqualTo("doc-1");
            assertThat(item.get("isContextOnly")).isEqualTo(true);
            assertThat(item.get("source")).isEqualTo("context");
            assertThat(item).doesNotContainKeys("similarity", "retrievalScore");
        });
        assertThat(contextChunks).extracting(item -> item.get("content"))
                .containsExactly("前一个段落", "后一个段落");
    }
}
