package com.javaee.aiservice.openapi;

import com.javaee.aiservice.wecom.WeComMessageSender;
import com.javaee.aiservice.wecom.WeComNotifyService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenApiGatewayAndNotifyTest {

    @Test
    @SuppressWarnings("unchecked")
    void apiKeyEnforcesScopeKbAllowlistAndBlocksOffboardedActingUser() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        String rawKey = "sk-sd-test-key-0001";
        String expectedHash = OpenApiKeyService.sha256Hex(rawKey);

        when(jdbc.query(contains("FROM open_api_key WHERE key_hash=?"), any(RowMapper.class), eq(expectedHash)))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("id")).thenReturn("oak-1");
                    when(rs.getString("name")).thenReturn("ERP接入");
                    when(rs.getString("scopes")).thenReturn("retrieve,chat,impersonate");
                    when(rs.getString("allowed_kb_ids")).thenReturn("kb-hr,default");
                    when(rs.getInt("rate_limit_rpm")).thenReturn(60);
                    when(rs.getInt("status")).thenReturn(1);
                    when(rs.getTimestamp("expires_at")).thenReturn(null);
                    when(rs.getObject("created_by")).thenReturn(1L);
                    when(rs.getLong("created_by")).thenReturn(1L);
                    return List.of(rm.mapRow(rs, 0));
                });

        OpenApiKeyService service = new OpenApiKeyService(jdbc, null);

        // Allowed scope & KB passes
        OpenApiKeyService.ApiKeyPrincipal principal = service.authenticate(rawKey, "retrieve", "kb-hr");
        assertThat(principal.id()).isEqualTo("oak-1");

        // Missing 'ingest' scope is rejected
        assertThatThrownBy(() -> service.authenticate(rawKey, "ingest", "kb-hr"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("ingest");

        // Disallowed KB is rejected
        assertThatThrownBy(() -> service.authenticate(rawKey, "retrieve", "kb-finance-secret"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("kb-finance-secret");

        // Offboarded employee passed via X-Acting-User-ID is blocked
        when(jdbc.query(contains("FROM `user`"), any(RowMapper.class),
                eq("departed_emp"), eq("departed_emp"), eq("departed_emp"), eq("departed_emp")))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getLong("id")).thenReturn(88L);
                    when(rs.getString("username")).thenReturn("departed_emp");
                    when(rs.getString("role")).thenReturn("user");
                    when(rs.getInt("status")).thenReturn(0);
                    return List.of(rm.mapRow(rs, 0));
                });

        assertThatThrownBy(() -> service.resolveActingUser("departed_emp", principal))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("离职");
    }

    @Test
    void governanceSubmitReviewDispatchesWeComApprovalCard() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("LOWER(role)='admin'"), any(RowMapper.class)))
                .thenReturn(List.of("admin_wecom"));
        WeComMessageSender sender = mock(WeComMessageSender.class);
        when(sender.sendMarkdown(eq(List.of("admin_wecom")), anyString())).thenReturn(true);

        WeComNotifyService notify = new WeComNotifyService(jdbc, null, sender);
        Map<String, Object> out = notify.notifyGovernanceTransition("submit_review", Map.of(
                "documentId", "doc-99",
                "title", "生产安全操作规程",
                "docNo", "SOP-SAFE-01",
                "docVersion", "B/1",
                "status", "in_review"
        ));

        assertThat(out.get("notified")).isEqualTo(true);
        assertThat(out.get("delivered")).isEqualTo(true);
        verify(sender).sendMarkdown(eq(List.of("admin_wecom")), contains("SOP-SAFE-01"));
    }
}
