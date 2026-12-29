package com.javaee.user.controller;

import com.javaee.common.model.Result;
import com.javaee.user.dto.LoginDTO;
import com.javaee.user.service.UserService;
import com.javaee.user.vo.LoginVO;
import com.javaee.user.vo.RefreshTokenVO;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserRefreshCookieTest {

    @Test
    void loginSetsHttpOnlyCookieRefreshUsesCookieAndLogoutClearsIt() {
        UserService userService = mock(UserService.class);
        UserController controller = new UserController(userService);

        LoginDTO loginDto = new LoginDTO();
        loginDto.setUsername("alice");
        loginDto.setPassword("secret");
        LoginVO loginVo = new LoginVO();
        loginVo.setAccessToken("acc-1");
        loginVo.setRefreshToken("ref-1");
        when(userService.login(loginDto)).thenReturn(loginVo);

        MockHttpServletRequest req = new MockHttpServletRequest();
        MockHttpServletResponse loginResp = new MockHttpServletResponse();
        controller.login(loginDto, req, loginResp);

        String setCookie = loginResp.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie)
                .contains(UserController.REFRESH_COOKIE_NAME + "=ref-1")
                .contains("HttpOnly")
                .contains("SameSite=Lax")
                .contains("Path=/api/users");

        RefreshTokenVO rotated = new RefreshTokenVO("acc-2", "ref-2");
        when(userService.refreshToken("ref-1")).thenReturn(rotated);
        MockHttpServletResponse refreshResp = new MockHttpServletResponse();
        Result<RefreshTokenVO> refreshRes = controller.refresh("ref-1", null, req, refreshResp);
        assertThat(refreshRes.getData().getAccessToken()).isEqualTo("acc-2");
        assertThat(refreshResp.getHeader(HttpHeaders.SET_COOKIE)).contains("ref-2").contains("HttpOnly");

        MockHttpServletResponse logoutResp = new MockHttpServletResponse();
        controller.logout("Bearer acc-2", "ref-2", null, req, logoutResp);
        verify(userService).logout("acc-2", "ref-2");
        assertThat(logoutResp.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");
    }
}
