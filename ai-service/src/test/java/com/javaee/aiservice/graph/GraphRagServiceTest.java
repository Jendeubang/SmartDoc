package com.javaee.aiservice.graph;

import com.javaee.aiservice.client.DocumentServiceClient;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class GraphRagServiceTest {

    private final GraphRagService service = new GraphRagService(mock(JdbcTemplate.class), mock(DocumentServiceClient.class));

    @Test
    void extractsStructuredEnterpriseTriplesAndClassifiesEntityTypes() {
        String text = """
                # 一、审批职责
                财务部负责审核差旅报销制度。
                总裁办审批超标预算方案。
                差旅报销制度适用于全体研发中心成员。
                SmartDoc平台集成企业微信机器人。
                """;
        List<GraphRagService.ExtractedTriple> triples = service.extractTriplesFromText("doc-1", "差旅报销制度.md", text);

        assertThat(triples).isNotEmpty();
        assertThat(triples).anyMatch(t -> t.source().contains("财务部") && "DEPT".equals(t.sourceType())
                && t.target().contains("差旅报销制度") && "POLICY".equals(t.targetType()));
        assertThat(triples).anyMatch(t -> t.source().contains("总裁办") && "审批".equals(t.relation()));
        assertThat(triples).anyMatch(t -> t.source().contains("SmartDoc平台") && "SYSTEM".equals(t.sourceType()));
    }

    @Test
    void traversesTwoHopsAcrossEnterpriseRelations() {
        List<Map<String, Object>> rels = List.of(
                Map.of("source", "生产部", "relation", "执行", "target", "安全生产规范", "evidence", "生产部执行安全生产规范"),
                Map.of("source", "安全生产规范", "relation", "报送", "target", "总裁办", "evidence", "安全生产规范重大变更报送总裁办"),
                Map.of("source", "行政部", "relation", "管理", "target", "食堂菜单", "evidence", "行政部管理食堂菜单")
        );

        GraphRagService.GraphContext ctx = service.traverseTwoHops("生产部相关规定要报送哪里？", rels, 6);
        assertThat(ctx.isEmpty()).isFalse();
        assertThat(ctx.triples()).hasSize(2);
        assertThat(ctx.triples()).anyMatch(t -> "生产部".equals(t.get("source")) && Integer.valueOf(1).equals(t.get("hop")));
        assertThat(ctx.triples()).anyMatch(t -> "总裁办".equals(t.get("target")) && Integer.valueOf(2).equals(t.get("hop")));
        assertThat(ctx.formattedBlock()).contains("生产部").contains("总裁办");
    }

    @Test
    void extractsCleanYamlAndPolicyRelationsWithoutFragmentNoise() {
        String doc = """
                ---
                title: 邦邦技术有限公司考勤与休假管理制度
                doc_no: BB-HR-002
                version: V1.0
                owner: 人力资源部
                keywords: [考勤, 请假, 加班, 调休, 迟到, 制造业排班]
                doc_type: 制度
                ---

                # 考勤与休假管理制度

                ## 2. 打卡与异常
                2.2 迟到、早退、漏打卡应在当日内提交《考勤异常说明》，经直属主管确认。

                ## 4. 审批权限
                请假≤4小时由班组长批准；≤1天由部门主管批准；>1天由部门负责人和人力资源部审批。

                ## 6. 记录
                考勤记录、请假单、加班申请单由人力资源部按月归档。
                """;

        List<GraphRagService.ExtractedTriple> triples = service.extractTriplesFromText("doc-hr2", "BB-HR-002 考勤与休假管理制度", doc);

        assertThat(triples).anyMatch(t -> "考勤与休假管理制度".equals(t.source()) && "归口部门".equals(t.relation()) && "人力资源部".equals(t.target()));
        assertThat(triples).anyMatch(t -> "考勤与休假管理制度".equals(t.source()) && "审批节点".equals(t.relation()) && "部门负责人".equals(t.target()));
        assertThat(triples).anyMatch(t -> "考勤与休假管理制度".equals(t.source()) && "记录保存".equals(t.relation()) && "人力资源部".equals(t.target()));
        assertThat(triples).anyMatch(t -> "考勤与休假管理制度".equals(t.source()) && "核心主题".equals(t.relation()));
        assertThat(triples).noneMatch(t -> "包含章节".equals(t.relation()));
        assertThat(triples).noneMatch(t -> t.source().contains("经直属") || "制度".equals(t.target()));
    }
}
