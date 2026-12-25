package com.javaee.aiservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * 面向管理层的老板 ROI 看板与部门月度 Token/费用预算服务（对标 InfoHub roi_dashboard.go）。
 */
@Service
public class RoiDashboardService {
    private static final double MINUTES_SAVED_PER_RESOLVED_QA = 8.0;
    private final JdbcTemplate jdbc;

    public RoiDashboardService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initSchema() {
        ensureBudgetTable();
    }

    private void ensureBudgetTable() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS dept_token_budget (
                      dept_id VARCHAR(64) NOT NULL PRIMARY KEY,
                      monthly_token_limit BIGINT NOT NULL DEFAULT 0,
                      monthly_cost_limit_cny DECIMAL(12,4) NOT NULL DEFAULT 0,
                      updated_by BIGINT NULL,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
        } catch (Exception ignored) { }
    }

    public Map<String, Object> getRoiSummary(int days) {
        ensureBudgetTable();
        int safeDays = Math.max(1, Math.min(days, 365));

        Map<String, Object> traceAgg = jdbc.queryForMap("""
                SELECT COUNT(*) AS totalQuestions,
                       COALESCE(SUM(CASE WHEN status='success' THEN 1 ELSE 0 END), 0) AS successCount,
                       COALESCE(SUM(CASE WHEN status='failed' THEN 1 ELSE 0 END), 0) AS failedCount,
                       COALESCE(ROUND(AVG(duration_ms)), 0) AS avgDurationMs,
                       COALESCE(SUM(prompt_tokens + completion_tokens), 0) AS totalTokens,
                       COALESCE(SUM(cost_cny), 0) AS totalCostCny
                FROM ai_rag_trace
                WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                """, safeDays);

        Map<String, Object> fbAgg = jdbc.queryForMap("""
                SELECT COALESCE(SUM(CASE WHEN rating='up' THEN 1 ELSE 0 END), 0) AS positiveCount,
                       COALESCE(SUM(CASE WHEN rating='down' THEN 1 ELSE 0 END), 0) AS negativeCount,
                       COALESCE(SUM(CASE WHEN rating='down' AND status='open' THEN 1 ELSE 0 END), 0) AS openBlindspots,
                       COALESCE(SUM(CASE WHEN rating='down' AND correction LIKE '[系统自动登记]%' THEN 1 ELSE 0 END), 0) AS autoBlindspots,
                       COALESCE(SUM(CASE WHEN status='promoted' THEN 1 ELSE 0 END), 0) AS promotedFaqs
                FROM qa_feedback
                WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                """, safeDays);

        long totalQuestions = toLong(traceAgg.get("totalQuestions"));
        long successCount = toLong(traceAgg.get("successCount"));
        long failedCount = toLong(traceAgg.get("failedCount"));
        long totalTokens = toLong(traceAgg.get("totalTokens"));
        double totalCostCny = toDouble(traceAgg.get("totalCostCny"));
        long avgDurationMs = toLong(traceAgg.get("avgDurationMs"));

        long positiveCount = toLong(fbAgg.get("positiveCount"));
        long negativeCount = toLong(fbAgg.get("negativeCount"));
        long openBlindspots = toLong(fbAgg.get("openBlindspots"));
        long autoBlindspots = toLong(fbAgg.get("autoBlindspots"));
        long promotedFaqs = toLong(fbAgg.get("promotedFaqs"));

        long resolvedQuestions = Math.max(0L, successCount - negativeCount);
        double resolutionRate = totalQuestions == 0 ? 100.0 : round1((resolvedQuestions * 100.0) / totalQuestions);
        double estimatedHoursSaved = round1((resolvedQuestions * MINUTES_SAVED_PER_RESOLVED_QA) / 60.0);
        long totalVotes = positiveCount + negativeCount;
        double satisfactionRate = totalVotes == 0 ? 100.0 : round1((positiveCount * 100.0) / totalVotes);

        Map<String, Object> kpis = new LinkedHashMap<>();
        kpis.put("days", safeDays);
        kpis.put("totalQuestions", totalQuestions);
        kpis.put("successCount", successCount);
        kpis.put("failedCount", failedCount);
        kpis.put("resolvedQuestions", resolvedQuestions);
        kpis.put("resolutionRate", resolutionRate);
        kpis.put("estimatedHoursSaved", estimatedHoursSaved);
        kpis.put("avgDurationMs", avgDurationMs);
        kpis.put("totalTokens", totalTokens);
        kpis.put("totalCostCny", round2(totalCostCny));
        kpis.put("positiveCount", positiveCount);
        kpis.put("negativeCount", negativeCount);
        kpis.put("satisfactionRate", satisfactionRate);
        kpis.put("openBlindspots", openBlindspots);
        kpis.put("autoBlindspots", autoBlindspots);
        kpis.put("promotedFaqs", promotedFaqs);

        Map<String, Object> out = new LinkedHashMap<>(kpis);
        out.put("kpis", kpis);
        out.put("deptUsage", loadDeptMonthlyUsage());
        out.put("topBlindspots", loadTopBlindspots());
        return out;
    }

    public Map<String, Object> saveDeptBudget(String deptId, Map<String, Object> body, Long adminUserId) {
        ensureBudgetTable();
        String safeDeptId = (deptId == null || deptId.isBlank()) ? "unassigned" : deptId.trim();
        long tokenLimit = Math.max(0L, toLong(body == null ? null : body.get("monthlyTokenLimit")));
        BigDecimal costLimit = BigDecimal.valueOf(Math.max(0.0, toDouble(body == null ? null : body.get("monthlyCostLimitCny"))))
                .setScale(4, RoundingMode.HALF_UP);

        jdbc.update("""
                INSERT INTO dept_token_budget (dept_id, monthly_token_limit, monthly_cost_limit_cny, updated_by, updated_at)
                VALUES (?, ?, ?, ?, NOW())
                ON DUPLICATE KEY UPDATE
                  monthly_token_limit=VALUES(monthly_token_limit),
                  monthly_cost_limit_cny=VALUES(monthly_cost_limit_cny),
                  updated_by=VALUES(updated_by),
                  updated_at=NOW()
                """, safeDeptId, tokenLimit, costLimit, adminUserId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deptId", safeDeptId);
        out.put("monthlyTokenLimit", tokenLimit);
        out.put("monthlyCostLimitCny", costLimit.doubleValue());
        return out;
    }

    private List<Map<String, Object>> loadDeptMonthlyUsage() {
        Map<String, Map<String, Object>> depts = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> deptRows = jdbc.queryForList(
                    "SELECT id, name FROM sys_department WHERE status=1 ORDER BY sort_order ASC, name ASC");
            for (Map<String, Object> r : deptRows) {
                String id = String.valueOf(r.get("id"));
                Map<String, Object> item = emptyDeptRow(id, String.valueOf(r.get("name")));
                depts.put(id, item);
            }
        } catch (Exception ignored) { }
        depts.put("unassigned", emptyDeptRow("unassigned", "未分配部门"));

        try {
            List<Map<String, Object>> usageRows = jdbc.queryForList("""
                    SELECT COALESCE(NULLIF(u.dept_id,''), 'unassigned') AS dept_id,
                           COUNT(*) AS questions,
                           COALESCE(SUM(t.prompt_tokens + t.completion_tokens), 0) AS tokens,
                           COALESCE(SUM(t.cost_cny), 0) AS cost_cny
                    FROM ai_rag_trace t
                    LEFT JOIN `user` u ON u.id = t.user_id
                    WHERE DATE_FORMAT(t.created_at, '%Y-%m') = DATE_FORMAT(NOW(), '%Y-%m')
                    GROUP BY COALESCE(NULLIF(u.dept_id,''), 'unassigned')
                    """);
            for (Map<String, Object> u : usageRows) {
                String id = String.valueOf(u.get("dept_id"));
                Map<String, Object> item = depts.computeIfAbsent(id, k -> emptyDeptRow(k, k));
                item.put("monthlyQuestions", toLong(u.get("questions")));
                item.put("monthlyTokens", toLong(u.get("tokens")));
                item.put("monthlyCostCny", round2(toDouble(u.get("cost_cny"))));
            }
        } catch (Exception ignored) { }

        try {
            List<Map<String, Object>> budgets = jdbc.queryForList("SELECT * FROM dept_token_budget");
            for (Map<String, Object> b : budgets) {
                String id = String.valueOf(b.get("dept_id"));
                Map<String, Object> item = depts.computeIfAbsent(id, k -> emptyDeptRow(k, "unassigned".equals(k) ? "未分配部门" : k));
                item.put("monthlyTokenLimit", toLong(b.get("monthly_token_limit")));
                item.put("monthlyCostLimitCny", round2(toDouble(b.get("monthly_cost_limit_cny"))));
            }
        } catch (Exception ignored) { }

        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> item : depts.values()) {
            long tokens = toLong(item.get("monthlyTokens"));
            long tokenLimit = toLong(item.get("monthlyTokenLimit"));
            double cost = toDouble(item.get("monthlyCostCny"));
            double costLimit = toDouble(item.get("monthlyCostLimitCny"));
            double pct = tokenLimit > 0 ? round1((tokens * 100.0) / tokenLimit) : 0.0;
            boolean over = (tokenLimit > 0 && tokens > tokenLimit) || (costLimit > 0 && cost > costLimit);
            item.put("tokenUsagePct", pct);
            item.put("overBudget", over);
            result.add(item);
        }
        return result;
    }

    private List<Map<String, Object>> loadTopBlindspots() {
        try {
            return jdbc.query("""
                    SELECT f.id, f.question, f.channel, f.category, f.correction, f.created_at,
                           COALESCE(k.name, f.knowledge_base_id, '默认知识库') AS kb_name
                    FROM qa_feedback f
                    LEFT JOIN knowledge_base k ON k.id = f.knowledge_base_id
                    WHERE f.rating='down' AND f.status='open'
                    ORDER BY f.created_at DESC
                    LIMIT 10
                    """, (rs, n) -> {
                String correction = rs.getString("correction");
                boolean isAuto = correction != null && correction.startsWith("[系统自动登记]");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString("id"));
                m.put("question", rs.getString("question"));
                m.put("kbName", rs.getString("kb_name"));
                m.put("channel", rs.getString("channel"));
                m.put("category", rs.getString("category"));
                m.put("isAuto", isAuto);
                m.put("createdAt", rs.getTimestamp("created_at"));
                return m;
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, Object> emptyDeptRow(String id, String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deptId", id);
        m.put("deptName", name);
        m.put("monthlyQuestions", 0L);
        m.put("monthlyTokens", 0L);
        m.put("monthlyCostCny", 0.0);
        m.put("monthlyTokenLimit", 0L);
        m.put("monthlyCostLimitCny", 0.0);
        m.put("tokenUsagePct", 0.0);
        m.put("overBudget", false);
        return m;
    }

    private long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception e) { return 0L; }
    }

    private double toDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return 0.0; }
    }

    private double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
