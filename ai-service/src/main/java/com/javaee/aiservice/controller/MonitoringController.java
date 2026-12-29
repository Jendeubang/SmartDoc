package com.javaee.aiservice.controller;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.EvalCenterService;
import com.javaee.aiservice.service.EvalSchedulerService;
import com.javaee.aiservice.service.OpsHealthService;
import com.javaee.aiservice.service.RoiDashboardService;
import com.javaee.common.model.Result;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/monitor")
public class MonitoringController {
    private final JdbcTemplate jdbc;
    private final RequestUserContext users;

    @Autowired
    private RoiDashboardService roiService;

    @Autowired
    private EvalCenterService evalService;

    @Autowired
    private EvalSchedulerService evalScheduler;

    @Autowired
    private OpsHealthService opsHealth;

    public MonitoringController(JdbcTemplate jdbc, RequestUserContext users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    @GetMapping("/summary")
    public Result<Map<String, Object>> summary(@RequestParam(defaultValue = "7") int days) {
        requireAdmin();
        int safeDays = Math.max(1, Math.min(days, 365));
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> totals = jdbc.queryForMap("""
                SELECT COUNT(*) AS traces,
                       SUM(CASE WHEN status='success' THEN 1 ELSE 0 END) AS success,
                       SUM(CASE WHEN status='failed' THEN 1 ELSE 0 END) AS failed,
                       COALESCE(ROUND(AVG(duration_ms)),0) AS avgDurationMs,
                       COALESCE(SUM(prompt_tokens),0) AS promptTokens,
                       COALESCE(SUM(completion_tokens),0) AS completionTokens,
                       COALESCE(SUM(cost_cny),0) AS costCny
                FROM ai_rag_trace WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                """, safeDays);
        out.put("totals", camelMap(totals));
        out.put("trend", jdbc.queryForList("""
                SELECT DATE_FORMAT(created_at, '%m-%d') AS day, COUNT(*) AS traces,
                       SUM(CASE WHEN status='success' THEN 1 ELSE 0 END) AS success,
                       SUM(CASE WHEN status='failed' THEN 1 ELSE 0 END) AS failed,
                       COALESCE(ROUND(AVG(duration_ms)),0) AS avgDurationMs
                FROM ai_rag_trace WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                GROUP BY DATE(created_at), DATE_FORMAT(created_at, '%m-%d') ORDER BY DATE(created_at)
                """, safeDays).stream().map(this::camelMap).toList());
        out.put("byModel", jdbc.queryForList("""
                SELECT COALESCE(model_name,'未知') AS name, COUNT(*) AS traces,
                       COALESCE(SUM(prompt_tokens+completion_tokens),0) AS tokens,
                       COALESCE(ROUND(AVG(duration_ms)),0) AS avgDurationMs,
                       COALESCE(SUM(cost_cny),0) AS costCny
                FROM ai_rag_trace WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                GROUP BY model_name ORDER BY traces DESC
                """, safeDays).stream().map(this::camelMap).toList());
        out.put("byKb", jdbc.queryForList("""
                SELECT t.knowledge_base_id AS knowledgeBaseId, COALESCE(k.name,t.knowledge_base_id,'未指定') AS name,
                       COUNT(*) AS traces, COALESCE(SUM(t.prompt_tokens+t.completion_tokens),0) AS tokens,
                       COALESCE(ROUND(AVG(t.duration_ms)),0) AS avgDurationMs
                FROM ai_rag_trace t LEFT JOIN knowledge_base k ON k.id=t.knowledge_base_id
                WHERE t.created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                GROUP BY t.knowledge_base_id, k.name ORDER BY traces DESC
                """, safeDays).stream().map(this::camelMap).toList());
        out.put("byRoute", jdbc.queryForList("""
                SELECT COALESCE(route_provider,'unknown') AS provider, COUNT(*) AS traces
                FROM ai_rag_trace WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                GROUP BY route_provider ORDER BY traces DESC
                """, safeDays).stream().map(this::camelMap).toList());
        out.put("bySensitivity", jdbc.queryForList("""
                SELECT COALESCE(sensitivity_level,'unknown') AS level, COUNT(*) AS traces
                FROM ai_rag_trace WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                GROUP BY sensitivity_level ORDER BY traces DESC
                """, safeDays).stream().map(this::camelMap).toList());
        return Result.success(out);
    }

    @GetMapping("/traces")
    public Result<List<Map<String, Object>>> traces(@RequestParam(defaultValue = "50") int limit) {
        requireAdmin();
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT t.trace_id AS traceId, t.user_id AS userId,
                       COALESCE(NULLIF(u.nickname,''), u.username, '系统') AS userName,
                       t.conversation_id AS conversationId,
                       t.knowledge_base_id AS knowledgeBaseId,
                       COALESCE(k.name, t.knowledge_base_id, '默认知识库') AS kbName,
                       t.status, t.duration_ms AS durationMs,
                       t.prompt_tokens AS promptTokens, t.completion_tokens AS completionTokens,
                       t.cost_cny AS costCny, t.route_provider AS routeProvider,
                       t.sensitivity_level AS sensitivityLevel, t.model_name AS modelName,
                       t.error_stage AS errorStage, t.error_message AS errorMessage,
                       LEFT(t.question, 180) AS question, t.created_at AS createdAt
                FROM ai_rag_trace t
                LEFT JOIN `user` u ON u.id = t.user_id
                LEFT JOIN knowledge_base k ON k.id = t.knowledge_base_id
                ORDER BY t.id DESC LIMIT ?
                """, safeLimit);
        return Result.success(rows.stream().map(this::camelMap).toList());
    }

    @GetMapping("/traces/{traceId}")
    public Result<Map<String, Object>> detail(@PathVariable String traceId) {
        requireAdmin();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT t.*,
                       COALESCE(NULLIF(u.nickname,''), u.username, '系统') AS user_name,
                       COALESCE(k.name, t.knowledge_base_id, '默认知识库') AS kb_name
                FROM ai_rag_trace t
                LEFT JOIN `user` u ON u.id = t.user_id
                LEFT JOIN knowledge_base k ON k.id = t.knowledge_base_id
                WHERE t.trace_id=?
                """, traceId);
        if (rows.isEmpty()) throw new com.javaee.common.exception.BusinessException("Trace 不存在");
        return Result.success(camelMap(rows.get(0)));
    }

