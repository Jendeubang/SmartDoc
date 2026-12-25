package com.javaee.user.wecom;

import com.javaee.common.exception.BusinessException;
import com.javaee.user.entity.User;
import com.javaee.user.mapper.UserMapper;
import com.javaee.user.service.AuthSessionService;
import com.javaee.user.vo.LoginVO;
import com.javaee.user.vo.UserVO;
import org.springframework.beans.BeanUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * WeCom PC QR SSO & Workbench silent OAuth2 login service.
 * Enforces one-time signed Redis state (anti-CSRF/replay), strict relative redirect validation
 * (anti-open-redirect), and active-employee status check (blocks offboarded employees).
 */
@Service
public class WeComOAuthService {
    private static final String STATE_PREFIX = "wecom:oauth:state:";
    private static final Duration STATE_TTL = Duration.ofMinutes(5);

    private final WeComSyncService syncService;
    private final WeComClient client;
    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final UserMapper userMapper;
    private final AuthSessionService authSessions;

    public WeComOAuthService(WeComSyncService syncService,
                             WeComClient client,
                             StringRedisTemplate redis,
                             JdbcTemplate jdbc,
                             UserMapper userMapper,
                             AuthSessionService authSessions) {
        this.syncService = syncService;
        this.client = client;
        this.redis = redis;
        this.jdbc = jdbc;
        this.userMapper = userMapper;
        this.authSessions = authSessions;
    }

    public Map<String, Object> createAuthUrl(String mode, String redirectPath) {
        Map<String, Object> cfg = syncService.loadRawConfig();
        if (!isEnabled(cfg)) {
            throw new BusinessException("企业微信登录尚未启用，请联系管理员配置");
        }
        String corpId = str(cfg.get("corp_id"));
        String agentId = str(cfg.get("agent_id"));
        String redirectUri = str(cfg.get("oauth_redirect_uri"));
        if (corpId.isEmpty() || redirectUri.isEmpty()) {
            throw new BusinessException("企业微信 CorpID 或回调地址尚未配置");
        }
        String safeNext = sanitizeRedirectPath(redirectPath);
        String state = UUID.randomUUID().toString().replace("-", "");
        redis.opsForValue().set(STATE_PREFIX + state, safeNext, STATE_TTL);

        boolean workbench = "workbench".equalsIgnoreCase(mode);
        String authUrl = workbench
                ? client.buildWorkbenchOAuthUrl(corpId, redirectUri, state)
                : client.buildQrLoginUrl(corpId, agentId, redirectUri, state);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("authUrl", authUrl);
        out.put("state", state);
        out.put("mode", workbench ? "workbench" : "qr");
        return out;
    }

    public Map<String, Object> handleCallback(String code, String state) {
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw new BusinessException("缺少企业微信授权参数 code 或 state");
        }
        String stateKey = STATE_PREFIX + state.trim();
        String safeRedirect = redis.opsForValue().get(stateKey);
        if (safeRedirect == null) {
            throw new BusinessException("企业微信登录状态无效或已过期，请重新扫码");
        }
        // One-time state consumption prevents replay attacks
        redis.delete(stateKey);

        Map<String, Object> cfg = syncService.loadRawConfig();
        String apiBase = strOr(cfg.get("api_base_url"), "https://qyapi.weixin.qq.com");
        String corpId = str(cfg.get("corp_id"));
        String corpSecret = str(cfg.get("corp_secret"));

        String wecomUserId = client.exchangeOAuthCode(apiBase, corpId, corpSecret, code.trim());
        return issueSessionForWeComUser(wecomUserId, safeRedirect);
    }

    public Map<String, Object> issueSessionForWeComUser(String wecomUserId, String redirectPath) {
        List<Long> ids = jdbc.query("SELECT id FROM `user` WHERE wecom_user_id=? LIMIT 1",
                (rs, n) -> rs.getLong("id"), wecomUserId);
        if (ids.isEmpty()) {
            throw new BusinessException("企微账号(" + wecomUserId + ")尚未绑定系统用户，请联系管理员执行通讯录同步");
        }
        User user = userMapper.selectById(ids.get(0));
        if (user == null || user.getStatus() == null || user.getStatus() != 1) {
            throw new SecurityException("您的账号已离职或被停用，拒绝登录企业知识库");
        }
        syncService.ensureUserSpaceMembership(user.getId(), user.getDeptId(), user.getRole());
        LoginVO login = authSessions.createSession(user);
        UserVO userVO = new UserVO();
        BeanUtils.copyProperties(user, userVO);
        login.setUser(userVO);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accessToken", login.getAccessToken());
        out.put("refreshToken", login.getRefreshToken());
        out.put("user", userVO);
        out.put("redirect", sanitizeRedirectPath(redirectPath));
        return out;
    }

    /**
     * Strict relative-path check to prevent open-redirect attacks (matches InfoHub oauth_handler.go).
     */
    public static String sanitizeRedirectPath(String path) {
        if (path == null || path.isBlank()) return "/dashboard";
        String trimmed = path.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.contains("://") || trimmed.contains("\\")) {
            return "/dashboard";
        }
        return trimmed;
    }

    private boolean isEnabled(Map<String, Object> cfg) {
        Object v = cfg.get("enabled");
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }
}
