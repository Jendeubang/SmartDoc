package com.javaee.aiservice.service;

import com.javaee.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Scheduled RAG quality regression runner + automatic regression alert into wecom_alert_log
 * (modeled on InfoHub internal/extension/observability/eval_scheduler.go).
 */
@Service
public class EvalSchedulerService {
    private static final Logger log = LoggerFactory.getLogger(EvalSchedulerService.class);

    static final int DEFAULT_INTERVAL_HOURS = 168; // weekly
    static final double DEFAULT_MIN_PASS_RATE = 80.0;
    static final double DEFAULT_MAX_DROP_DELTA = 3.0;

    private final JdbcTemplate jdbc;
    private final EvalCenterService evalCenter;
    private volatile boolean schemaReady = false;

    public EvalSchedulerService(JdbcTemplate jdbc, EvalCenterService evalCenter) {
        this.jdbc = jdbc;
        this.evalCenter = evalCenter;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initSchema() {
        ensureTable();
    }

    public synchronized void ensureTable() {
        if (schemaReady || jdbc == null) return;
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_eval_regression_schedule (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      suite_id VARCHAR(64) NOT NULL,
                      enabled TINYINT(1) NOT NULL DEFAULT 0,
                      mode VARCHAR(24) NOT NULL DEFAULT 'lexical',
                      interval_hours INT NOT NULL DEFAULT 168,
                      min_pass_rate DECIMAL(5,2) NOT NULL DEFAULT 80.00,
                      max_drop_delta DECIMAL(5,2) NOT NULL DEFAULT 3.00,
                      notify_on_regression TINYINT(1) NOT NULL DEFAULT 1,
                      last_run_at DATETIME NULL,
                      last_run_id VARCHAR(64) NULL,
                      last_status VARCHAR(24) NOT NULL DEFAULT 'never',
                      last_summary VARCHAR(500) NULL,
                      next_run_at DATETIME NULL,
                      updated_by BIGINT NULL,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_eval_schedule_suite (suite_id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            schemaReady = true;
        } catch (Exception ignored) { }
    }

    public List<Map<String, Object>> listSchedules() {
        ensureTable();
        List<Map<String, Object>> suites = evalCenter.listSuites();
        Map<String, Map<String, Object>> bySuite = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ai_eval_regression_schedule");
            for (Map<String, Object> row : rows) {
                bySuite.put(str(row.get("suite_id")), row);
            }
        } catch (Exception ignored) { }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> suite : suites) {
            String suiteId = str(suite.get("id"));
            Map<String, Object> row = bySuite.get(suiteId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("suiteId", suiteId);
            item.put("suiteName", suite.get("name"));
            if (row == null) {
                item.put("id", null);
                item.put("enabled", false);
                item.put("mode", "lexical");
                item.put("intervalHours", DEFAULT_INTERVAL_HOURS);
                item.put("minPassRate", DEFAULT_MIN_PASS_RATE);
                item.put("maxDropDelta", DEFAULT_MAX_DROP_DELTA);
                item.put("notifyOnRegression", true);
                item.put("lastRunAt", null);
                item.put("lastRunId", null);
                item.put("lastStatus", "never");
                item.put("lastSummary", "");
                item.put("nextRunAt", null);
            } else {
                item.put("id", row.get("id"));
                item.put("enabled", toBool(row.get("enabled"), false));
                item.put("mode", strOr(row.get("mode"), "lexical"));
                item.put("intervalHours", toInt(row.get("interval_hours"), DEFAULT_INTERVAL_HOURS));
                item.put("minPassRate", toDouble(row.get("min_pass_rate"), DEFAULT_MIN_PASS_RATE));
                item.put("maxDropDelta", toDouble(row.get("max_drop_delta"), DEFAULT_MAX_DROP_DELTA));
                item.put("notifyOnRegression", toBool(row.get("notify_on_regression"), true));
                item.put("lastRunAt", row.get("last_run_at"));
                item.put("lastRunId", row.get("last_run_id"));
                item.put("lastStatus", strOr(row.get("last_status"), "never"));
                item.put("lastSummary", str(row.get("last_summary")));
                item.put("nextRunAt", row.get("next_run_at"));
            }
            out.add(item);
        }
        return out;
    }

    public Map<String, Object> saveSchedule(String suiteId, Map<String, Object> body, Long adminId) {
        ensureTable();
        if (suiteId == null || suiteId.isBlank()) {
            throw new BusinessException("评测集 ID 不能为空");
        }
        boolean enabled = body != null && toBool(body.get("enabled"), false);
        String mode = body == null ? "lexical" : strOr(body.get("mode"), "lexical").toLowerCase();
        if (!"hybrid".equals(mode) && !"lexical".equals(mode)) {
            throw new BusinessException("评测模式仅支持 lexical 或 hybrid");
        }
        int intervalHours = Math.max(1, Math.min(720, body == null ? DEFAULT_INTERVAL_HOURS : toInt(body.get("intervalHours"), DEFAULT_INTERVAL_HOURS)));
        double minPassRate = Math.max(0.0, Math.min(100.0, body == null ? DEFAULT_MIN_PASS_RATE : toDouble(body.get("minPassRate"), DEFAULT_MIN_PASS_RATE)));
        double maxDropDelta = Math.max(0.0, Math.min(100.0, body == null ? DEFAULT_MAX_DROP_DELTA : toDouble(body.get("maxDropDelta"), DEFAULT_MAX_DROP_DELTA)));
        boolean notify = body == null || toBool(body.get("notifyOnRegression"), true);

        String id = "sch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        Timestamp nextRun = enabled ? Timestamp.valueOf(LocalDateTime.now().plusHours(intervalHours)) : null;

        jdbc.update("""
                INSERT INTO ai_eval_regression_schedule
                  (id, suite_id, enabled, mode, interval_hours, min_pass_rate, max_drop_delta,
                   notify_on_regression, next_run_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                  enabled=VALUES(enabled),
                  mode=VALUES(mode),
                  interval_hours=VALUES(interval_hours),
                  min_pass_rate=VALUES(min_pass_rate),
                  max_drop_delta=VALUES(max_drop_delta),
                  notify_on_regression=VALUES(notify_on_regression),
                  next_run_at=VALUES(next_run_at),
                  updated_by=VALUES(updated_by),
                  updated_at=NOW()
                """, id, suiteId.trim(), enabled ? 1 : 0, mode, intervalHours,
                BigDecimal.valueOf(minPassRate).setScale(2, RoundingMode.HALF_UP),
                BigDecimal.valueOf(maxDropDelta).setScale(2, RoundingMode.HALF_UP),
                notify ? 1 : 0, nextRun, adminId);

        return listSchedules().stream()
                .filter(s -> suiteId.trim().equals(s.get("suiteId")))
                .findFirst()
                .orElseThrow();
    }

    public Map<String, Object> triggerNow(String suiteId, Long adminId) {
        ensureTable();
        Map<String, Object> schedule = listSchedules().stream()
                .filter(s -> suiteId.equals(s.get("suiteId")))
                .findFirst()
                .orElseThrow(() -> new BusinessException("评测集不存在"));

        String mode = strOr(schedule.get("mode"), "lexical");
        int intervalHours = toInt(schedule.get("intervalHours"), DEFAULT_INTERVAL_HOURS);
        double minPassRate = toDouble(schedule.get("minPassRate"), DEFAULT_MIN_PASS_RATE);
        double maxDropDelta = toDouble(schedule.get("maxDropDelta"), DEFAULT_MAX_DROP_DELTA);
        boolean notify = toBool(schedule.get("notifyOnRegression"), true);
        boolean enabled = toBool(schedule.get("enabled"), false);
        String suiteName = strOr(schedule.get("suiteName"), suiteId);

        Double prevPassRate = findPreviousPassRate(suiteId, mode);
        String status;
        String summary;
        String runId = null;

        try {
            Map<String, Object> run = evalCenter.runSuite(suiteId, mode, 5, adminId);
            runId = str(run.get("id"));
            int total = toInt(run.get("totalCases"), 0);
            int passed = toInt(run.get("passedCases"), 0);
            double passRate = total > 0 ? round2(passed * 100.0 / total) : 0.0;

            RegressionCheck check = evaluateRegression(passRate, minPassRate, prevPassRate, maxDropDelta);
            status = check.regressed() ? "regressed" : "passed";
            summary = check.summary();

            if (check.regressed() && notify) {
                recordRegressionAlert(suiteId, suiteName, mode, runId, passRate, prevPassRate, check.summary());
            }
        } catch (Exception e) {
            status = "error";
            summary = "回归执行失败: " + e.getMessage();
            log.warn("评测定时回归失败: suiteId={}, err={}", suiteId, e.getMessage());
        }

        Timestamp nextRun = enabled ? Timestamp.valueOf(LocalDateTime.now().plusHours(intervalHours)) : null;
        String rowId = "sch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        jdbc.update("""
                INSERT INTO ai_eval_regression_schedule
                  (id, suite_id, enabled, mode, interval_hours, min_pass_rate, max_drop_delta,
                   notify_on_regression, last_run_at, last_run_id, last_status, last_summary, next_run_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW(), ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                  last_run_at=NOW(),
                  last_run_id=VALUES(last_run_id),
                  last_status=VALUES(last_status),
                  last_summary=VALUES(last_summary),
                  next_run_at=VALUES(next_run_at),
                  updated_at=NOW()
                """, rowId, suiteId, enabled ? 1 : 0, mode, intervalHours,
                BigDecimal.valueOf(minPassRate).setScale(2, RoundingMode.HALF_UP),
                BigDecimal.valueOf(maxDropDelta).setScale(2, RoundingMode.HALF_UP),
                notify ? 1 : 0, runId, status, truncate(summary, 480), nextRun, adminId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("suiteId", suiteId);
        result.put("runId", runId);
        result.put("status", status);
        result.put("summary", summary);
        result.put("mode", mode);
        result.put("previousPassRate", prevPassRate);
        return result;
    }

    @Scheduled(fixedDelay = 300_000L, initialDelay = 120_000L)
    public void runDueSchedules() {
        ensureTable();
        try {
            List<Map<String, Object>> due = jdbc.queryForList("""
                    SELECT suite_id FROM ai_eval_regression_schedule
                    WHERE enabled = 1 AND next_run_at IS NOT NULL AND next_run_at <= NOW()
                    """);
            for (Map<String, Object> row : due) {
                String suiteId = str(row.get("suite_id"));
                if (!suiteId.isEmpty()) {
                    triggerNow(suiteId, null);
                }
            }
        } catch (Exception e) {
            log.debug("定时评测回归轮询跳过: {}", e.getMessage());
        }
    }

    static RegressionCheck evaluateRegression(double passRate,
                                              double minPassRate,
                                              Double prevPassRate,
                                              double maxDropDelta) {
        if (passRate < minPassRate) {
            return new RegressionCheck(true,
                    String.format("通过率 %.2f%% 低于阈值 %.2f%%", passRate, minPassRate));
        }
        if (prevPassRate != null && (prevPassRate - passRate) > maxDropDelta) {
            return new RegressionCheck(true,
                    String.format("通过率 %.2f%% 较上次 %.2f%% 回退 %.2f%%（超过容忍 %.2f%%）",
                            passRate, prevPassRate, prevPassRate - passRate, maxDropDelta));
        }
        String deltaText = prevPassRate == null
                ? "首次基线"
                : String.format("较上次 %+.2f%%", passRate - prevPassRate);
        return new RegressionCheck(false,
                String.format("通过率 %.2f%%（阈值 %.2f%%，%s）", passRate, minPassRate, deltaText));
    }

    private Double findPreviousPassRate(String suiteId, String mode) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT total_cases, passed_cases FROM ai_eval_run
                    WHERE suite_id=? AND mode=? ORDER BY created_at DESC LIMIT 1
                    """, suiteId, mode);
            if (rows.isEmpty()) return null;
            int total = toInt(rows.get(0).get("total_cases"), 0);
            int passed = toInt(rows.get(0).get("passed_cases"), 0);
            return total > 0 ? round2(passed * 100.0 / total) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void recordRegressionAlert(String suiteId,
                                       String suiteName,
                                       String mode,
                                       String runId,
                                       double passRate,
                                       Double prevPassRate,
                                       String reason) {
        try {
            String title = "RAG 质量回归退化告警：" + suiteName;
            String content = String.format("评测集「%s」(%s 模式) 批次 %s 检测到质量退化：%s（当前 %.2f%%%s）",
                    suiteName, mode, runId, reason, passRate,
                    prevPassRate == null ? "" : String.format("，上次 %.2f%%", prevPassRate));
            jdbc.update("""
                    INSERT INTO wecom_alert_log (alert_type, tier, target_id, recipients, title, content, delivered)
                    VALUES ('eval_regression', 'urgent', ?, 'admin', ?, ?, 0)
                    """, suiteId, truncate(title, 180), truncate(content, 1000));
        } catch (Exception e) {
            log.debug("写入回归告警日志失败: {}", e.getMessage());
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String strOr(Object o, String fallback) {
        String s = str(o);
        return s.isEmpty() ? fallback : s;
    }

    private static boolean toBool(Object o, boolean fallback) {
        if (o == null) return fallback;
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(o).trim().toLowerCase();
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        return fallback;
    }

    private static int toInt(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(str(o)); } catch (Exception e) { return fallback; }
    }

    private static double toDouble(Object o, double fallback) {
        if (o instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(str(o)); } catch (Exception e) { return fallback; }
    }

    record RegressionCheck(boolean regressed, String summary) {}
}
