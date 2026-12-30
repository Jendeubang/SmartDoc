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

    @Test
    void bypassesFaqDirectHitWhenExtraUnmatchedSubQuestionIsAppended() {
        FaqLibraryService svc = new FaqLibraryService(mock(JdbcTemplate.class), mock(DocumentServiceClient.class));
        List<Map<String, Object>> rows = List.of(
                Map.of(
                        "id", "faq-leave",
                        "knowledge_base_id", "kb-hr",
                        "standard_question", "请假超过1天要谁审批？紧急加班最晚多久补单？",
                        "similar_questions_json", "[\"请假审批权限怎么规定\"]",
                        "negative_questions_json", "[]",
                        "answer", "超过1天由部门负责人和人力资源部审批；紧急加班事后24小时内补单。"
                ),
                Map.of(
                        "id", "faq-iqc",
                        "knowledge_base_id", "kb-prod",
                        "standard_question", "来料检验 IQC 的抽样标准和 AQL 是多少？",
                        "similar_questions_json", "[\"IQC抽样AQL标准\"]",
                        "negative_questions_json", "[]",
                        "answer", "AQL 致命 0、主要 0.65、次要 1.5。"
                )
        );

        assertThat(svc.selectBestMatch("请假超过1天要谁审批？紧急加班最晚多久补单？1+1等于几", rows)).isNull();
        assertThat(svc.selectBestMatch("IQC抽样AQL标准，另外年假有几天？", rows)).isNull();
        assertThat(svc.selectBestMatch("请假超过1天要谁审批？紧急加班最晚多久补单？", rows)).isNotNull();
        assertThat(svc.selectBestMatch("请问请假超过1天要谁审批？紧急加班最晚多久补单呢？", rows)).isNotNull();
    }
}
