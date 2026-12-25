package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ParentChildAndQueryExpanderTest {

    @Test
    void parentChildStrategyPreservesHeadingsAndTablesWhileSlicingLongSections() {
        ParentChildSegmentStrategy strategy = new ParentChildSegmentStrategy();
        String doc = """
                # 第一章 带薪年休假管理办法
                员工累计工作满1年不满10年的，每年享受带薪年休假5天；满10年不满20年的，享受10天；满20年以上的，享受15天。
                请假前需提前3个工作日通过企业微信审批单提交申请，由直属主管与人事部门联合签批。
                如遇特殊项目交付周期导致当年度无法安排休假的，经员工本人同意可以跨一个年度安排，或按日工资收入的300%支付未休年休假工资报酬。
                新入职员工当年度年假天数按照在本单位剩余日历天数折算确定，折算后不足1整天的部分不享受年休假。

                # 第二章 差旅住宿报销标准
                | 城市级别 | 住宿上限(元/晚) | 餐补(元/天) |
                | --- | --- | --- |
                | 一线城市 | 600 | 120 |
                | 二线城市 | 450 | 100 |
                """;

        List<SegmentStrategy.Segment> children = strategy.segment("doc-hr", doc);

        assertThat(children.size()).isGreaterThanOrEqualTo(2);
        assertThat(children).allSatisfy(seg -> {
            assertThat(seg.getParentId()).isNotBlank();
            assertThat(seg.getParentTitle()).isNotBlank();
            assertThat(seg.getParentContent()).isNotBlank();
        });

        // Table section must stay intact inside a single chunk
        SegmentStrategy.Segment tableChunk = children.stream()
                .filter(s -> s.getContent().contains("一线城市"))
                .findFirst()
                .orElseThrow();
        assertThat(tableChunk.getParentTitle()).contains("差旅住宿报销标准");
        assertThat(tableChunk.getContent()).contains("二线城市");
        assertThat(tableChunk.getContent()).contains("600");
    }

    @Test
    void localQueryExpanderMapsColloquialChineseTermsWithoutExtraEmbeddingModel() {
        LocalQueryExpander expander = new LocalQueryExpander(null);
        LocalQueryExpander.ExpansionResult res = expander.expand("年假怎么休", false);

        assertThat(res.mode()).isEqualTo("dictionary");
        assertThat(res.keywords()).contains("带薪年休假", "休假");
        assertThat(res.expandedQuery()).contains("年假怎么休").contains("带薪年休假");

        List<String> parsed = LocalQueryExpander.parseKeywords("1. 带薪年休假、休假制度, 审批流程\n年假", "年假怎么休");
        assertThat(parsed).containsExactly("带薪年休假", "休假制度", "审批流程");
    }

    @Test
    @SuppressWarnings("unchecked")
    void localHybridSearchExpandsChildHitsToParentAndSupportsManualChunkCuration() {
        Map<String, Object> kvStore = new ConcurrentHashMap<>();
        Map<String, Map<Object, Object>> hashStore = new ConcurrentHashMap<>();

        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> valOps = mock(ValueOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        when(redis.opsForHash()).thenReturn(hashOps);

        doAnswer(inv -> { kvStore.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(valOps).set(anyString(), any());
        when(valOps.get(anyString())).thenAnswer(inv -> kvStore.get(inv.getArgument(0)));
        when(redis.delete(anyString())).thenAnswer(inv -> {
            String k = inv.getArgument(0);
            kvStore.remove(k);
            hashStore.remove(k);
            return true;
        });
        doAnswer(inv -> {
            String k = inv.getArgument(0);
            Map<Object, Object> map = hashStore.computeIfAbsent(k, ignored -> new HashMap<>());
            map.putAll(inv.getArgument(1));
            return null;
        }).when(hashOps).putAll(anyString(), anyMap());
        when(hashOps.entries(anyString())).thenAnswer(inv -> hashStore.getOrDefault(inv.getArgument(0), Map.of()));

        KnowledgeBase kb = new KnowledgeBase();
        DocumentSegmenter segmenter = new DocumentSegmenter();
        ReflectionTestUtils.setField(segmenter, "parentChildStrategy", new ParentChildSegmentStrategy());
        ReflectionTestUtils.setField(segmenter, "chapterStrategy", new ChapterSegmentStrategy());
        ReflectionTestUtils.setField(segmenter, "fixedLengthStrategy", new FixedLengthSegmentStrategy());
        ReflectionTestUtils.setField(segmenter, "semanticStrategy", new SemanticSegmentStrategy());

        ReflectionTestUtils.setField(kb, "redisTemplate", redis);
        ReflectionTestUtils.setField(kb, "documentSegmenter", segmenter);
        ReflectionTestUtils.setField(kb, "localQueryExpander", new LocalQueryExpander(null));

        String policyText = "# 第一章 假期与考勤制度\n"
                + "本制度适用于全体正式员工。员工累计工作满1年不满10年的，每年享受带薪年休假5天；满10年不满20年的享受10天。"
                + "休假前必须提前三个工作日发起审批，审批完成后由考勤系统自动扣减额度。".repeat(3);

        Map<String, Object> docMeta = new HashMap<>();
        docMeta.put("knowledgeBaseId", "kb-secret");
        docMeta.put("sensitivityLevel", "SENSITIVE");
        docMeta.put("localOnly", true);

        kb.addDocumentWithSegment("doc-1", policyText, docMeta, DocumentSegmenter.StrategyType.PARENT_CHILD);

        // Query uses colloquial "年假" while document says "带薪年休假" — P2 expansion + Parent-Child expansion!
        List<Map<String, Object>> hits = kb.localHybridSearch("年假怎么休", 3, Map.of("knowledgeBaseId", "kb-secret"));
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).get("parentExpanded")).isEqualTo(true);
        assertThat(String.valueOf(hits.get(0).get("content"))).contains("带薪年休假5天");
        assertThat((List<?>) hits.get(0).get("expandedKeywords")).isNotEmpty();

        // P1 Manual curation: append FAQ chunk, edit it, and delete a dirty chunk
        List<Map<String, Object>> segsBefore = kb.getDocumentSegments("doc-1");
        int countBefore = segsBefore.size();

        Map<String, Object> faq = kb.addFaqSegment("doc-1", "年假可以跨年休吗？", "经主管同意可跨一个年度安排。", docMeta);
        String faqSegId = String.valueOf(faq.get("segmentId"));
        assertThat(kb.getDocumentSegments("doc-1")).hasSize(countBefore + 1);

        kb.updateSegment("doc-1", faqSegId, "FAQ: 年假跨年规则", "经直属主管和人事批准，可顺延至次年3月底。");
        assertThat(kb.getSegmentContent(faqSegId)).contains("次年3月底");

        kb.deleteSegment("doc-1", faqSegId);
        assertThat(kb.getDocumentSegments("doc-1")).hasSize(countBefore);
    }
}
