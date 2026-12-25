package com.javaee.aiservice.wecom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Proactive WeCom alerts & ops patrol (modeled on InfoHub wecomnotify):
 * - 3-tier controlled document expiry alerts (expired / <=7d urgent / <=30d warning) with daily deduplication
 * - Controlled document approval reminder
 * - Hourly RAG failure-rate spike & failed document parse patrol
 */
@Service
public class WeComNotifyService {
    private static final Logger log = LoggerFactory.getLogger(WeComNotifyService.class);
    private static final String EXPIRY_DEDUPE_PREFIX = "wecom:alert:expiry:";
    private static final String OPS_DEDUPE_PREFIX = "wecom:alert:ops:";

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final WeComMessageSender sender;
    private final Set<String> localDedupe = ConcurrentHashMap.newKeySet();

    public WeComNotifyService(JdbcTemplate jdbc, StringRedisTemplate redis, WeComMessageSender sender) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.sender = sender;
    }

    /**
     * Daily 09:00 controlled document 3-tier expiry alert scan (filters deleted documents, dedupes daily).
     */
    @Scheduled(cron = "${wecom.notify.expiry-cron:0 0 9 * * ?}")
    public void scheduledExpiryScan() {
        try {
            scanExpiringDocuments(LocalDate.now());
        } catch (Exception e) {
            log.warn("[WeComNotify] 受控文档临期巡检失败: {}", e.getMessage());
        }
    }

    public Map<String, Object> scanExpiringDocuments(LocalDate today) {
        LocalDate horizon = today.plusDays(30);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT g.document_id, g.doc_no, g.doc_version, g.effective_to, g.owner_user_id,
                       d.title, u.wecom_user_id AS owner_wecom_id, u.status AS owner_status
                FROM document_governance g
                JOIN document d ON d.id = g.document_id AND d.status = 'active'
                LEFT JOIN `user` u ON u.id = g.owner_user_id
                WHERE g.status = 'published'
                  AND g.effective_to IS NOT NULL
                  AND g.effective_to <= ?
                ORDER BY g.effective_to ASC
                """, Date.valueOf(horizon));

        int expiredCount = 0;
        int urgentCount = 0;
        int warningCount = 0;
        int dispatched = 0;
        List<Map<String, Object>> items = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            LocalDate effectiveTo = toLocalDate(row.get("effective_to"));
            if (effectiveTo == null) continue;
            long daysLeft = ChronoUnit.DAYS.between(today, effectiveTo);
            ExpiryTier tier = classifyExpiryTier(daysLeft);
            if (tier == ExpiryTier.EXPIRED) expiredCount++;
            else if (tier == ExpiryTier.URGENT) urgentCount++;
            else warningCount++;

            String docId = str(row.get("document_id"));
            String dedupeKey = EXPIRY_DEDUPE_PREFIX + docId + ":" + tier.code + ":" + today;
            if (!acquireDedupe(dedupeKey, Duration.ofHours(36))) {
                continue;
            }

            String docNo = strOr(row.get("doc_no"), docId);
            String version = strOr(row.get("doc_version"), "A/0");
            String title = strOr(row.get("title"), "未命名文档");
            String statusLine = daysLeft < 0
                    ? "已逾期 **" + (-daysLeft) + "** 天（失效日期：" + effectiveTo + "）"
                    : "到期日期：" + effectiveTo + "（剩余 **" + daysLeft + "** 天）";

            String md = tier.header + "\n"
                    + "> 文档：《" + title + "》\n"
                    + "> 编号：" + docNo + " (" + version + ")\n"
                    + "> 状态：" + statusLine + "\n\n"
                    + "请文档负责人及时前往「文档治理台」完成续期、换版发布或归档停用。";

            List<String> recipients = resolveRecipients(row.get("owner_wecom_id"), row.get("owner_status"));
            boolean sent = sender.sendMarkdown(recipients, md);
            logAlert("doc_expiry", tier.code, docId, recipients, tier.header, md, sent);
            dispatched++;
            items.add(Map.of("documentId", docId, "docNo", docNo, "tier", tier.code, "daysLeft", daysLeft, "delivered", sent));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scanned", rows.size());
        out.put("expired", expiredCount);
        out.put("urgent", urgentCount);
        out.put("warning", warningCount);
        out.put("dispatched", dispatched);
        out.put("items", items);
        return out;
    }

    /**
     * Ops patrol: checks recent 1-hour RAG failure spike and failed document parses.
     */
    @Scheduled(fixedDelayString = "${wecom.notify.ops-interval-ms:600000}")
    public void scheduledOpsPatrol() {
        try {
            runOpsPatrol();
        } catch (Exception e) {
            log.warn("[WeComNotify] 运维巡检异常: {}", e.getMessage());
        }
    }

    public Map<String, Object> runOpsPatrol() {
        Map<String, Object> traceStats = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(CASE WHEN status='failed' THEN 1 ELSE 0 END), 0) AS failed
                FROM ai_rag_trace
                WHERE created_at >= DATE_SUB(NOW(), INTERVAL 1 HOUR)
                """);
        long totalTraces = ((Number) traceStats.getOrDefault("total", 0)).longValue();
        long failedTraces = ((Number) traceStats.getOrDefault("failed", 0)).longValue();

        Integer failedDocs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM document WHERE status='active' AND parse_status='failed'", Integer.class);
        int parseFailedCount = failedDocs == null ? 0 : failedDocs;

        List<String> alerts = new ArrayList<>();
        List<String> admins = resolveActiveAdminWeComIds();
        String hourSlot = String.valueOf(System.currentTimeMillis() / 3_600_000L);

        if (failedTraces >= 5 && totalTraces > 0 && (failedTraces * 100.0 / totalTraces) >= 30.0) {
            if (acquireDedupe(OPS_DEDUPE_PREFIX + "rag_spike:" + hourSlot, Duration.ofHours(2))) {
                String md = "**【运维主动告警：问答链路报错激增】**\n"
                        + "> 近 1 小时问答总数：" + totalTraces + "\n"
                        + "> 失败次数：" + failedTraces + "（失败率 " + Math.round(failedTraces * 100.0 / totalTraces) + "%）\n\n"
                        + "请前往「系统监控」检查本地 Ollama 或云端模型服务连通性。";
                boolean sent = sender.sendMarkdown(admins, md);
                logAlert("ops_rag_spike", "urgent", "rag_trace", admins, "问答链路报错激增", md, sent);
                alerts.add("rag_spike");
            }
        }

        if (parseFailedCount > 0) {
            if (acquireDedupe(OPS_DEDUPE_PREFIX + "parse_failed:" + hourSlot, Duration.ofHours(2))) {
                String md = "**【运维巡检：存在文档解析失败】**\n"
                        + "> 当前解析失败文档数：" + parseFailedCount + "\n\n"
                        + "请前往知识库详情页查看失败原因并点击重建索引。";
                boolean sent = sender.sendMarkdown(admins, md);
                logAlert("ops_parse_failed", "warning", "document_parse", admins, "存在文档解析失败", md, sent);
                alerts.add("parse_failed");
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recentTraces", totalTraces);
        out.put("recentFailedTraces", failedTraces);
        out.put("parseFailedDocuments", parseFailedCount);
        out.put("triggeredAlerts", alerts);
        return out;
    }

    /**
     * Triggered by document-service when a controlled document transitions
     * (submit_review / approve / reject / expire / deactivate).
     */
    public Map<String, Object> notifyGovernanceTransition(String action, Map<String, Object> doc) {
        String safeAction = str(action).toLowerCase();
        String documentId = str(doc.get("documentId"));
        String title = strOr(doc.get("title"), "未命名文档");
        String docNo = strOr(doc.get("docNo"), documentId);
        String docVersion = strOr(doc.get("docVersion"), "A/0");
        String reason = str(doc.get("reason"));
        Long ownerUserId = doc.get("ownerUserId") instanceof Number n ? n.longValue() : null;

        String header;
        String tier;
        List<String> recipients;
        switch (safeAction) {
            case "submit_review" -> {
                header = "**【受控文档待审核提醒】**";
                tier = "urgent";
                recipients = resolveActiveAdminWeComIds();
            }
            case "approve" -> {
                header = "**【受控文档已审核通过发布】**";
                tier = "info";
                recipients = resolveUserWeComIdsByLocalId(ownerUserId);
            }
            case "reject" -> {
                header = "**【受控文档审核被驳回】**";
                tier = "warning";
                recipients = resolveUserWeComIdsByLocalId(ownerUserId);
            }
            case "expire", "deactivate" -> {
                header = "**【受控文档已停用/失效通知】**";
                tier = "warning";
                recipients = resolveUserWeComIdsByLocalId(ownerUserId);
            }
            default -> {
                return Map.of("notified", false, "reason", "ignored_action");
            }
        }
        StringBuilder md = new StringBuilder();
        md.append(header).append("\n")
                .append("> 文档：《").append(title).append("》\n")
                .append("> 编号：").append(docNo).append(" (").append(docVersion).append(")\n")
                .append("> 状态：").append(strOr(doc.get("status"), safeAction));
        if (!reason.isEmpty()) {
            md.append("\n> 说明：").append(reason);
        }
        md.append("\n\n请前往「文档治理台」查看详情。");

        boolean delivered = sender.sendMarkdown(recipients, md.toString());
        logAlert("governance_" + safeAction, tier, documentId, recipients, header, md.toString(), delivered);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notified", true);
        out.put("action", safeAction);
        out.put("recipients", recipients);
        out.put("delivered", delivered);
        return out;
    }

    private List<String> resolveUserWeComIdsByLocalId(Long localUserId) {
        if (localUserId != null) {
            try {
                List<String> ids = jdbc.query(
                        "SELECT wecom_user_id FROM `user` WHERE id=? AND status=1 AND wecom_user_id IS NOT NULL AND wecom_user_id <> ''",
                        (rs, n) -> rs.getString("wecom_user_id"), localUserId);
                if (!ids.isEmpty()) return ids;
            } catch (Exception ignored) { }
        }
        return resolveActiveAdminWeComIds();
    }

    /**
     * Real-device push test via WeCom Group Robot Webhook (zero-domain, zero-ICP).
     */
    public Map<String, Object> sendWebhookTest(String webhookUrl, String mode, String customContent) {
        String safeMode = str(mode).toLowerCase();
        String title;
        String markdown;
        if (customContent != null && !customContent.isBlank()) {
            title = "SmartDoc 知识库真机推送";
            markdown = customContent.trim();
        } else if ("approval_demo".equals(safeMode)) {
            title = "受控文档待审核提醒";
            markdown = "**【SmartDoc 受控文档待审核提醒】**\n"
                    + "> 文档：《2026年员工休假与差旅报销规范.docx》\n"
                    + "> 编号：DOC-HR-2026 (A/1)\n"
                    + "> 所属空间：企业默认空间（已开启权限隔离）\n"
                    + "> 状态：<font color=\"warning\">待管理员审核发布</font>\n\n"
                    + "请管理员前往 SmartDoc「文档治理台」完成审核。";
        } else if ("expiry_demo".equals(safeMode)) {
            title = "受控文档紧急临期提醒";
            markdown = "**【SmartDoc 受控文档紧急临期提醒（≤7天）】**\n"
                    + "> 文档：《信息安全与涉密数据分级管理办法.docx》\n"
                    + "> 编号：DOC-SEC-008 (B/0)\n"
                    + "> 状态：<font color=\"warning\">剩余 3 天到期</font>\n\n"
                    + "到期后文档将自动从 RAG 检索池下架，请及时续期或换版发布。";
        } else {
            title = "企微群机器人连通测试";
            markdown = "**【SmartDoc 企业知识中台 · 企微群机器人已连通】**\n"
                    + "> 推送模式：<font color=\"info\">群机器人 Webhook（免域名 / 免备案）</font>\n"
                    + "> 本地涉密模型：Ollama `qwen2.5:3b`（父子分段 + 关键词扩展）\n"
                    + "> 空间架构：InfoHub 四表空间权限隔离已就绪\n\n"
                    + "后续受控文档审批、临期三级预警、运维异常巡检及知识问答卡片均会自动实时推送到本群。";
        }

        WeComMessageSender.WebhookResult res = sender.sendGroupWebhookMarkdown(webhookUrl, markdown);
        logAlert("webhook_" + (safeMode.isEmpty() ? "test" : safeMode), "info", "group_webhook",
                List.of("group_webhook"), title, markdown, res.delivered());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("delivered", res.delivered());
        out.put("errcode", res.errcode());
        out.put("errmsg", res.errmsg());
        out.put("title", title);
        out.put("message", res.delivered()
                ? "真机推送成功！请查看您的企业微信群消息。"
                : ("推送失败（errcode=" + res.errcode() + "）：" + res.errmsg()));
        return out;
    }

    public List<Map<String, Object>> listAlertLogs(int limit) {
        int safe = Math.max(1, Math.min(limit, 100));
        return jdbc.query("""
                SELECT id, alert_type AS alertType, tier, target_id AS targetId, recipients, title, content, delivered, created_at AS createdAt
                FROM wecom_alert_log ORDER BY id DESC LIMIT ?
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("alertType", rs.getString("alertType"));
            row.put("tier", rs.getString("tier"));
            row.put("targetId", rs.getString("targetId"));
            row.put("recipients", rs.getString("recipients"));
            row.put("title", rs.getString("title"));
            row.put("content", rs.getString("content"));
            row.put("delivered", rs.getBoolean("delivered"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            return row;
        }, safe);
    }

    public static ExpiryTier classifyExpiryTier(long daysLeft) {
        if (daysLeft < 0) return ExpiryTier.EXPIRED;
        if (daysLeft <= 7) return ExpiryTier.URGENT;
        return ExpiryTier.WARNING;
    }

    private List<String> resolveRecipients(Object ownerWeComId, Object ownerStatus) {
        String owner = str(ownerWeComId);
        boolean active = ownerStatus instanceof Number n && n.intValue() == 1;
        if (!owner.isEmpty() && active) {
            return List.of(owner);
        }
        return resolveActiveAdminWeComIds();
    }

    private List<String> resolveActiveAdminWeComIds() {
        try {
            return jdbc.query("""
                    SELECT wecom_user_id FROM `user`
                    WHERE status=1 AND LOWER(role)='admin' AND wecom_user_id IS NOT NULL AND wecom_user_id <> ''
                    """, (rs, n) -> rs.getString("wecom_user_id"));
        } catch (Exception e) {
            return List.of();
        }
    }

    private boolean acquireDedupe(String key, Duration ttl) {
        if (redis != null) {
            try {
                Boolean ok = redis.opsForValue().setIfAbsent(key, "1", ttl);
                return Boolean.TRUE.equals(ok);
            } catch (Exception ignored) { }
        }
        return localDedupe.add(key);
    }

    private void logAlert(String type, String tier, String targetId, List<String> recipients,
                          String title, String content, boolean delivered) {
        try {
            String rec = recipients == null ? "" : String.join(",", recipients);
            jdbc.update("""
                    INSERT INTO wecom_alert_log (alert_type, tier, target_id, recipients, title, content, delivered)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, type, tier, targetId, rec, title, content, delivered ? 1 : 0);
        } catch (Exception ignored) { }
    }

    private LocalDate toLocalDate(Object v) {
        if (v == null) return null;
        if (v instanceof Date d) return d.toLocalDate();
        if (v instanceof LocalDate ld) return ld;
        try { return LocalDate.parse(String.valueOf(v).substring(0, 10)); } catch (Exception e) { return null; }
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }

    public enum ExpiryTier {
        EXPIRED("expired", "**【受控文档已逾期告警】**"),
        URGENT("urgent", "**【受控文档紧急临期提醒（≤7天）】**"),
        WARNING("warning", "**【受控文档常规临期预警（≤30天）】**");

        public final String code;
        public final String header;

        ExpiryTier(String code, String header) {
            this.code = code;
            this.header = header;
        }
    }
}
