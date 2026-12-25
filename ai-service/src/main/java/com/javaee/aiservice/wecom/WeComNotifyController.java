package com.javaee.aiservice.wecom;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping
public class WeComNotifyController {
    private final WeComNotifyService notify;
    private final RequestUserContext users;

    public WeComNotifyController(WeComNotifyService notify, RequestUserContext users) {
        this.notify = notify;
        this.users = users;
    }

    @PostMapping("/api/ai/wecom/notify/scan-expiry")
    public Result<Map<String, Object>> scanExpiry() {
        requireAdmin();
        return Result.success(notify.scanExpiringDocuments(LocalDate.now()));
    }

    @PostMapping("/api/ai/wecom/notify/ops-patrol")
    public Result<Map<String, Object>> opsPatrol() {
        requireAdmin();
        return Result.success(notify.runOpsPatrol());
    }

    @PostMapping("/api/ai/wecom/webhook/test")
    public Result<Map<String, Object>> testWebhook(@RequestBody(required = false) Map<String, Object> body) {
        requireAdmin();
        String webhookUrl = body != null && body.get("webhookUrl") != null ? String.valueOf(body.get("webhookUrl")) : null;
        String mode = body != null && body.get("mode") != null ? String.valueOf(body.get("mode")) : "test";
        String content = body != null && body.get("content") != null ? String.valueOf(body.get("content")) : null;
        return Result.success(notify.sendWebhookTest(webhookUrl, mode, content));
    }

    @GetMapping("/api/ai/wecom/notify/logs")
    public Result<List<Map<String, Object>>> logs(@RequestParam(defaultValue = "50") int limit) {
        requireAdmin();
        return Result.success(notify.listAlertLogs(limit));
    }

    /**
     * Internal service callback invoked by document-service when a controlled document changes lifecycle state.
     */
    @PostMapping("/api/internal/wecom/notify/governance")
    public Result<Map<String, Object>> notifyGovernance(@RequestBody Map<String, Object> body) {
        String action = body.get("action") == null ? "" : String.valueOf(body.get("action"));
        return Result.success(notify.notifyGovernanceTransition(action, body));
    }

    private void requireAdmin() {
        if (!users.isAdmin()) throw new SecurityException("企微告警巡检仅管理员可操作");
    }
}
