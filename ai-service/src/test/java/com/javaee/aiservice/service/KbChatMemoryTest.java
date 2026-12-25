package com.javaee.aiservice.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KbChatMemoryTest {

    @Test
    void buildsTrueMultiTurnMessagesArrayPreservingContextOrder() {
        List<Map<String, Object>> history = List.of(
                Map.of("role", "user", "content", "我的岗位是 AI 应用开发实习生"),
                Map.of("role", "assistant", "content", "好的，已记住你的岗位是 AI 应用开发实习生。"),
                Map.of("role", "user", "content", "第一周我做了环境搭建和 RAG 学习"),
                Map.of("role", "assistant", "content", "已记录第一周工作内容。")
        );

        List<Map<String, String>> msgs = KbChatService.buildMultiTurnMessages(history, "请帮我总结我刚才提到的岗位和第一周工作");

        assertThat(msgs).hasSize(6);
        assertThat(msgs.get(0).get("role")).isEqualTo("system");
        assertThat(msgs.get(1)).containsEntry("role", "user").containsEntry("content", "我的岗位是 AI 应用开发实习生");
        assertThat(msgs.get(2)).containsEntry("role", "assistant");
        assertThat(msgs.get(3)).containsEntry("role", "user");
        assertThat(msgs.get(4)).containsEntry("role", "assistant");
        assertThat(msgs.get(5)).containsEntry("role", "user").containsEntry("content", "请帮我总结我刚才提到的岗位和第一周工作");
    }

    @Test
    void respondsWarmlyToWorkplaceGreetingsWithoutDumpingTechnicalDocs() {
        assertThat(KbChatService.trySmallTalkReply("你好")).contains("企业智能助手");
        assertThat(KbChatService.trySmallTalkReply("谢谢！")).contains("不客气");
        assertThat(KbChatService.trySmallTalkReply("报销标准是多少")).isNull();
    }
}
