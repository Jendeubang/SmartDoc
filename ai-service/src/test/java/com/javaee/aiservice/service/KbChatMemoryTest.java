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

    @Test
    void treatsCitedPartialAnswersAsHitsWhileKeepingTrueRefusalsAsBlindspots() {
        String partialCited = "批量不合格品处理结论：现有资料已明确主要流程，仅现场停机条件未查到。\n\n"
                + "已确认流程：\n"
                + "1. 立即停机并上报 [6]。\n"
                + "2. 标识与隔离：贴红色标签移入不合格品区 [2]。\n"
                + "3. MRB评审：由质量、生产、工程、采购组成MRB [2]。\n"
                + "4. 记录保存不少于3年 [4]。";

        assertThat(KbChatService.isNoHitAnswer(partialCited)).isFalse();
        assertThat(KbChatService.isNoHitAnswer("目前公司资料中暂未查到关于出差住宿报销上限的相关信息。")).isTrue();
        assertThat(KbChatService.isNoHitAnswer("暂未查到相关资料。")).isTrue();
        assertThat(KbChatService.isNoHitAnswer("   ")).isTrue();
        assertThat(KbChatService.isNoHitAnswer(null)).isTrue();
    }
}
