package com.javaee.aiservice.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EvalCenterRefusalTest {

    @Test
    void detectsOutOfScopeQueriesInHybridModeWithoutFalselyRefusingRealHits() {
        List<Map<String, Object>> mockHits = List.of(Map.of("id", "doc-1_pc_0", "score", 0.84));

        // Out-of-scope Chinese queries plateau around 0.75-0.85 cosine similarity with missing subject terms
        assertThat(EvalCenterService.isRefusedForEval(
                "hybrid",
                "邦邦技术有限公司员工出差去北京的住宿报销上限是多少钱一晚？",
                mockHits,
                0.842,
                "质量与生产协同群 群聊周报 本周讨论了首件检验和微服务架构"
        )).isTrue();

        assertThat(EvalCenterService.isRefusedForEval(
                "hybrid",
                "公司2026年Q4的营业收入、净利润和上市IPO时间表是什么？",
                mockHits,
                0.791,
                "生产安全事故应急预案 火灾工伤化学品泄漏应急处置"
        )).isTrue();

        // Real in-scope match with high distinctive term coverage must NOT be refused
        assertThat(EvalCenterService.isRefusedForEval(
                "hybrid",
                "请假超过1天由谁审批？紧急加班最晚多久补单？",
                mockHits,
                0.84,
                "请假超过1天由部门负责人和人力资源部审批 紧急加班事后24小时内补单"
        )).isFalse();

        // Lexical threshold remains 0.45
        assertThat(EvalCenterService.isRefusedForEval("lexical", "火星菜单", mockHits, 0.20, "无关内容")).isTrue();
        assertThat(EvalCenterService.isRefusedForEval("lexical", "请假审批", mockHits, 0.60, "请假审批")).isFalse();
        assertThat(EvalCenterService.isRefusedForEval("hybrid", "任意问题", List.of(), 0.0, "")).isTrue();
    }
}
