package com.javaee.aiservice.service;

import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.aiservice.rag.PermissionAwareRagService;
import com.javaee.aiservice.rag.Reranker;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MultiKbAndMentionScopeTest {

    @Test
    void maxSensitivityUpgradesMixedFederationToMostRestrictiveLevel() {
        assertThat(KbChatService.maxSensitivity("PUBLIC", "INTERNAL")).isEqualTo("INTERNAL");
        assertThat(KbChatService.maxSensitivity("INTERNAL", "SENSITIVE")).isEqualTo("SENSITIVE");
        assertThat(KbChatService.maxSensitivity("SENSITIVE", "PUBLIC")).isEqualTo("SENSITIVE");
        assertThat(KbChatService.maxSensitivity("PUBLIC", "RESTRICTED")).isEqualTo("RESTRICTED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mentionDocumentIdsStrictlyIntersectWithAuthorizedDocuments() {
        KnowledgeBase kb = mock(KnowledgeBase.class);
        DocumentServiceClient docClient = mock(DocumentServiceClient.class);
        when(docClient.getAccessibleDocumentIds()).thenReturn(List.of("doc-1", "doc-2"));
        when(kb.localHybridSearch(eq("年假"), anyInt(), anyMap())).thenReturn(List.of(
                Map.of("id", "doc-1_seg_0", "documentId", "doc-1", "content", "年假5天")
        ));

        PermissionAwareRagService rag = new PermissionAwareRagService(kb, docClient);
        // Request includes unauthorized doc-secret-999 -> must be stripped before reaching retrieval!
        List<Map<String, Object>> hits = rag.localHybridSearchMulti(
                "年假", 4, List.of("kb-hr", "kb-ops"), List.of("doc-1", "doc-secret-999"));

        assertThat(hits).hasSize(1);
        ArgumentCaptor<Map<String, Object>> filterCap = ArgumentCaptor.forClass(Map.class);
        verify(kb).localHybridSearch(eq("年假"), anyInt(), filterCap.capture());
        Map<String, Object> filters = filterCap.getValue();
        assertThat((Collection<String>) filters.get("__allowedDocumentIds")).containsExactly("doc-1");
        assertThat((Collection<String>) filters.get("__allowedKnowledgeBaseIds")).containsExactlyInAnyOrder("kb-hr", "kb-ops");
    }
}
