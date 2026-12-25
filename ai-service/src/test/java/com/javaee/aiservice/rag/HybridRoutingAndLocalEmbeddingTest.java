package com.javaee.aiservice.rag;

import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.aiservice.service.KbChatService;
import com.javaee.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HybridRoutingAndLocalEmbeddingTest {

    @Test
    void rejectsCloudEndpointsAsLocalRoutingTargets() {
        assertThat(HybridRoutingService.isLocalEndpoint("http://host.docker.internal:11434")).isTrue();
        assertThat(HybridRoutingService.isLocalEndpoint("http://127.0.0.1:11434")).isTrue();
        assertThat(HybridRoutingService.isLocalEndpoint("http://192.168.1.20:11434")).isTrue();
        assertThat(HybridRoutingService.isLocalEndpoint("http://10.0.0.5:11434")).isTrue();
        assertThat(HybridRoutingService.isLocalEndpoint("http://172.18.0.5:11434")).isTrue();
        assertThat(HybridRoutingService.isLocalEndpoint("http://ollama:11434")).isTrue();

        assertThat(HybridRoutingService.isLocalEndpoint("https://api.deepseek.com")).isFalse();
        assertThat(HybridRoutingService.isLocalEndpoint("https://dashscope.aliyuncs.com")).isFalse();
        assertThat(HybridRoutingService.isLocalEndpoint("https://api.openai.com/v1")).isFalse();
        assertThat(HybridRoutingService.isLocalEndpoint("ftp://localhost:11434")).isFalse();
    }

    @Test
    void localEmbeddingServiceParsesOllamaV2EmbedResponseAndNeverCallsCloud() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of(
                "cloud_enabled", 1,
                "cloud_allowed_max_level", "INTERNAL",
                "local_chat_model", "qwen2.5:3b",
                "local_chat_base_url", "http://127.0.0.1:11434",
                "local_embedding_model", "qwen2.5:3b",
                "local_embedding_base_url", "http://127.0.0.1:11434",
                "local_embedding_required", 0
        )));
        HybridRoutingService routing = new HybridRoutingService(jdbc);
        RestTemplate rest = mock(RestTemplate.class);
        when(rest.postForEntity(eq("http://127.0.0.1:11434/api/embed"), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"embeddings\":[[0.25, 0.5, 0.75]]}"));

        LocalEmbeddingService service = new LocalEmbeddingService(routing, rest);
        float[] vec = service.embed("核心工艺参数");
        assertThat(vec).containsExactly(0.25f, 0.5f, 0.75f);
    }

    @Test
    void hnswSeparatesCloudAndLocalVectorSpacesWithDifferentDimensions() {
        HnswIndexManager hnsw = new HnswIndexManager(8, 50, 32, 100);
        // Cloud 4D vector
        assertThat(hnsw.upsert("cloud-seg-1", new float[]{1f, 0f, 0f, 0f},
                Map.of("documentId", "doc-cloud", "knowledgeBaseId", "kb-1", "vectorSpace", "cloud"))).isTrue();
        // Local 3D vector (different dimensions in same KB after upgrade)
        assertThat(hnsw.upsert("local-seg-1", new float[]{0f, 1f, 0f},
                Map.of("documentId", "doc-local", "knowledgeBaseId", "kb-1", "vectorSpace", "local"))).isTrue();

        var localHits = hnsw.searchInSpace(new float[]{0f, 1f, 0f}, 5,
                Map.of("knowledgeBaseId", "kb-1", PermissionAwareRagService.ALLOWED_DOCUMENT_IDS_FILTER, Set.of("doc-local")),
                "local");
        assertThat(localHits).isPresent();
        assertThat(localHits.get()).hasSize(1);
        assertThat(localHits.get().get(0).get("id")).isEqualTo("local-seg-1");

        // Purging cloud vectors leaves local vectors intact
        int purged = hnsw.removeByKnowledgeBase("kb-1", "cloud");
        assertThat(purged).isEqualTo(1);
        assertThat(hnsw.contains("cloud-seg-1")).isFalse();
        assertThat(hnsw.contains("local-seg-1")).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void sensitiveIndexingUsesLocalEmbeddingAndNeverCallsCloudVectorStore() {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> valOps = mock(ValueOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        when(redis.opsForHash()).thenReturn(hashOps);

        VectorStore vectorStore = mock(VectorStore.class);
        DocumentSegmenter segmenter = mock(DocumentSegmenter.class);
        when(segmenter.segment(anyString(), anyString(), any())).thenReturn(List.of());
        LocalEmbeddingService localEmb = mock(LocalEmbeddingService.class);
        when(localEmb.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f, 0.3f});

        KnowledgeBase kb = new KnowledgeBase();
        ReflectionTestUtils.setField(kb, "redisTemplate", redis);
        ReflectionTestUtils.setField(kb, "vectorStore", vectorStore);
        ReflectionTestUtils.setField(kb, "documentSegmenter", segmenter);
        ReflectionTestUtils.setField(kb, "localEmbeddingService", localEmb);

        Map<String, Object> meta = new HashMap<>();
        meta.put("knowledgeBaseId", "kb-secret");
        meta.put("sensitivityLevel", "RESTRICTED");
        meta.put("localOnly", true);

        kb.addDocumentWithSegment("doc-secret-1", "绝密财务预算方案", meta, DocumentSegmenter.StrategyType.AUTO);

        verify(localEmb).embed("绝密财务预算方案");
        verify(vectorStore).storeLocal(eq("doc-secret-1"), eq("绝密财务预算方案"), any(), any(float[].class));
        verify(vectorStore, never()).store(anyString(), anyString(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sensitiveIndexingFallsBackToLocalBm25WithoutCloudWhenLocalServerIsChatOnly() {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> valOps = mock(ValueOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        when(redis.opsForHash()).thenReturn(hashOps);

        VectorStore vectorStore = mock(VectorStore.class);
        DocumentSegmenter segmenter = mock(DocumentSegmenter.class);
        when(segmenter.segment(anyString(), anyString(), any())).thenReturn(List.of());
        LocalEmbeddingService localEmb = mock(LocalEmbeddingService.class);
        when(localEmb.isStrictRequired()).thenReturn(false);
        when(localEmb.embed(anyString())).thenThrow(new BusinessException("This server does not support embeddings"));

        KnowledgeBase kb = new KnowledgeBase();
        ReflectionTestUtils.setField(kb, "redisTemplate", redis);
        ReflectionTestUtils.setField(kb, "vectorStore", vectorStore);
        ReflectionTestUtils.setField(kb, "documentSegmenter", segmenter);
        ReflectionTestUtils.setField(kb, "localEmbeddingService", localEmb);

        Map<String, Object> meta = new HashMap<>();
        meta.put("knowledgeBaseId", "kb-secret");
        meta.put("sensitivityLevel", "SENSITIVE");
        meta.put("localOnly", true);

        kb.addDocumentWithSegment("doc-secret-2", "本地 qwen2.5:3b 涉密测试文档", meta, DocumentSegmenter.StrategyType.AUTO);

        verify(vectorStore, never()).store(anyString(), anyString(), any());
        verify(vectorStore, never()).storeLocal(anyString(), anyString(), any(), any());
    }

    @Test
    void kbChatBlocksSensitiveKnowledgeBaseUntilReindexCompletes() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PermissionAwareRagService rag = mock(PermissionAwareRagService.class);
        DocumentServiceClient docs = mock(DocumentServiceClient.class);
        ChatService chat = mock(ChatService.class);
        HybridRoutingService routing = new HybridRoutingService(jdbc);
        when(docs.getKnowledgeBase("kb-sec")).thenReturn(Map.of(
                "id", "kb-sec",
                "sensitivityLevel", "SENSITIVE",
                "reindexRequired", true
        ));

        KbChatService service = new KbChatService(jdbc, rag, docs, routing, chat);
        assertThatThrownBy(() -> service.ask(Map.of("question", "查看机密参数", "knowledgeBaseId", "kb-sec"), 1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("重建索引");
        verify(chat, never()).callChatApi(anyString());
    }
}