    @GetMapping("/roi")
    public Result<Map<String, Object>> roi(@RequestParam(defaultValue = "30") int days) {
        requireAdmin();
        return Result.success(roiService.getRoiSummary(days));
    }

    @PutMapping("/dept-budgets/{deptId}")
    public Result<Map<String, Object>> saveDeptBudget(@PathVariable String deptId,
                                                      @RequestBody Map<String, Object> body) {
        requireAdmin();
        return Result.success(roiService.saveDeptBudget(deptId, body, currentAdminId()));
    }

    @GetMapping("/eval/suites")
    public Result<List<Map<String, Object>>> evalSuites() {
        requireAdmin();
        return Result.success(evalService.listSuites());
    }

    @PostMapping("/eval/suites")
    public Result<Map<String, Object>> saveEvalSuite(@RequestBody Map<String, Object> body) {
        requireAdmin();
        return Result.success(evalService.saveSuite(body, currentAdminId()));
    }

    @DeleteMapping("/eval/suites/{id}")
    public Result<Void> deleteEvalSuite(@PathVariable String id) {
        requireAdmin();
        evalService.deleteSuite(id);
        return Result.success();
    }

    @PostMapping("/eval/suites/{id}/run")
    public Result<Map<String, Object>> runEvalSuite(@PathVariable String id,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        requireAdmin();
        String mode = body == null || body.get("mode") == null ? "hybrid" : String.valueOf(body.get("mode"));
        int topK = 5;
        if (body != null && body.get("topK") instanceof Number n) topK = n.intValue();
        return Result.success(evalService.runSuite(id, mode, topK, currentAdminId()));
    }

    @GetMapping("/eval/runs")
    public Result<List<Map<String, Object>>> evalRuns(@RequestParam(required = false) String suiteId,
                                                      @RequestParam(defaultValue = "20") int limit) {
        requireAdmin();
        return Result.success(evalService.listRuns(suiteId, limit));
    }

    @GetMapping("/eval/schedules")
    public Result<List<Map<String, Object>>> evalSchedules() {
        requireAdmin();
        return Result.success(evalScheduler.listSchedules());
    }

    @PutMapping("/eval/schedules/{suiteId}")
    public Result<Map<String, Object>> saveEvalSchedule(@PathVariable String suiteId,
                                                        @RequestBody Map<String, Object> body) {
        requireAdmin();
        return Result.success(evalScheduler.saveSchedule(suiteId, body, currentAdminId()));
    }

    @PostMapping("/eval/schedules/{suiteId}/trigger")
    public Result<Map<String, Object>> triggerEvalSchedule(@PathVariable String suiteId) {
        requireAdmin();
        return Result.success(evalScheduler.triggerNow(suiteId, currentAdminId()));
    }

    @GetMapping("/ops-health")
    public Result<Map<String, Object>> opsHealth(@RequestParam(defaultValue = "7") int days,
                                                 @RequestParam(required = false, defaultValue = "") String tlsTarget) {
        requireAdmin();
        return Result.success(opsHealth.getOpsHealth(days, tlsTarget));
    }

    private Long currentAdminId() {
        return users.getCurrentUserId().map(s -> {
            try { return Long.parseLong(s); } catch (Exception e) { return null; }
        }).orElse(null);
    }

    private void requireAdmin() {
        if (!users.isAdmin()) throw new SecurityException("系统监控仅管理员可查看");
    }

    private Map<String, Object> camelMap(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            StringBuilder camel = new StringBuilder();
            boolean upper = false;
            for (int i = 0; i < key.length(); i++) {
                char c = key.charAt(i);
                if (c == '_') { upper = true; continue; }
                camel.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
            out.put(camel.toString(), entry.getValue());
        }
        return out;
    }
}
