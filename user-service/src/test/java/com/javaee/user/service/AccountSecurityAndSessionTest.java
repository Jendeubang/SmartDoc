package com.javaee.user.service;

import com.javaee.common.exception.BusinessException;
import com.javaee.user.dto.LoginDTO;
import com.javaee.user.entity.User;
import com.javaee.user.mapper.UserMapper;
import com.javaee.user.service.impl.UserServiceImpl;
import com.javaee.user.vo.LoginVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AccountSecurityAndSessionTest {

    private UserMapper userMapper;
    private BCryptPasswordEncoder encoder;
    private AuthSessionService sessions;
    private StringRedisTemplate redis;
    private UserServiceImpl userService;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        encoder = new BCryptPasswordEncoder();
        sessions = mock(AuthSessionService.class);
        redis = mock(StringRedisTemplate.class);
        userService = spy(new UserServiceImpl(userMapper, encoder, sessions, redis, mock(PasswordResetMailService.class)));
    }

    @Test
    void loginFlagsWeakPasswordWithoutBlockingSignIn() {
        User admin = new User();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setPassword(encoder.encode("123456"));
        admin.setRole("ADMIN");
        admin.setStatus(1);

        when(redis.hasKey("auth:login-lock:admin")).thenReturn(false);
        when(userMapper.selectByUsername("admin")).thenReturn(admin);
        LoginVO stubVo = new LoginVO();
        stubVo.setAccessToken("tok");
        when(sessions.createSession(admin)).thenReturn(stubVo);

        LoginDTO dto = new LoginDTO();
        dto.setUsername("admin");
        dto.setPassword("123456");

        LoginVO res = userService.login(dto);
        assertThat(res.getWeakPassword()).isTrue();
        assertThat(UserServiceImpl.isStrongPassword("SmartDoc#2026")).isTrue();
        assertThat(UserServiceImpl.isStrongPassword("123456")).isFalse();
    }

    @Test
    void disablingAccountRevokesAllSessionsAndBlocksSelfDisable() {
        User admin = new User();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setRole("ADMIN");
        admin.setStatus(1);

        User member = new User();
        member.setId(2L);
        member.setUsername("alice");
        member.setRole("USER");
        member.setStatus(1);

        doReturn(admin).when(userService).getById(1L);
        doReturn(member).when(userService).getById(2L);
        doReturn(true).when(userService).updateById(any(User.class));

        assertThatThrownBy(() -> userService.updateAccountStatus(1L, 1L, 0))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不能停用当前");

        Map<String, Object> result = userService.updateAccountStatus(1L, 2L, 0);
        assertThat(result.get("status")).isEqualTo(0);
        assertThat(result.get("sessionsRevoked")).isEqualTo(true);
        verify(sessions).revokeAll(2L);
    }
}
