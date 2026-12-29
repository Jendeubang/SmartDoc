package com.javaee.user.wecom;

import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.user.controller.UserController;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/wecom")
public class WeComController {
    private final WeComSyncService syncService;
    private final WeComOAuthService oauthService;

    public WeComController(WeComSyncService syncService, WeComOAuthService oauthService) {
        this.syncService = syncService;
        this.oauthService = oauthService;
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        return Result.success(syncService.getPublicStatus());
    }

    @GetMapping("/oauth/url")
    public Result<Map<String, Object>> oauthUrl(@RequestParam(defaultValue = "qr") String mode,
                                                @RequestParam(defaultValue = "/dashboard") String redirect) {
        return Result.success(oauthService.createAuthUrl(mode, redirect));
    }

    @GetMapping("/oauth/callback")
    public Result<Map<String, Object>> oauthCallback(@RequestParam String code,
                                                     @RequestParam String state,
                                                     HttpServletRequest request,
                                                     HttpServletResponse response) {
        Map<String, Object> data = oauthService.handleCallback(code, state);
        if (data != null && data.get("refreshToken") instanceof String rt && !rt.isBlank()) {
            UserController.writeRefreshCookie(request, response, rt);
        }
        return Result.success(data);
    }

    @GetMapping("/config")
    public Result<Map<String, Object>> getConfig() {
        requireAdmin();
        return Result.success(syncService.getAdminConfig());
    }

    @PutMapping("/config")
    public Result<Map<String, Object>> updateConfig(@RequestBody Map<String, Object> body) {
        Long adminId = requireAdmin();
        return Result.success(syncService.updateConfig(body, adminId));
    }

    @PostMapping("/sync")
    public Result<Map<String, Object>> syncNow() {
        requireAdmin();
        return Result.success(syncService.syncFromWeCom("manual"));
    }

    /**
     * Allows local verification/demonstration of directory sync and offboarding auto-disable
     * without requiring a live production WeCom tenant.
     */
    @PostMapping("/sync/simulate")
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> simulateSync(@RequestBody Map<String, Object> body) {
        requireAdmin();
        List<WeComClient.WeComDept> depts = new ArrayList<>();
        Object rawDepts = body.get("departments");
        if (rawDepts instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    depts.add(new WeComClient.WeComDept(
                            toLong(m.get("id"), 1L),
                            String.valueOf(m.get("name") == null ? "默认部门" : m.get("name")),
                            toLong(m.get("parentId"), 0L),
                            (int) toLong(m.get("sortOrder"), 0L)
                    ));
                }
            }
        }
        List<WeComClient.WeComMember> members = new ArrayList<>();
        Object rawMembers = body.get("members");
        if (rawMembers instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    long primaryDept = toLong(m.get("primaryDeptId"), 0L);
                    List<Long> deptIds = new ArrayList<>();
                    if (m.get("deptIds") instanceof List<?> rawDeptIds) {
                        for (Object d : rawDeptIds) {
                            long val = toLong(d, 0L);
                            if (val > 0 && !deptIds.contains(val)) deptIds.add(val);
                        }
                    }
                    if (primaryDept <= 0 && !deptIds.isEmpty()) primaryDept = deptIds.get(0);
                    if (primaryDept > 0 && !deptIds.contains(primaryDept)) deptIds.add(0, primaryDept);
                    members.add(new WeComClient.WeComMember(
                            String.valueOf(m.get("userId") == null ? "" : m.get("userId")),
                            String.valueOf(m.get("name") == null ? "" : m.get("name")),
                            String.valueOf(m.get("email") == null ? "" : m.get("email")),
                            String.valueOf(m.get("mobile") == null ? "" : m.get("mobile")),
                            primaryDept,
                            deptIds,
                            (int) toLong(m.get("status"), 1L)
                    ));
                }
            }
        }
        return Result.success(syncService.applyDirectorySnapshot(depts, members, "simulate", true));
    }

    @GetMapping("/sync/logs")
    public Result<List<Map<String, Object>>> syncLogs(@RequestParam(defaultValue = "20") int limit) {
        requireAdmin();
        return Result.success(syncService.listSyncLogs(limit));
    }

    @GetMapping("/diagnostics")
    public Result<Map<String, Object>> diagnostics() {
        requireAdmin();
        return Result.success(syncService.runDiagnostics());
    }

    @PostMapping("/users/{userId}/bind")
    public Result<Void> bindUser(@PathVariable Long userId, @RequestBody Map<String, Object> body) {
        requireAdmin();
        String wecomUserId = body.get("wecomUserId") == null ? "" : String.valueOf(body.get("wecomUserId"));
        syncService.bindUserWeComId(userId, wecomUserId);
        return Result.success();
    }

    private Long requireAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Number principal)) {
            throw new BusinessException("用户未认证，请先登录");
        }
        boolean isAdmin = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(a -> "ROLE_ADMIN".equalsIgnoreCase(a) || "ADMIN".equalsIgnoreCase(a));
        if (!isAdmin) {
            throw new SecurityException("仅管理员可管理企业微信集成");
        }
        return principal.longValue();
    }

    private long toLong(Object v, long fallback) {
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? fallback : Long.parseLong(String.valueOf(v).trim()); } catch (Exception e) { return fallback; }
    }
}
