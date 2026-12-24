package com.javaee.documentservice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.documentservice.security.RequestUserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes and reads the small, central action audit used by the governance UI.
 * It deliberately stores metadata only and never records document bodies or secrets.
 */
@Service
public class AuditService {
    private final JdbcTemplate jdbc;
    private final RequestUserContext users;
    private final ObjectMapper json = new ObjectMapper();

    public AuditService(JdbcTemplate jdbc, RequestUserContext users) {
        this.jdbc = jdbc;
        this.users = users;
    }

    public void log(String action, String targetType, String targetId, Map<String, Object> detail) {
        log(action, targetType, targetId, "success", detail);
    }

    public void log(String action, String targetType, String targetId, String outcome, Map<String, Object> detail) {
        try {
            Long userId = users.getCurrentUserId().orElse(null);
            String name = null;
            if (userId != null) {
                try {
                    name = jdbc.queryForObject("SELECT username FROM `user` WHERE id=?", String.class, userId);
                } catch (Exception ignored) {
                    name = String.valueOf(userId);
                }
            }
            HttpServletRequest request = currentRequest();
            String method = request == null ? null : request.getMethod();
            String path = request == null ? null : request.getRequestURI();
            String ip = clientIp(request);
            String detailJson = detail == null ? null : json.writeValueAsString(detail);
            jdbc.update("""
                    INSERT INTO sys_audit_log
                      (actor_user_id, actor_name, actor_role, action, target_type, target_id,
                       request_method, request_path, client_ip, outcome, detail_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, userId, name, users.getCurrentRole(), action, targetType, targetId,
                    method, path, ip, outcome == null ? "success" : outcome, detailJson);
        } catch (Exception ignored) {
            // Audit must not break the business operation; failures are visible in application logs.
        }
    }

    public Map<String, Object> page(String keyword, String action, String outcome,
                                    String from, String to, int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(1, page);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (action LIKE ? OR target_id LIKE ? OR actor_name LIKE ? OR detail_json LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like); args.add(like); args.add(like); args.add(like);
        }
        if (action != null && !action.isBlank()) { where.append(" AND action = ?"); args.add(action); }
        if (outcome != null && !outcome.isBlank()) { where.append(" AND outcome = ?"); args.add(outcome); }
        if (from != null && !from.isBlank()) { where.append(" AND created_at >= ?"); args.add(from + " 00:00:00"); }
        if (to != null && !to.isBlank()) { where.append(" AND created_at <= ?"); args.add(to + " 23:59:59"); }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM sys_audit_log" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> records = jdbc.query(
                "SELECT id, actor_user_id AS actorUserId, actor_name AS actorName, actor_role AS actorRole, action, target_type AS targetType, target_id AS targetId, request_method AS requestMethod, request_path AS requestPath, client_ip AS clientIp, outcome, detail_json AS detailJson, created_at AS createdAt FROM sys_audit_log" + where + " ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getObject("id"));
                    row.put("actorUserId", rs.getObject("actorUserId"));
                    row.put("actorName", rs.getObject("actorName"));
                    row.put("actorRole", rs.getObject("actorRole"));
                    row.put("action", rs.getObject("action"));
                    row.put("targetType", rs.getObject("targetType"));
                    row.put("targetId", rs.getObject("targetId"));
                    row.put("requestMethod", rs.getObject("requestMethod"));
                    row.put("requestPath", rs.getObject("requestPath"));
                    row.put("clientIp", rs.getObject("clientIp"));
                    row.put("outcome", rs.getObject("outcome"));
                    row.put("detailJson", rs.getObject("detailJson"));
                    row.put("createdAt", rs.getTimestamp("createdAt"));
                    try {
                        if (row.get("detailJson") != null) row.put("detail", json.readValue(String.valueOf(row.get("detailJson")), Map.class));
                    } catch (Exception ignored) { }
                    return row;
                }, pageArgs.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("records", records);
        out.put("total", total == null ? 0 : total);
        out.put("page", safePage);
        out.put("size", safeSize);
        return out;
    }

    private HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest() : null;
    }

    private String clientIp(HttpServletRequest request) {
        if (request == null) return null;
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        return request.getRemoteAddr();
    }
}
