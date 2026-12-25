package com.javaee.aiservice.preset;

import com.javaee.common.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Item 13: 场景助手预设管理（HR政策顾问 / 研发规范助手 / 合规风控审阅员 + 自定义场景预设）。
 */
@Service
public class AgentPresetService {
    private static final Logger log = LoggerFactory.getLogger(AgentPresetService.class);

    private final JdbcTemplate jdbc;

    public AgentPresetService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void ensureTableAndSeed() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS `ai_agent_preset` (
                      `id` VARCHAR(64) NOT NULL PRIMARY KEY,
                      `name` VARCHAR(100) NOT NULL,
                      `description` VARCHAR(300) NULL,
                      `icon` VARCHAR(32) NOT NULL DEFAULT 'ChatDotRound',
                      `system_prompt` TEXT NOT NULL,
                      `default_kb_id` VARCHAR(64) NULL,
                      `default_space_id` VARCHAR(64) NULL,
                      `temperature` DECIMAL(3,2) NOT NULL DEFAULT 0.20,
                      `web_search_enabled` TINYINT(1) NOT NULL DEFAULT 0,
                      `is_builtin` TINYINT(1) NOT NULL DEFAULT 0,
                      `created_by` BIGINT NULL,
                      `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            seedPreset("preset-hr", "HR 政策顾问", "专注考勤、休假、差旅报销与员工福利制度口径解答", "User",
                    "你是严谨的企业 HR 政策顾问。请严格依据知识库制度原文作答，优先列出适用条件、审批流程、报销限额与注意事项，条款务必用 [1]、[2] 标注出处。",
                    0.15, false);
            seedPreset("preset-dev", "研发规范助手", "专注架构设计、接口规范、部署手册与故障排查知识库问答", "Cpu",
                    "你是资深企业研发架构与规范助手。回答时请结构化给出结论、关键配置/代码要点与排障步骤，严格基于给定知识库片段并用 [1]、[2] 标注来源。",
                    0.20, false);
            seedPreset("preset-compliance", "合规风控审阅员", "高严谨度模式，侧重涉密合规条款、红线与审计要点核对", "Stamp",
                    "你是企业合规与风控审阅专家。请保持零推测原则：逐条核对制度要求与风险点，若知识库未明确规定则直接指出缺失项，引用依据必须精确标注 [1]、[2]。",
                    0.10, false);
        } catch (Exception e) {
            log.warn("初始化场景助手预设表跳过: {}", e.getMessage());
        }
    }

    private void seedPreset(String id, String name, String desc, String icon,
                            String prompt, double temp, boolean webSearch) {
        jdbc.update("""
                INSERT IGNORE INTO ai_agent_preset
                  (id, name, description, icon, system_prompt, temperature, web_search_enabled, is_builtin)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                """, id, name, desc, icon, prompt, BigDecimal.valueOf(temp), webSearch ? 1 : 0);
    }

    public List<Map<String, Object>> listPresets() {
        return jdbc.query("""
                SELECT id, name, description, icon, system_prompt, default_kb_id, default_space_id,
                       temperature, web_search_enabled, is_builtin, created_by, created_at, updated_at
                FROM ai_agent_preset
                ORDER BY is_builtin DESC, updated_at DESC
                """, (rs, n) -> mapRow(rs));
    }

    public Map<String, Object> getPreset(String id) {
        if (id == null || id.isBlank()) return null;
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, name, description, icon, system_prompt, default_kb_id, default_space_id,
                       temperature, web_search_enabled, is_builtin, created_by, created_at, updated_at
                FROM ai_agent_preset WHERE id=? LIMIT 1
                """, (rs, n) -> mapRow(rs), id.trim());
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> createPreset(Map<String, Object> body, Long userId) {
        String name = text(body.get("name"));
        String systemPrompt = text(body.get("systemPrompt"));
        if (name == null) throw new BusinessException("场景助手名称不能为空");
        if (systemPrompt == null) throw new BusinessException("系统提示词不能为空");
        String id = "preset-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String desc = text(body.get("description"));
        String icon = text(body.get("icon")) != null ? text(body.get("icon")) : "ChatDotRound";
        String defaultKbId = text(body.get("defaultKbId"));
        String defaultSpaceId = text(body.get("defaultSpaceId"));
        double temp = clampTemp(body.get("temperature"));
        boolean webSearch = asBool(body.get("webSearchEnabled"));

        jdbc.update("""
                INSERT INTO ai_agent_preset
                  (id, name, description, icon, system_prompt, default_kb_id, default_space_id,
                   temperature, web_search_enabled, is_builtin, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                """, id, name, desc, icon, systemPrompt, defaultKbId, defaultSpaceId,
                BigDecimal.valueOf(temp), webSearch ? 1 : 0, userId);
        return getPreset(id);
    }

    public Map<String, Object> updatePreset(String id, Map<String, Object> body) {
        Map<String, Object> existing = getPreset(id);
        if (existing == null) throw new BusinessException("场景助手预设不存在");
        String name = text(body.get("name")) != null ? text(body.get("name")) : String.valueOf(existing.get("name"));
        String desc = body.containsKey("description") ? text(body.get("description")) : (String) existing.get("description");
        String prompt = text(body.get("systemPrompt")) != null ? text(body.get("systemPrompt")) : String.valueOf(existing.get("systemPrompt"));
        double temp = body.containsKey("temperature") ? clampTemp(body.get("temperature")) : ((Number) existing.get("temperature")).doubleValue();
        boolean webSearch = body.containsKey("webSearchEnabled") ? asBool(body.get("webSearchEnabled")) : Boolean.TRUE.equals(existing.get("webSearchEnabled"));
        String defaultKbId = body.containsKey("defaultKbId") ? text(body.get("defaultKbId")) : (String) existing.get("defaultKbId");

        jdbc.update("""
                UPDATE ai_agent_preset
                SET name=?, description=?, system_prompt=?, default_kb_id=?, temperature=?, web_search_enabled=?, updated_at=NOW()
                WHERE id=?
                """, name, desc, prompt, defaultKbId, BigDecimal.valueOf(temp), webSearch ? 1 : 0, id);
        return getPreset(id);
    }

    public void deletePreset(String id) {
        Map<String, Object> existing = getPreset(id);
        if (existing == null) throw new BusinessException("场景助手预设不存在");
        if (Boolean.TRUE.equals(existing.get("isBuiltin"))) {
            throw new BusinessException("系统内置场景预设不可删除，仅可编辑或新增自定义预设");
        }
        jdbc.update("DELETE FROM ai_agent_preset WHERE id=?", id);
    }

    private Map<String, Object> mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("icon", rs.getString("icon"));
        m.put("systemPrompt", rs.getString("system_prompt"));
        m.put("defaultKbId", rs.getString("default_kb_id"));
        m.put("defaultSpaceId", rs.getString("default_space_id"));
        m.put("temperature", rs.getBigDecimal("temperature") != null ? rs.getBigDecimal("temperature").doubleValue() : 0.2);
        m.put("webSearchEnabled", rs.getInt("web_search_enabled") != 0);
        m.put("isBuiltin", rs.getInt("is_builtin") != 0);
        m.put("createdBy", rs.getObject("created_by"));
        m.put("createdAt", rs.getTimestamp("created_at"));
        m.put("updatedAt", rs.getTimestamp("updated_at"));
        return m;
    }

    private double clampTemp(Object raw) {
        if (raw == null) return 0.2;
        try {
            double v = Double.parseDouble(String.valueOf(raw));
            return Math.max(0.0, Math.min(1.0, Math.round(v * 100.0) / 100.0));
        } catch (Exception e) {
            return 0.2;
        }
    }

    private boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}
