package com.javaee.aiservice.feedback;

import com.javaee.aiservice.agent.KnowledgeIndexAgent;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.aiservice.wecom.WeComMessageSender;
import com.javaee.aiservice.wecom.WeComNotifyService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QaFeedbackAndWeComNotifyTest {

    @Test
    @SuppressWarnings("unchecked")
    void promoteToFaqCreatesMarkdownDocumentAndIndexesWithLocalOnlyForSensitiveKb() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("FROM qa_feedback WHERE id=?"), eq("fb-1"))).thenReturn(List.of(Map.of(
                "id", "fb-1",
                "knowledge_base_id", "kb-secret",
                "question", "核心配方的保存温度是多少？",
                "correction", "核心配方需恒温 18℃ 保存。"
        )));

        DocumentServiceClient docs = mock(DocumentServiceClient.class);
        when(docs.getKnowledgeBase("kb-secret")).thenReturn(Map.of(
                "id", "kb-secret",
                "sensitivityLevel", "SENSITIVE"
        ));
        when(docs.createDocument(any())).thenReturn(Map.of("id", "doc-faq-1"));

        KnowledgeIndexAgent indexAgent = mock(KnowledgeIndexAgent.class);
        when(indexAgent.indexDocumentAsync(eq("doc-faq-1"), anyString(), any()))
                .thenReturn(Map.of("jobId", "job-faq-1"));

        HybridRoutingService routing = new HybridRoutingService(jdbc);
        QaFeedbackService service = new QaFeedbackService(jdbc, docs, indexAgent, routing);

        Map<String, Object> result = service.promoteToFaq("fb-1", Map.of(), 1L);

        assertThat(result.get("documentId")).isEqualTo("doc-faq-1");
        assertThat(result.get("localOnly")).isEqualTo(true);

        ArgumentCaptor<Map<String, Object>> metaCaptor = ArgumentCaptor.forClass(Map.class);
        verify(indexAgent).indexDocumentAsync(eq("doc-faq-1"), contains("核心配方需恒温 18℃ 保存"), metaCaptor.capture());
        assertThat(metaCaptor.getValue().get("localOnly")).isEqualTo(true);
        assertThat(metaCaptor.getValue().get("sensitivityLevel")).isEqualTo("SENSITIVE");
    }

    @Test
    void wecomExpiryScanClassifiesThreeTiersAndDeduplicatesSameDayAlerts() {
        LocalDate today = LocalDate.of(2026, 12, 24);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("FROM document_governance"), any(Date.class))).thenReturn(List.of(
                Map.of("document_id", "doc-expired", "doc_no", "SOP-001", "doc_version", "A/1",
                        "effective_to", Date.valueOf(today.minusDays(2)), "title", "已过期制度",
                        "owner_wecom_id", "zhangsan", "owner_status", 1),
                Map.of("document_id", "doc-urgent", "doc_no", "SOP-002", "doc_version", "A/0",
                        "effective_to", Date.valueOf(today.plusDays(5)), "title", "紧急临期规程",
                        "owner_wecom_id", "lisi", "owner_status", 1),
                Map.of("document_id", "doc-warn", "doc_no", "SOP-003", "doc_version", "B/0",
                        "effective_to", Date.valueOf(today.plusDays(20)), "title", "常规临期手册",
                        "owner_wecom_id", "wangwu", "owner_status", 1)
        ));

        WeComMessageSender sender = mock(WeComMessageSender.class);
        when(sender.sendMarkdown(any(), anyString())).thenReturn(true);

        WeComNotifyService notify = new WeComNotifyService(jdbc, null, sender);

        Map<String, Object> firstRun = notify.scanExpiringDocuments(today);
        assertThat(firstRun.get("expired")).isEqualTo(1);
        assertThat(firstRun.get("urgent")).isEqualTo(1);
        assertThat(firstRun.get("warning")).isEqualTo(1);
        assertThat(firstRun.get("dispatched")).isEqualTo(3);
        verify(sender, times(3)).sendMarkdown(any(), anyString());

        // Same-day repeat scan must deduplicate all 3 alerts
        Map<String, Object> secondRun = notify.scanExpiringDocuments(today);
        assertThat(secondRun.get("dispatched")).isEqualTo(0);
        verify(sender, times(3)).sendMarkdown(any(), anyString());
    }
}
