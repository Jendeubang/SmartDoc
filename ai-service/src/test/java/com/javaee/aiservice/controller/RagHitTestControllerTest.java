package com.javaee.aiservice.controller;

import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.faq.FaqLibraryService;
import com.javaee.aiservice.rag.PermissionAwareRagService;
import com.javaee.aiservice.service.HybridRoutingService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagHitTestControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void hitTestReturnsLocalScoreBreakdownAndFaqDirectHit() {
        RagController controller = new RagController();
        PermissionAwareRagService rag = mock(PermissionAwareRagService.class);
        DocumentServiceClient docs = mock(DocumentServiceClient.class);
        HybridRoutingService routing = mock(HybridRoutingService.class);
        FaqLibraryService faq = mock(FaqLibraryService.class);

        when(rag.normalizeKnowledgeBaseId("kb-sec")).thenReturn("kb-sec");
        when(docs.getKnowledgeBase("kb-sec")).thenReturn(Map.of("id", "kb-sec", "sensitivityLevel", "SENSITIVE"));
        when(docs.getDocument("doc-1")).thenReturn(Map.of("id", "doc-1", "title", "休假制度.docx"));
        when(routing.normalizeLevel("SENSITIVE")).thenReturn("SENSITIVE");
        when(routing.getConfig()).thenReturn(Map.of("localOnlyLevels", List.of("SENSITIVE", "RESTRICTED")));
        when(routing.requiresLocal(eq("SENSITIVE"), org.mockito.ArgumentMatchers.anyMap())).thenReturn(true);
        when(faq.findDirectHit("年假怎么休", List.of("kb-sec"))).thenReturn(
                new FaqLibraryService.FaqMatch("faq-1", "kb-sec", "年假怎么休", "年假怎么休", "提前3天申请", 0.96));
        when(rag.localHybridSearch(eq("年假怎么休"), anyInt(), eq("kb-sec"))).thenReturn(List.of(Map.of(
                "id", "doc-1_pc_0",
                "documentId", "doc-1",
                "content", "员工满1年享带薪年休假5天",
                "bm25Score", 0.42f,
                "similarity", 0.42f,
                "parentExpanded", true,
                "parentTitle", "第一章 年休假",
                "expandedKeywords", List.of("带薪年休假", "休假")
        )));

        ReflectionTestUtils.setField(controller, "permissionAwareRag", rag);
        ReflectionTestUtils.setField(controller, "documentServiceClient", docs);
        ReflectionTestUtils.setField(controller, "hybridRouting", routing);
        ReflectionTestUtils.setField(controller, "faqLibraryService", faq);

        var resp = controller.hitTest(Map.of("query", "年假怎么休", "knowledgeBaseId", "kb-sec", "topK", 5));
        assertThat(resp.getCode()).isEqualTo(200);
        Map<String, Object> data = resp.getData();
        assertThat(data.get("localOnly")).isEqualTo(true);
        assertThat((Map<String, Object>) data.get("faqDirectHit")).containsEntry("id", "faq-1");
        List<Map<String, Object>> hits = (List<Map<String, Object>>) data.get("hits");
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0)).containsEntry("title", "休假制度.docx").containsEntry("parentExpanded", true);
    }
}
