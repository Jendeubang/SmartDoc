package com.javaee.aiservice.controller;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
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
                SELECT trace_id AS traceId, user_id AS userId, conversation_id AS conversationId,
                       knowledge_base_id AS knowledgeBaseId, status, duration_ms AS durationMs,
                       prompt_tokens AS promptTokens, completion_tokens AS completionTokens,
                       cost_cny AS costCny, route_provider AS routeProvider,
                       sensitivity_level AS sensitivityLevel, model_name AS modelName,
                       error_stage AS errorStage, error_message AS errorMessage,
                       LEFT(question, 180) AS question, created_at AS createdAt
                FROM ai_rag_trace ORDER BY id DESC LIMIT ?
                """, safeLimit);
        return Result.success(rows.stream().map(this::camelMap).toList());
    }

    @GetMapping("/traces/{traceId}")
    public Result<Map<String, Object>> detail(@PathVariable String traceId) {
        requireAdmin();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM ai_rag_trace WHERE trace_id=?", traceId);
        if (rows.isEmpty()) throw new com.javaee.common.exception.BusinessException("Trace 不存在");
        return Result.success(camelMap(rows.get(0)));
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
