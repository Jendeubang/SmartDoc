package com.javaee.aiservice.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Operations & Database Health Service for AIOps Dashboard
 * (modeled on InfoHub internal/extension/observability/ops_health.go).
 */
@Service
public class OpsHealthService {
    private static final long TLS_CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final int TLS_TIMEOUT_MS = 3_000;

    private static final Map<String, String> TABLE_LABELS = Map.ofEntries(
            Map.entry("document", "文档主表"),
            Map.entry("knowledge_base", "知识库"),
            Map.entry("kb_folder", "知识库目录"),
            Map.entry("kb_chat_message", "问答消息"),
            Map.entry("kb_chat_conversation", "问答会话"),
            Map.entry("ai_rag_trace", "问答链路 Trace"),
            Map.entry("qa_feedback", "问答反馈/盲区"),
            Map.entry("kb_faq_entry", "FAQ 专库条目"),
            Map.entry("kb_glossary_term", "自定义术语词典"),
            Map.entry("ai_eval_run", "评测历史批次"),
            Map.entry("audit_log", "安全审计日志"),
            Map.entry("wecom_alert_log", "企微告警日志"),
            Map.entry("user", "企业成员账号")
    );

    private final JdbcTemplate jdbc;
    private volatile CachedTls cachedTls;

    public OpsHealthService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> getOpsHealth(int days, String tlsTargetParam) {
        int safeDays = Math.max(1, Math.min(days, 90));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", safeDays);
        out.put("sla", computeTraceSla(safeDays));
        out.put("database", collectDatabaseHealth());
        String target = (tlsTargetParam != null && !tlsTargetParam.isBlank())
                ? tlsTargetParam.trim()
                : System.getenv().getOrDefault("SMARTDOC_TLS_CHECK_HOST", "").trim();
        out.put("tls", checkTlsCertificate(target));
        out.put("checkedAt", Instant.now().toString());
        return out;
    }

