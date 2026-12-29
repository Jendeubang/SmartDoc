package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class BuiltinSignalRerankerTest {

    @Test
    void boostsTitleCodeBigramAndFaqOverGenericNoise() {
        Map<String, Object> generic = Map.of(
                "id", "c-generic",
                "title", "通用说明",
                "content", "公司内部一般性规范文档。",
                "similarity", 0.56,
                "vectorSimilarity", 0.56,
                "source", "hybrid"
        );
        Map<String, Object> strong = Map.of(
                "id", "c-strong",
                "title", "报销审批制度 SOP-2026",
                "content", "关于 SOP-2026 差旅报销审批标准，单次超过 200 元须附行程单。",
                "similarity", 0.56,
                "vectorSimilarity", 0.56,
                "source", "hybrid",
                "kbType", "faq"
        );

        List<Map<String, Object>> ranked = BuiltinSignalReranker.rerank(
                "SOP-2026 差旅报销审批标准", List.of(generic, strong), 2);

        assertThat(ranked.get(0).get("id")).isEqualTo("c-strong");
        assertThat((Double) ranked.get(0).get("signalBoost")).isGreaterThan(0.10);
        assertThat((Double) ranked.get(0).get("vectorScore")).isEqualTo(0.56);
        assertThat(ranked.get(0).get("rrfAnchored")).isEqualTo(false);
    }

    @Test
    void anchorsLowVectorScoreOutOfDomainHitWithoutPositiveBoost() {
        Map<String, Object> noise = Map.of(
                "id", "c-noise",
                "title", "行政考勤制度",
                "content", "员工每天早上九点打卡上班。",
                "similarity", 0.92,
                "vectorSimilarity", 0.38,
                "source", "hybrid"
        );

        List<Map<String, Object>> ranked = BuiltinSignalReranker.rerank(
                "火星殖民地第三基地午饭菜单", List.of(noise), 1);

        assertThat(ranked.get(0).get("rrfAnchored")).isEqualTo(true);
        assertThat((Double) ranked.get(0).get("builtinRerankScore")).isEqualTo(0.38);
        assertThat((Double) ranked.get(0).get("signalBoost")).isEqualTo(0.0);
    }

    @Test
    void penalizesOcrImageNoiseWhenBaseScoreBelowThreshold() {
        Map<String, Object> ocr = Map.of(
                "id", "c-ocr",
                "title", "wecom_screenshot.png",
                "content", "OCR 识别出的零散截图文字",
                "similarity", 0.52,
                "vectorSimilarity", 0.52,
                "source", "vector"
        );

        List<Map<String, Object>> ranked = BuiltinSignalReranker.rerank(
                "完全不相关问题", List.of(ocr), 1);

        assertThat((Double) ranked.get(0).get("signalBoost")).isEqualTo(-0.03);
        assertThat((Double) ranked.get(0).get("builtinRerankScore")).isEqualTo(0.49);
    }
}
