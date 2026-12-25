package com.javaee.user.service;

import com.javaee.common.exception.BusinessException;
import com.javaee.user.dto.RegisterDTO;
import com.javaee.user.entity.User;
import com.javaee.user.mapper.UserMapper;
import com.javaee.user.service.impl.UserServiceImpl;
import com.javaee.user.vo.UserVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InviteOnboardingRegistrationTest {
    private UserMapper userMapper;
    private JdbcTemplate jdbc;
    private UserServiceImpl service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        jdbc = mock(JdbcTemplate.class);
        service = new UserServiceImpl(
                userMapper,
                new BCryptPasswordEncoder(4),
                mock(AuthSessionService.class),
                mock(StringRedisTemplate.class),
                mock(PasswordResetMailService.class)
        );
        ReflectionTestUtils.setField(service, "baseMapper", userMapper);
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbc);
        ReflectionTestUtils.setField(service, "inviteOnlyRegister", true);

        when(userMapper.selectByUsername(anyString())).thenReturn(null);
        when(userMapper.selectByEmail(anyString())).thenReturn(null);
        when(userMapper.selectByPhone(anyString())).thenReturn(null);
        when(userMapper.insert(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            u.setId(42L);
            return 1;
        });
    }

    @Test
    void firstUserOnFreshDatabaseBecomesAdminAndInitializesPrimarySpace() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(0);

        RegisterDTO dto = newDto("founder", null);
        dto.setSpaceName("星云科技企业知识库");

        UserVO vo = service.register(dto);

        assertThat(vo.getRole()).isEqualTo("ADMIN");
        assertThat(vo.getStatus()).isEqualTo(1);
        assertThat(vo.getJoinedSpaceId()).isEqualTo("space-default");
        assertThat(vo.getJoinedSpaceName()).isEqualTo("星云科技企业知识库");
        assertThat(vo.getPendingApproval()).isFalse();

        verify(jdbc).update(contains("INSERT INTO kb_space"), eq("星云科技企业知识库"), eq(42L), anyString(), any(Timestamp.class));
        verify(jdbc).update(contains("INSERT IGNORE INTO kb_space_member"), anyString(), eq(42L));
        verify(jdbc).update(contains("INSERT IGNORE INTO kb_space_share"), eq(42L));
    }

    @Test
    void subsequentUserWithoutInviteCodeIsRejected() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(1);

        assertThatThrownBy(() -> service.register(newDto("alice", null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("邀请链接");
        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    void validInviteCodeJoinsSpaceDirectlyWhenApprovalDisabled() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(2);
        when(jdbc.queryForList(contains("FROM kb_space"), eq("INVITE1234"))).thenReturn(List.of(Map.of(
                "id", "space-default",
                "name", "企业默认空间",
                "invite_code_expires_at", Timestamp.valueOf(LocalDateTime.now().plusDays(7)),
                "default_member_role", "editor",
                "require_approval", 0,
                "member_limit", 50,
                "member_count", 2
        )));

        UserVO vo = service.register(newDto("bob", "invite1234"));

        assertThat(vo.getRole()).isEqualTo("USER");
        assertThat(vo.getStatus()).isEqualTo(1);
        assertThat(vo.getPendingApproval()).isFalse();
        assertThat(vo.getJoinedSpaceId()).isEqualTo("space-default");
        verify(jdbc).update(contains("INSERT INTO kb_space_member"), anyString(), eq("space-default"), eq(42L), eq("editor"));
    }

    @Test
    void validInviteCodeCreatesPendingJoinRequestWhenApprovalEnabled() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(2);
        when(jdbc.queryForList(contains("FROM kb_space"), eq("APPROVE999"))).thenReturn(List.of(Map.of(
                "id", "space-rd",
                "name", "研发知识空间",
                "invite_code_expires_at", Timestamp.valueOf(LocalDateTime.now().plusDays(3)),
                "default_member_role", "viewer",
                "require_approval", 1,
                "member_limit", 0,
                "member_count", 5
        )));

        RegisterDTO dto = newDto("carol", "APPROVE999");
        dto.setJoinMessage("研发一部新入职工程师");

        UserVO vo = service.register(dto);

        assertThat(vo.getRole()).isEqualTo("USER");
        assertThat(vo.getStatus()).isEqualTo(0);
        assertThat(vo.getPendingApproval()).isTrue();
        assertThat(vo.getJoinedSpaceName()).isEqualTo("研发知识空间");
        verify(jdbc).update(contains("INSERT INTO kb_space_join_request"),
                anyString(), eq("space-rd"), eq(42L), eq("viewer"), eq("研发一部新入职工程师"));
    }

    @Test
    void expiredInviteCodeIsRejected() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(2);
        when(jdbc.queryForList(contains("FROM kb_space"), eq("EXPIRED001"))).thenReturn(List.of(Map.of(
                "id", "space-default",
                "name", "企业默认空间",
                "invite_code_expires_at", Timestamp.valueOf(LocalDateTime.now().minusHours(1)),
                "default_member_role", "viewer",
                "require_approval", 0,
                "member_limit", 0,
                "member_count", 2
        )));

        assertThatThrownBy(() -> service.register(newDto("dave", "EXPIRED001")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已过期");
        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    void registrationPolicyReflectsInitializationState() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(0);
        assertThat(service.getRegistrationPolicy())
                .containsEntry("initialized", false)
                .containsEntry("firstUserBecomesAdmin", true)
                .containsEntry("inviteOnly", false);

        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM `user`"), eq(Integer.class))).thenReturn(3);
        assertThat(service.getRegistrationPolicy())
                .containsEntry("initialized", true)
                .containsEntry("firstUserBecomesAdmin", false)
                .containsEntry("inviteOnly", true);
    }

    private RegisterDTO newDto(String username, String inviteCode) {
        RegisterDTO dto = new RegisterDTO();
        dto.setUsername(username);
        dto.setPassword("Strong#Pass1");
        dto.setEmail(username + "@company.com");
        dto.setPhone("13800138001");
        dto.setInviteCode(inviteCode);
        return dto;
    }
}
