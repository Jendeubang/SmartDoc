package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpaceServiceTest {
    private JdbcTemplate jdbc;
    private SpaceService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        service = new SpaceService(jdbc);
    }

    @Test
    void previewInviteCodeRejectsExpiredOrFullSpace() {
        when(jdbc.queryForList(contains("FROM kb_space"), eq("EXPIRED123"))).thenReturn(List.of(Map.of(
                "id", "space-default",
                "name", "企业默认空间",
                "description", "主空间",
                "invite_code_expires_at", Timestamp.valueOf(LocalDateTime.now().minusMinutes(5)),
                "default_member_role", "viewer",
                "require_approval", 0,
                "member_limit", 10,
                "member_count", 1
        )));

        assertThatThrownBy(() -> service.previewInviteCode("expired123"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已过期");

        when(jdbc.queryForList(contains("FROM kb_space"), eq("FULLSPACE1"))).thenReturn(List.of(Map.of(
                "id", "space-rd",
                "name", "研发空间",
                "description", "研发",
                "invite_code_expires_at", Timestamp.valueOf(LocalDateTime.now().plusDays(1)),
                "default_member_role", "viewer",
                "require_approval", 0,
                "member_limit", 5,
                "member_count", 5
        )));

        assertThatThrownBy(() -> service.previewInviteCode("FULLSPACE1"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("人数已达上限");
    }

    @Test
    void previewInviteCodeSupportsMySqlLocalDateTimeExpiry() {
        LocalDateTime future = LocalDateTime.now().plusDays(15);
        when(jdbc.queryForList(contains("FROM kb_space"), eq("VALIDMYSQL"))).thenReturn(List.of(Map.of(
                "id", "space-default",
                "name", "企业默认空间",
                "description", "主空间",
                "invite_code_expires_at", future,
                "default_member_role", "viewer",
                "require_approval", 0,
                "member_limit", 0,
                "member_count", 6
        )));

        Map<String, Object> preview = service.previewInviteCode("validmysql");
        assertThat(preview)
                .containsEntry("spaceId", "space-default")
                .containsEntry("spaceName", "企业默认空间")
                .containsEntry("defaultMemberRole", "viewer")
                .containsEntry("requireApproval", false)
                .containsEntry("expiresAt", future);
    }

    @Test
    void reviewJoinRequestApproveActivatesUserAndInsertsSpaceMember() {
        when(jdbc.queryForList(contains("FROM kb_space_join_request"), eq("spj-1"), eq("space-default")))
                .thenReturn(List.of(Map.of(
                        "id", "spj-1",
                        "space_id", "space-default",
                        "user_id", 15L,
                        "status", "pending",
                        "requested_role", "viewer"
                )));

        Map<String, Object> result = service.reviewJoinRequest(
                "space-default", "spj-1", true, "editor", "欢迎加入", 3L, true);

        assertThat(result)
                .containsEntry("status", "approved")
                .containsEntry("userId", 15L)
                .containsEntry("role", "editor");
        verify(jdbc).update(contains("UPDATE `user` SET status=1"), eq(15L));
        verify(jdbc).update(contains("INSERT INTO kb_space_member"), anyString(), eq("space-default"), eq(15L), eq("editor"));
    }

    @Test
    void nonAdminCannotShareKnowledgeBaseToSpace() {
        when(jdbc.queryForObject(contains("FROM kb_space_member"), eq(Integer.class), eq("space-default"), eq(9L)))
                .thenReturn(0);

        assertThatThrownBy(() -> service.shareKnowledgeBase("space-default", "default", "viewer", 9L, false))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void systemAdminCanShareKnowledgeBaseToSpace() {
        when(jdbc.queryForObject(contains("FROM knowledge_base"), eq(Integer.class), eq("kb-rd")))
                .thenReturn(1);

        Map<String, Object> res = service.shareKnowledgeBase("space-default", "kb-rd", "editor", 3L, true);

        assertThat(res)
                .containsEntry("spaceId", "space-default")
                .containsEntry("knowledgeBaseId", "kb-rd")
                .containsEntry("permission", "editor");
        verify(jdbc).update(contains("INSERT INTO kb_space_share"),
                anyString(), eq("kb-rd"), eq("space-default"), eq(3L), eq("editor"));
    }
}
