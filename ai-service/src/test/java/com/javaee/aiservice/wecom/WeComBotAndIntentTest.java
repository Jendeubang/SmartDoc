package com.javaee.aiservice.wecom;

import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.service.KbChatService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WeComBotAndIntentTest {

    @Test
    void intentRouterSeparatesChitchatFeedbackCommandsAndRagQueries() {
        WeComIntentRouter router = new WeComIntentRouter();

        assertThat(router.classify("@知识助手 你好！").type()).isEqualTo(WeComIntentRouter.IntentType.CHITCHAT);
        assertThat(router.classify("/help").type()).isEqualTo(WeComIntentRouter.IntentType.COMMAND);

        var switchKb = router.classify("/kb kb-finance");
        assertThat(switchKb.type()).isEqualTo(WeComIntentRouter.IntentType.COMMAND);
        assertThat(switchKb.argument()).isEqualTo("kb-finance");

        var spacesCmd = router.classify("/spaces");
        assertThat(spacesCmd.type()).isEqualTo(WeComIntentRouter.IntentType.COMMAND);
        assertThat(spacesCmd.payload()).isEqualTo("list_kbs");

        var fbNeg = router.classify("纠偏：报销标准已调整为每天 300 元");
        assertThat(fbNeg.type()).isEqualTo(WeComIntentRouter.IntentType.FEEDBACK_NEGATIVE);
        assertThat(fbNeg.payload()).isEqualTo("报销标准已调整为每天 300 元");

        var fbNegQuick = router.classify("没解决");
        assertThat(fbNegQuick.type()).isEqualTo(WeComIntentRouter.IntentType.FEEDBACK_NEGATIVE);

        assertThat(router.classify("点赞").type()).isEqualTo(WeComIntentRouter.IntentType.FEEDBACK_POSITIVE);
        assertThat(router.classify("有帮助").type()).isEqualTo(WeComIntentRouter.IntentType.FEEDBACK_POSITIVE);

        var rag = router.classify("@知识助手 新员工年假怎么计算？");
        assertThat(rag.type()).isEqualTo(WeComIntentRouter.IntentType.RAG_QUERY);
        assertThat(rag.payload()).isEqualTo("新员工年假怎么计算？");
    }

    @Test
    @SuppressWarnings("unchecked")
    void botBlocksOffboardedEmployeeWith403WithoutCallingRagOrLlm() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("SELECT id, role, status FROM `user`"), any(RowMapper.class), eq("departed_emp")))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getLong("id")).thenReturn(99L);
                    when(rs.getString("role")).thenReturn("user");
                    when(rs.getInt("status")).thenReturn(0);
                    return List.of(rm.mapRow(rs, 0));
                });

        WeComMessageSender sender = mock(WeComMessageSender.class);
        KbChatService kbChat = mock(KbChatService.class);
        DocumentServiceClient docClient = mock(DocumentServiceClient.class);

        WeComBotService bot = new WeComBotService(jdbc, null, new WeComIntentRouter(), sender, kbChat, docClient);
        Map<String, Object> result = bot.processMessage("departed_emp", "direct", "查看薪酬制度", "default", false);

        assertThat(result.get("status")).isEqualTo("forbidden");
        assertThat(result.get("httpStatus")).isEqualTo(403);
        assertThat(String.valueOf(result.get("reply"))).contains("离职");
        verify(kbChat, never()).ask(any(), any());
    }

    @Test
    void messageSplitterChunksLongMarkdownRepliesCleanly() {
        String longText = "第一段内容\n".repeat(400);
        List<String> chunks = WeComMessageSender.splitChunks(longText, 500);
        assertThat(chunks.size()).isGreaterThan(1);
        assertThat(chunks).allSatisfy(c -> assertThat(c.length()).isLessThanOrEqualTo(500));
    }

    @Test
    void groupWebhookRejectsUntrustedNonWeComUrlsAndDeliversOfficialWebhook() {
        org.springframework.web.client.RestTemplate rest = mock(org.springframework.web.client.RestTemplate.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WeComMessageSender sender = new WeComMessageSender(jdbc, null, rest);

        WeComMessageSender.WebhookResult blocked = sender.sendGroupWebhookMarkdown("https://evil.example.com/hook", "test");
        assertThat(blocked.delivered()).isFalse();
        assertThat(blocked.errmsg()).contains("qyapi.weixin.qq.com");

        when(rest.postForEntity(eq("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=demo-key"), any(), eq(String.class)))
                .thenReturn(org.springframework.http.ResponseEntity.ok("{\"errcode\":0,\"errmsg\":\"ok\"}"));
        WeComMessageSender.WebhookResult ok = sender.sendGroupWebhookMarkdown(
                "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=demo-key", "**SmartDoc 连通测试**");
        assertThat(ok.delivered()).isTrue();
        assertThat(ok.errcode()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void botDefaultsToAllAuthorizedKbsForRagWithoutLockingSingleKb() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("SELECT id, role, status FROM `user`"), any(RowMapper.class), eq("YeZhenBang")))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getLong("id")).thenReturn(13L);
                    when(rs.getString("role")).thenReturn("user");
                    when(rs.getInt("status")).thenReturn(1);
                    return List.of(rm.mapRow(rs, 0));
                });
        when(jdbc.query(contains("SELECT knowledge_base_id FROM wecom_bot_session"), any(RowMapper.class), eq("YeZhenBang"), eq("grp-test")))
                .thenReturn(List.of());
        when(jdbc.query(contains("SELECT conversation_id FROM wecom_bot_session"), any(RowMapper.class), eq("YeZhenBang"), eq("grp-test")))
                .thenReturn(List.of());

        WeComMessageSender sender = mock(WeComMessageSender.class);
        KbChatService kbChat = mock(KbChatService.class);
        DocumentServiceClient docClient = mock(DocumentServiceClient.class);
        when(docClient.runAsUser(eq(13L), eq("user"), any(java.util.function.Supplier.class)))
                .thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(2)).get());

        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> captured = new java.util.concurrent.atomic.AtomicReference<>();
        when(kbChat.askWithStream(any(), eq(13L), any())).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return Map.of(
                    "answer", "根据《BB-PRO-001》：开班、换模、换料等 8 种情况须做首件检验。",
                    "conversationId", "conv-1",
                    "traceId", "t-1",
                    "provider", "faq-direct"
            );
        });

        WeComBotService bot = new WeComBotService(jdbc, null, new WeComIntentRouter(), sender, kbChat, docClient);
        Map<String, Object> result = bot.processMessage("YeZhenBang", "grp-test", "首件检验的触发条件有哪些", null, false);

        assertThat(captured.get()).containsEntry("knowledgeBaseId", WeComBotService.ALL_KB_SCOPE);
        assertThat(result).containsEntry("knowledgeBaseId", WeComBotService.ALL_KB_SCOPE);
        assertThat(result).containsEntry("provider", "faq-direct");
    }

    @Test
    @SuppressWarnings("unchecked")
    void botAllowsSwitchingBackToAllAuthorizedKbsViaKbAllCommand() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("SELECT id, role, status FROM `user`"), any(RowMapper.class), eq("YeZhenBang")))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getLong("id")).thenReturn(13L);
                    when(rs.getString("role")).thenReturn("user");
                    when(rs.getInt("status")).thenReturn(1);
                    return List.of(rm.mapRow(rs, 0));
                });

        WeComMessageSender sender = mock(WeComMessageSender.class);
        KbChatService kbChat = mock(KbChatService.class);
        DocumentServiceClient docClient = mock(DocumentServiceClient.class);

        WeComBotService bot = new WeComBotService(jdbc, null, new WeComIntentRouter(), sender, kbChat, docClient);
        Map<String, Object> result = bot.processMessage("YeZhenBang", "grp-test", "/kb all", null, false);

        assertThat(String.valueOf(result.get("reply"))).contains("联合检索");
        verify(jdbc).update(contains("wecom_bot_session"), eq("YeZhenBang"), eq("grp-test"), eq(null), eq(WeComBotService.ALL_KB_SCOPE));
    }
}
