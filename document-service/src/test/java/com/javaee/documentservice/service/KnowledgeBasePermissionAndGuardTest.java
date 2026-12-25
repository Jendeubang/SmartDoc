package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeBasePermissionAndGuardTest {

    @Test
    void blocksUpgradingKnowledgeBaseToSensitiveWhenLocalEmbeddingPointsToPublicCloud() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of(
                "local_embedding_model", "qwen2.5:3b",
                "local_embedding_base_url", "https://dashscope.aliyuncs.com/compatible-mode",
                "local_chat_base_url", "http://host.docker.internal:11434"
        )));
        KnowledgeBaseService service = new KnowledgeBaseService(jdbc);

        assertThatThrownBy(() -> service.assertLocalEmbeddingConfiguredForSensitive("SENSITIVE"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("内网向量服务地址");
    }

    @Test
    void allowsSensitiveKnowledgeBaseWhenLocalOllamaEmbeddingIsConfigured() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(Map.of(
                "local_embedding_model", "qwen2.5:3b",
                "local_embedding_base_url", "http://host.docker.internal:11434",
                "local_chat_base_url", "http://host.docker.internal:11434"
        )));
        KnowledgeBaseService service = new KnowledgeBaseService(jdbc);

        service.assertLocalEmbeddingConfiguredForSensitive("RESTRICTED");
        assertThat(KnowledgeBaseService.isLocalEndpointUrl("http://host.docker.internal:11434")).isTrue();
        assertThat(KnowledgeBaseService.isLocalEndpointUrl("https://api.openai.com")).isFalse();
    }
}
