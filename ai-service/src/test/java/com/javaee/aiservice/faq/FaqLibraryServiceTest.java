package com.javaee.aiservice.faq;

import com.javaee.aiservice.client.DocumentServiceClient;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class FaqLibraryServiceTest {

    @Test
    void matchesStandardAndSimilarQuestionsWithZeroHallucination() {
        FaqLibraryService svc = new FaqLibraryService(mock(JdbcTemplate.class), mock(DocumentServiceClient.class));
        List<Map<String, Object>> rows = List.of(Map.of(
                "id", "faq-1",
                "knowledge_base_id", "kb-hr",
                "standard_question", "年假怎么申请？",
                "similar_questions_json", "[\"怎么请年假\",\"年假如何提交申请\"]",
                "negative_questions_json", "[\"病假怎么申请\",\"婚假怎么申请\"]",
                "answer", "请提前3个工作日在企业微信OA提交年假申请单。"
        ));

        FaqLibraryService.FaqMatch exact = svc.selectBestMatch("请问年假怎么申请？", rows);
        assertThat(exact).isNotNull();
        assertThat(exact.score()).isGreaterThanOrEqualTo(0.95);
        assertThat(exact.answer()).contains("企业微信OA");

        FaqLibraryService.FaqMatch similar = svc.selectBestMatch("怎么请年假", rows);
        assertThat(similar).isNotNull();
        assertThat(similar.id()).isEqualTo("faq-1");
    }

    @Test
    void negativeQuestionGuardBlocksFalsePositiveMatch() {
        FaqLibraryService svc = new FaqLibraryService(mock(JdbcTemplate.class), mock(DocumentServiceClient.class));
        List<Map<String, Object>> rows = List.of(Map.of(
                "id", "faq-2",
                "knowledge_base_id", "kb-hr",
                "standard_question", "员工年假申请流程是什么",
                "similar_questions_json", "[\"年假申请流程\"]",
                "negative_questions_json", "[\"员工病假申请流程是什么\",\"病假申请流程\"]",
                "answer", "年假需主管审批。"
        ));

        // Closely worded negative question must NOT trigger the annual-leave FAQ!
        FaqLibraryService.FaqMatch blocked = svc.selectBestMatch("员工病假申请流程是什么", rows);
        assertThat(blocked).isNull();
    }
}