    Map<String, Object> computeTraceSla(int days) {
        List<Long> durations = new ArrayList<>();
        int errorTraces = 0;
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT duration_ms, status FROM ai_rag_trace
                    WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                    """, days);
            for (Map<String, Object> r : rows) {
                long ms = toLong(r.get("duration_ms"), 0L);
                durations.add(Math.max(0L, ms));
                String status = r.get("status") == null ? "" : String.valueOf(r.get("status")).trim().toLowerCase(Locale.ROOT);
                if (!"success".equals(status) && !status.isEmpty()) {
                    errorTraces++;
                }
            }
        } catch (Exception ignored) { }

        Map<String, Object> sla = calculateSlaStats(durations, errorTraces, days);
        List<Map<String, Object>> slowTraces = new ArrayList<>();
        try {
            slowTraces = jdbc.queryForList("""
                    SELECT t.trace_id AS traceId,
                           COALESCE(NULLIF(u.nickname,''), u.username, '系统') AS userName,
                           COALESCE(k.name, t.knowledge_base_id, '默认知识库') AS kbName,
                           t.duration_ms AS durationMs,
                           t.status,
                           t.model_name AS modelName,
                           t.route_provider AS routeProvider,
                           t.error_message AS errorMessage,
                           LEFT(t.question, 120) AS question,
                           t.created_at AS createdAt
                    FROM ai_rag_trace t
                    LEFT JOIN `user` u ON u.id = t.user_id
                    LEFT JOIN knowledge_base k ON k.id = t.knowledge_base_id
                    WHERE t.created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                    ORDER BY (t.status <> 'success') DESC, t.duration_ms DESC
                    LIMIT 10
                    """, days);
        } catch (Exception ignored) { }
        sla.put("slowTraces", slowTraces);
        return sla;
    }

    static Map<String, Object> calculateSlaStats(List<Long> rawDurations, int errorTraces, int days) {
        List<Long> sorted = new ArrayList<>(rawDurations == null ? List.of() : rawDurations);
        Collections.sort(sorted);
        int total = sorted.size();
        long avgMs = 0L;
        if (total > 0) {
            long sum = 0L;
            for (long v : sorted) sum += v;
            avgMs = Math.round((double) sum / total);
        }
        double errorRate = total > 0 ? Math.round((errorTraces * 10000.0) / total) / 100.0 : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", days);
        out.put("totalTraces", total);
        out.put("errorTraces", errorTraces);
        out.put("errorRate", errorRate);
        out.put("avgMs", avgMs);
        out.put("p50Ms", percentile(sorted, 0.50));
        out.put("p95Ms", percentile(sorted, 0.95));
        out.put("p99Ms", percentile(sorted, 0.99));
        return out;
    }

    static long percentile(List<Long> sorted, double p) {
        if (sorted == null || sorted.isEmpty()) return 0L;
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    Map<String, Object> collectDatabaseHealth() {
        Map<String, Object> db = new LinkedHashMap<>();
        db.put("driver", "mysql");
        int connected = 0;
        int running = 0;
        int maxConnections = 0;
        long totalBytes = 0L;
        List<Map<String, Object>> tableStats = new ArrayList<>();

        try {
            List<Map<String, Object>> statusRows = jdbc.queryForList(
                    "SHOW GLOBAL STATUS WHERE Variable_name IN ('Threads_connected','Threads_running')");
            for (Map<String, Object> row : statusRows) {
                String name = String.valueOf(row.get("Variable_name"));
                int val = (int) toLong(row.get("Value"), 0L);
                if ("Threads_connected".equalsIgnoreCase(name)) connected = val;
                if ("Threads_running".equalsIgnoreCase(name)) running = val;
            }
        } catch (Exception ignored) { }

        try {
            List<Map<String, Object>> varRows = jdbc.queryForList("SHOW VARIABLES LIKE 'max_connections'");
            if (!varRows.isEmpty()) {
                maxConnections = (int) toLong(varRows.get(0).get("Value"), 0L);
            }
        } catch (Exception ignored) { }

        try {
            List<Map<String, Object>> tables = jdbc.queryForList("""
                    SELECT TABLE_NAME AS tableName,
                           COALESCE(TABLE_ROWS, 0) AS rowCount,
                           COALESCE(DATA_LENGTH, 0) + COALESCE(INDEX_LENGTH, 0) AS totalBytes
                    FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA = DATABASE()
                    ORDER BY (COALESCE(DATA_LENGTH, 0) + COALESCE(INDEX_LENGTH, 0)) DESC
                    LIMIT 12
                    """);
            for (Map<String, Object> t : tables) {
                String tn = String.valueOf(t.get("tableName"));
                long bytes = toLong(t.get("totalBytes"), 0L);
                totalBytes += bytes;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("tableName", tn);
                item.put("label", TABLE_LABELS.getOrDefault(tn, tn));
                item.put("rowCount", toLong(t.get("rowCount"), 0L));
                item.put("totalBytes", bytes);
                tableStats.add(item);
            }
        } catch (Exception ignored) { }

        double usagePct = maxConnections > 0 ? Math.round((connected * 10000.0) / maxConnections) / 100.0 : 0.0;
        db.put("dbSizeBytes", totalBytes);
        db.put("activeConnections", running);
        db.put("connectedThreads", connected);
        db.put("maxConnections", maxConnections);
        db.put("connectionUsagePct", usagePct);
        db.put("tableStats", tableStats);
        return db;
    }

    Map<String, Object> checkTlsCertificate(String rawTarget) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (rawTarget == null || rawTarget.isBlank()) {
            out.put("status", "unconfigured");
            out.put("target", "");
            out.put("daysLeft", -1);
            return out;
        }
        CachedTls cached = cachedTls;
        long now = System.currentTimeMillis();
        if (cached != null && rawTarget.equals(cached.target) && (now - cached.checkedAtMs) < TLS_CACHE_TTL_MS) {
            return cached.data;
        }

        String host = rawTarget;
        int port = 443;
        try {
            if (rawTarget.contains("://")) {
                URI uri = URI.create(rawTarget);
                if (uri.getHost() != null) host = uri.getHost();
                if (uri.getPort() > 0) port = uri.getPort();
            } else if (rawTarget.contains(":")) {
                String[] parts = rawTarget.split(":");
                host = parts[0].trim();
                port = Integer.parseInt(parts[1].trim());
            }
        } catch (Exception e) {
            out.put("status", "error");
            out.put("target", rawTarget);
            out.put("error", "地址格式无效");
            return out;
        }

        out.put("target", host + ":" + port);
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (SSLSocket socket = (SSLSocket) factory.createSocket()) {
            socket.connect(new InetSocketAddress(host, port), TLS_TIMEOUT_MS);
            socket.setSoTimeout(TLS_TIMEOUT_MS);
            socket.startHandshake();
            SSLSession session = socket.getSession();
            Certificate[] certs = session.getPeerCertificates();
            if (certs.length > 0 && certs[0] instanceof X509Certificate x509) {
                Instant notAfter = x509.getNotAfter().toInstant();
                long daysLeft = ChronoUnit.DAYS.between(Instant.now(), notAfter);
                out.put("subject", x509.getSubjectX500Principal().getName());
                out.put("issuer", x509.getIssuerX500Principal().getName());
                out.put("notAfter", notAfter.toString());
                out.put("daysLeft", daysLeft);
                out.put("status", daysLeft <= 7 ? "critical" : daysLeft <= 30 ? "warning" : "ok");
            } else {
                out.put("status", "error");
                out.put("error", "未获取到有效 X509 证书");
            }
        } catch (Exception e) {
            out.put("status", "error");
            out.put("daysLeft", -1);
            out.put("error", e.getMessage());
        }
        cachedTls = new CachedTls(rawTarget, out, now);
        return out;
    }

    private static long toLong(Object v, long fallback) {
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception e) { return fallback; }
    }

    private record CachedTls(String target, Map<String, Object> data, long checkedAtMs) {}
}
