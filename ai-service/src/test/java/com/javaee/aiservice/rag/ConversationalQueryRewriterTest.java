package com.javaee.aiservice.rag;

import com.javaee.aiservice.agent.ChatService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationalQueryRewriterTest {

    @Test
    void skipsRewriteWhenNoHistoryOrStandaloneLongQuestion() {
        ConversationalQueryRewriter rewriter = new ConversationalQueryRewriter(null);

        var noHist = rewriter.rewrite("那试用期呢？", List.of(), true, Map.of());
        assertThat(noHist.rewritten()).isFalse();
        assertThat(noHist.query()).isEqualTo("那试用期呢？");

        List<Map<String, Object>> hist = List.of(
                Map.of("role", "user", "content", "年假怎么休？"),
                Map.of("role", "assistant", "content", "工作满一年享5天年假。")
        );
        String longStandalone = "请详细介绍研发中心微服务部署上线前的代码审查与灰度发布规范流程";
        var standalone = rewriter.rewrite(longStandalone, hist, true, Map.of());
        assertThat(standalone.rewritten()).isFalse();
        assertThat(standalone.mode()).isEqualTo("standalone");
    }

    @Test
    void localOnlyModeNeverCallsCloudChatAndFallsBackToRuleMerge() {
        ChatService cloud = mock(ChatService.class);
        ConversationalQueryRewriter rewriter = new ConversationalQueryRewriter(cloud);
        List<Map<String, Object>> hist = List.of(
                Map.of("role", "user", "content", "新员工年假怎么休？"),
                Map.of("role", "assistant", "content", "累计工作满1年享5天带薪年休假。")
        );

        // No local endpoint provided -> deterministic rule-based fallback, ZERO cloud calls!
        var res = rewriter.rewrite("那试用期呢？", hist, true, Map.of());

        assertThat(res.rewritten()).isTrue();
        assertThat(res.mode()).isEqualTo("local-rule-fast");
        assertThat(res.query()).contains("年假").contains("试用期");
        verify(cloud, never()).callChatApi(anyString());
    }

    @Test
    void nonSensitiveModeUsesFastRuleMergeWithoutBlockingCloudCall() {
        ChatService cloud = mock(ChatService.class);
        ConversationalQueryRewriter rewriter = new ConversationalQueryRewriter(cloud);
        List<Map<String, Object>> hist = List.of(
                Map.of("role", "user", "content", "年假怎么休？"),
                Map.of("role", "assistant", "content", "满1年享5天。")
        );

        var res = rewriter.rewrite("那试用期呢？", hist, false, Map.of());

        assertThat(res.rewritten()).isTrue();
        assertThat(res.mode()).isEqualTo("rule-fast");
        assertThat(res.query()).contains("年假").contains("试用期");
        verify(cloud, never()).callChatApi(anyString());
    }
}
