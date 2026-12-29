package com.javaee.user.controller;

import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.common.utils.JwtUtils;
import com.javaee.user.dto.*;
import com.javaee.user.entity.User;
import com.javaee.user.service.UserService;
import com.javaee.user.vo.*;
import com.javaee.user.wecom.WeComSyncService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.BeanUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/users")
public class UserController {
    public static final String REFRESH_COOKIE_NAME = "smartdoc_refresh_token";
    private static final Duration REFRESH_COOKIE_MAX_AGE = Duration.ofDays(7);

    private final UserService users;

    @Autowired(required = false)
    private WeComSyncService weComSyncService;

    public UserController(UserService users) { this.users = users; }

    @GetMapping("/register-policy")
    public Result<Map<String, Object>> registerPolicy() {
        return Result.success(users.getRegistrationPolicy());
    }

    @PostMapping("/login")
    public Result<LoginVO> login(@RequestBody LoginDTO dto,
                                 HttpServletRequest request,
                                 HttpServletResponse response) {
        LoginVO vo = users.login(dto);
        if (vo != null && vo.getRefreshToken() != null && !vo.getRefreshToken().isBlank()) {
            writeRefreshCookie(request, response, vo.getRefreshToken());
        }
        return Result.success(vo);
    }

    @PostMapping("/register")
    public Result<UserVO> register(@RequestBody RegisterDTO dto) { return Result.success(users.register(dto)); }

    @GetMapping("/{id:\\d+}")
    public Result<UserVO> getUserById(@PathVariable Long id) { return Result.success(users.getUserById(id)); }

    @PutMapping("/profile")
    public Result<UserVO> updateProfile(@RequestBody UserProfileUpdateDTO dto) {
        return Result.success(users.updateProfile(currentUserId(), dto));
    }

    @PostMapping("/profile/sync-wecom")
    public Result<Map<String, Object>> syncWeComProfile() {
        if (weComSyncService == null) throw new BusinessException("企业微信同步服务未启用");
        return Result.success(weComSyncService.syncSingleUserProfile(currentUserId()));
    }

    @GetMapping("/lookup")
    public Result<UserVO> getUserByUsername(@RequestParam String username) {
        User user = users.getUserByUsername(username);
        if (user == null) throw new BusinessException("用户不存在");
        UserVO result = new UserVO(); BeanUtils.copyProperties(user, result); return Result.success(result);
    }

    @GetMapping("/directory")
    public Result<List<UserDirectoryVO>> searchDirectory(@RequestParam(required = false, defaultValue = "") String keyword) {
        String normalized = keyword == null ? "" : keyword.trim();
        return Result.success(users.searchDirectory(normalized.substring(0, Math.min(50, normalized.length()))));
    }

    @PostMapping("/refresh")
    public Result<RefreshTokenVO> refresh(
            @CookieValue(value = REFRESH_COOKIE_NAME, required = false) String cookieRefreshToken,
            @RequestBody(required = false) RefreshTokenDTO dto,
            HttpServletRequest request,
            HttpServletResponse response) {
        String effectiveToken = dto != null && dto.getRefreshToken() != null && !dto.getRefreshToken().isBlank()
                ? dto.getRefreshToken()
                : cookieRefreshToken;
        if (effectiveToken == null || effectiveToken.isBlank()) {
            throw new BusinessException("缺少刷新令牌，请重新登录");
        }
        RefreshTokenVO refreshed = users.refreshToken(effectiveToken);
        if (refreshed != null && refreshed.getRefreshToken() != null && !refreshed.getRefreshToken().isBlank()) {
            writeRefreshCookie(request, response, refreshed.getRefreshToken());
        }
        return Result.success(refreshed);
    }

    @PostMapping("/logout")
    public Result<Void> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @CookieValue(value = REFRESH_COOKIE_NAME, required = false) String cookieRefreshToken,
            @RequestBody(required = false) RefreshTokenDTO dto,
            HttpServletRequest request,
            HttpServletResponse response) {
        String access = authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : null;
        String effectiveRefresh = dto != null && dto.getRefreshToken() != null && !dto.getRefreshToken().isBlank()
                ? dto.getRefreshToken()
                : cookieRefreshToken;
        users.logout(access, effectiveRefresh);
        clearRefreshCookie(request, response);
        return Result.success();
    }

    public static void writeRefreshCookie(HttpServletRequest request, HttpServletResponse response, String token) {
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE_NAME, token)
                .httpOnly(true)
                .secure(isSecureRequest(request))
                .sameSite("Lax")
                .path("/api/users")
                .maxAge(REFRESH_COOKIE_MAX_AGE)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public static void clearRefreshCookie(HttpServletRequest request, HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(isSecureRequest(request))
                .sameSite("Lax")
                .path("/api/users")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private static boolean isSecureRequest(HttpServletRequest request) {
        if (request == null) return false;
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        if (forwardedProto != null && forwardedProto.toLowerCase().startsWith("https")) return true;
        return request.isSecure();
    }

    @PostMapping("/{id}/force-logout")
    public Result<Void> forceLogout(@PathVariable Long id) {
        users.forceLogout(currentUserId(), id); return Result.success();
    }

    @GetMapping("/admin/accounts")
    public Result<List<Map<String, Object>>> listAdminAccounts() {
        return Result.success(users.listAdminAccounts(currentUserId()));
    }

    @PutMapping("/admin/accounts/{id}/status")
    public Result<Map<String, Object>> updateAccountStatus(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("status");
        int status = raw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(raw));
        return Result.success(users.updateAccountStatus(currentUserId(), id, status));
    }

    @PostMapping("/password/forgot")
    public Result<Map<String, Object>> forgotPassword(@RequestBody ForgotPasswordDTO dto) {
        String token = users.requestPasswordReset(dto.getAccount());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", "如果账号存在，密码重置说明已发送到注册邮箱");
        if (token != null) response.put("debugResetToken", token);
        return Result.success(response);
    }

    @PostMapping("/password/reset")
    public Result<Void> resetPassword(@RequestBody ResetPasswordDTO dto) {
        users.resetPassword(dto.getToken(), dto.getNewPassword()); return Result.success();
    }

    /**
     * The gateway's X-User-Id header is only a downstream transport detail.
     * Authorization decisions must use the identity established by the JWT
     * authentication filter, otherwise a direct service-port request could
     * forge the operator by sending a different header.
     */
    private Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof Number principal)) {
            throw new BusinessException("用户未认证，请先登录");
        }
        return principal.longValue();
    }
}
