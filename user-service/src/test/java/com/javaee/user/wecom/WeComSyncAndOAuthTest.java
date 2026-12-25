package com.javaee.user.wecom;

import com.javaee.common.exception.BusinessException;
import com.javaee.user.entity.User;
import com.javaee.user.mapper.UserMapper;
import com.javaee.user.service.AuthSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WeComSyncAndOAuthTest {

    @Test
    @SuppressWarnings("unchecked")
    void offboardedEmployeeIsDisabledAndAllSessionsRevokedImmediately() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WeComClient client = mock(WeComClient.class);
        AuthSessionService sessions = mock(AuthSessionService.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(anyString())).thenReturn("hashed");

        // Existing active user in DB whose wecom_user_id is "departed_emp" (absent from new active snapshot)
        when(jdbc.query(contains("SELECT id FROM `user` WHERE wecom_user_id"), any(RowMapper.class), eq("active_emp")))
                .thenReturn(List.of(10L));
        when(jdbc.queryForList(contains("WHERE wecom_user_id IS NOT NULL"))).thenReturn(List.of(
                Map.of("id", 10L, "wecom_user_id", "active_emp"),
                Map.of("id", 20L, "wecom_user_id", "departed_emp")
        ));

        WeComSyncService service = new WeComSyncService(jdbc, client, sessions, encoder);
        Map<String, Object> result = service.applyDirectorySnapshot(
                List.of(new WeComClient.WeComDept(1L, "研发部", 0L, 1)),
                List.of(new WeComClient.WeComMember("active_emp", "张三", "zs@corp.com", "13800000001", 1L, 1)),
                "test",
                true
        );

        assertThat(result.get("disabledUsers")).isEqualTo(1);
        assertThat(result.get("syncedSpaces")).isEqualTo(1);
        verify(jdbc).update(contains("INSERT INTO kb_space"), eq("space-wecom-1"), eq("研发部空间"), any(), eq(1L), anyString());
        verify(jdbc).update(contains("DELETE FROM kb_space_member WHERE user_id=?"), eq(20L));
        verify(jdbc).update(contains("UPDATE kb_space_join_request"), eq(20L));
        verify(sessions).revokeAll(20L);
    }

    @Test
    void fetchAllVisibleDepartmentMembersCoversSiblingTopLevelDepartments() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WeComClient client = mock(WeComClient.class);
        WeComSyncService service = new WeComSyncService(jdbc, client, mock(AuthSessionService.class), mock(PasswordEncoder.class));

        List<WeComClient.WeComDept> depts = List.of(
                new WeComClient.WeComDept(2L, "总裁办", 1L, 1),
                new WeComClient.WeComDept(3L, "生产部", 1L, 2)
        );
        when(client.listDepartmentUsers("https://qyapi.weixin.qq.com", "ww1", "sec", 2L))
                .thenReturn(List.of(new WeComClient.WeComMember("u1", "员工A", "", "", 2L, 1)));
        when(client.listDepartmentUsers("https://qyapi.weixin.qq.com", "ww1", "sec", 3L))
                .thenReturn(List.of(new WeComClient.WeComMember("u2", "员工B", "", "", 3L, 1)));

        List<WeComClient.WeComMember> merged = service.fetchAllVisibleDepartmentMembers(
                "https://qyapi.weixin.qq.com", "ww1", "sec", depts);

        assertThat(merged).extracting(WeComClient.WeComMember::userId).containsExactly("u1", "u2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiDepartmentPartTimeMemberEnrolledInAllMappedSpacesAndMergesAcrossBatches() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WeComClient client = mock(WeComClient.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(anyString())).thenReturn("hashed");
        when(jdbc.query(contains("SELECT id FROM `user` WHERE wecom_user_id"), any(RowMapper.class), eq("dual_emp")))
                .thenReturn(List.of(33L));
        when(jdbc.queryForList(contains("WHERE wecom_user_id IS NOT NULL"))).thenReturn(List.of(
                Map.of("id", 33L, "wecom_user_id", "dual_emp")
        ));

        WeComSyncService service = new WeComSyncService(jdbc, client, mock(AuthSessionService.class), encoder);
        List<WeComClient.WeComDept> depts = List.of(
                new WeComClient.WeComDept(2L, "总裁办", 1L, 1),
                new WeComClient.WeComDept(3L, "生产部", 1L, 2)
        );
        // Simulate same member appearing in both sibling dept queries with separate dept lists
        when(client.listDepartmentUsers("https://qyapi.weixin.qq.com", "ww1", "sec", 2L))
                .thenReturn(List.of(new WeComClient.WeComMember("dual_emp", "兼职总监", "", "", 2L, List.of(2L), 1)));
        when(client.listDepartmentUsers("https://qyapi.weixin.qq.com", "ww1", "sec", 3L))
                .thenReturn(List.of(new WeComClient.WeComMember("dual_emp", "兼职总监", "", "", 3L, List.of(3L), 1)));

        List<WeComClient.WeComMember> merged = service.fetchAllVisibleDepartmentMembers(
                "https://qyapi.weixin.qq.com", "ww1", "sec", depts);
        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).effectiveDeptIds()).containsExactly(2L, 3L);

        service.applyDirectorySnapshot(depts, merged, "test", true);

        verify(jdbc).update(contains("INSERT IGNORE INTO kb_space_member"), anyString(), eq("space-wecom-2"), eq(33L));
        verify(jdbc).update(contains("INSERT IGNORE INTO kb_space_member"), anyString(), eq("space-wecom-3"), eq(33L));
        verify(jdbc).update(contains("space_id NOT IN (?,?)"), eq(33L), eq("space-wecom-2"), eq("space-wecom-3"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void oauthBlocksReplayAttackOpenRedirectAndDisabledUsers() {
        assertThat(WeComOAuthService.sanitizeRedirectPath("/knowledge")).isEqualTo("/knowledge");
        assertThat(WeComOAuthService.sanitizeRedirectPath("https://evil.com")).isEqualTo("/dashboard");
        assertThat(WeComOAuthService.sanitizeRedirectPath("//evil.com/phish")).isEqualTo("/dashboard");

        WeComSyncService syncService = mock(WeComSyncService.class);
        when(syncService.loadRawConfig()).thenReturn(Map.of(
                "enabled", 1,
                "corp_id", "ww123",
                "corp_secret", "sec",
                "api_base_url", "https://qyapi.weixin.qq.com"
        ));
        WeComClient client = mock(WeComClient.class);
        when(client.exchangeOAuthCode(anyString(), eq("ww123"), eq("sec"), eq("code-1")))
                .thenReturn("departed_emp");

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("wecom:oauth:state:state-1")).thenReturn("/dashboard");

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(contains("SELECT id FROM `user` WHERE wecom_user_id"), any(RowMapper.class), eq("departed_emp")))
                .thenReturn(List.of(20L));
        UserMapper mapper = mock(UserMapper.class);
        User disabledUser = new User();
        disabledUser.setId(20L);
        disabledUser.setStatus(0);
        when(mapper.selectById(20L)).thenReturn(disabledUser);

        WeComOAuthService oauth = new WeComOAuthService(syncService, client, redis, jdbc, mapper, mock(AuthSessionService.class));

        assertThatThrownBy(() -> oauth.handleCallback("code-1", "state-1"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("离职或被停用");
        verify(redis).delete("wecom:oauth:state:state-1");

        // Replaying with missing/expired state is rejected
        when(ops.get("wecom:oauth:state:replayed")).thenReturn(null);
        assertThatThrownBy(() -> oauth.handleCallback("code-1", "replayed"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("无效或已过期");
    }

    @Test
    @SuppressWarnings("unchecked")
    void runDiagnosticsReportsAccessTokenErrorGracefullyAndHealthyState() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WeComClient client = mock(WeComClient.class);
        when(jdbc.queryForList("SELECT * FROM wecom_config WHERE id=1")).thenReturn(List.of(Map.of(
                "enabled", 1,
                "corp_id", "ww16c4e8bcd9ab1f0f",
                "agent_id", "1000004",
                "corp_secret", "secret-1234567890",
                "api_base_url", "https://qyapi.weixin.qq.com",
                "group_webhook_url", "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abcd1234efgh"
        )));
        when(jdbc.queryForObject(anyString(), eq(Integer.class))).thenReturn(2);
        when(client.getAccessToken(anyString(), eq("ww16c4e8bcd9ab1f0f"), eq("secret-1234567890")))
                .thenThrow(new BusinessException("errcode=60020 not allow to access from your ip"));

        WeComSyncService service = new WeComSyncService(jdbc, client, mock(AuthSessionService.class), mock(PasswordEncoder.class));
        Map<String, Object> diag = service.runDiagnostics();

        assertThat(diag.get("overall")).isEqualTo("error");
        List<Map<String, Object>> checks = (List<Map<String, Object>>) diag.get("checks");
        assertThat(checks).hasSize(5);
        assertThat(checks).anyMatch(c -> "access_token".equals(c.get("key"))
                && "error".equals(c.get("status"))
                && String.valueOf(c.get("detail")).contains("可信IP"));
        assertThat(checks).anyMatch(c -> "aibot_ws".equals(c.get("key")) && "warn".equals(c.get("status")));
    }
}
