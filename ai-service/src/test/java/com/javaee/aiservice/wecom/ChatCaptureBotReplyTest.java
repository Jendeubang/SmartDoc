package com.javaee.aiservice.wecom;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ChatCaptureBotReplyTest {

    @Test
    void acceptsSubstantiveEffectiveBotReplies() {
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "微服务架构是什么",
                "微服务架构是把单一应用程序划分为一组小服务，每个服务运行在自己的进程中，通过轻量级通信机制互相通信 [1]。其优点包括独立部署、弹性伸缩和故障隔离。",
                "cloud")).isTrue();

        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "你能回答我什么问题",
                "我可以回答公司资料中已有内容的问题，例如：\n1. **RAG 检索增强生成**：先通过向量与关键词混合检索召回资料，再生成可信回答。\n2. **报销与审批制度**：查询出差、请假和费用报销流程。",
                "cloud")).isTrue();
    }

    @Test
    void filtersOutIneffectiveGreetingsErrorsNoHitAndSelfSummaryReplies() {
        // No-hit answer
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "FAQ是什么",
                "目前公司资料中暂未查到关于FAQ的信息，您可以联系管理员补充相关文档。",
                "cloud")).isFalse();

        // Uncertain clarification
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "啥意思啊",
                "您问的“啥意思啊”具体指哪部分内容，我这边不太确定。如果是问上一条关于FAQ的答复，我可以再为您展开解释。",
                "cloud")).isFalse();

        // Greeting / instant-greeting provider
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "你好",
                "您好！我是您的企业智能助手，可以帮您查公司制度、找业务资料、整理汇报要点或解答日常办公问题。",
                "assistant-greeting")).isFalse();

        // Error / permission failure
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "报销标准是多少",
                "知识库查询未能完成：403 : [no body]，请稍后重试。",
                "cloud")).isFalse();

        // Self-referential chat summary (anti-recursion guard)
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "总结今天聊过的内容",
                "今天群聊主要讨论了项目上线时间节点以及微服务拆分方案，并明确了由张三负责测试环境验证。",
                "cloud")).isFalse();

        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "群里都聊了什么",
                "群里主要讨论了Q4预算审批进展，以及报销制度的更新要点和生效日期。",
                "cloud")).isFalse();

        // Command or too short reply
        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "/kbs",
                "您有权访问的企业知识库包括默认知识库、总裁办和生产部知识库。",
                "cloud")).isFalse();

        assertThat(ChatCaptureService.isEffectiveBotAnswer(
                "报销找谁审批",
                "找财务部李四审批即可。",
                "cloud")).isFalse();
    }

    @Test
    void buildsDeterministicValidGroupKnowledgeBaseIds() {
        String id1 = ChatCaptureService.buildGroupKbId("wrlcnbRQAAx1O6ZwPJ_oUHoKCA1CbqSw");
        String id1Again = ChatCaptureService.buildGroupKbId("wrlcnbRQAAx1O6ZwPJ_oUHoKCA1CbqSw");
        String id2 = ChatCaptureService.buildGroupKbId("group-other-123");

        assertThat(id1).startsWith("kb-grp-").matches("[A-Za-z0-9_-]{1,64}");
        assertThat(id1).isEqualTo(id1Again);
        assertThat(id1).isNotEqualTo(id2);
    }
}
