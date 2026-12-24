package com.javaee.aiservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Knowledge-base level hybrid deployment policy.
 * PUBLIC/INTERNAL may use the cloud pool when enabled; SENSITIVE/RESTRICTED are
 * local-only. Any invalid or missing policy value fails closed to local.
 */
@Service
public class HybridRoutingService {
    private static final Set<String> LEVELS = Set.of("PUBLIC", "INTERNAL", "SENSITIVE", "RESTRICTED");
    private static final Set<String> CLOUD_ALLOWED = Set.of("PUBLIC", "INTERNAL");
    private static final Map<String, Integer> RANK = Map.of(
            "PUBLIC", 0, "INTERNAL", 1, "SENSITIVE", 2, "RESTRICTED", 3);

    private final JdbcTemplate jdbc;

    public HybridRoutingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> getConfig() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM hybrid_routing_config WHERE id=1");
            if (rows.isEmpty()) return defaults();
            Map<String, Object> raw = rows.get(0);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("cloudEnabled", asBool(raw.get("cloud_enabled")));
            out.put("cloudAllowedMaxLevel", String.valueOf(raw.get("cloud_allowed_max_level")));
            out.put("localChatModel", String.valueOf(raw.get("local_chat_model")));
            out.put("localChatBaseUrl", String.valueOf(raw.get("local_chat_base_url")));
            out.put("updatedBy", raw.get("updated_by"));
            out.put("updatedAt", raw.get("updated_at"));
            return out;
        } catch (Exception e) {
            return defaults();
        }
    }

    public Map<String, Object> updateConfig(Map<String, Object> body, Long userId) {
        Map<String, Object> current = getConfig();
        boolean cloudEnabled = body.containsKey("cloudEnabled") ? asBool(body.get("cloudEnabled")) : Boolean.TRUE.equals(current.get("cloudEnabled"));
        String maxLevel = body.containsKey("cloudAllowedMaxLevel")
                ? String.valueOf(body.get("cloudAllowedMaxLevel")).trim().toUpperCase()
                : String.valueOf(current.get("cloudAllowedMaxLevel"));
        if (!CLOUD_ALLOWED.contains(maxLevel)) throw new BusinessException("允许走云的最高密级只能是 PUBLIC 或 INTERNAL");
        String model = body.containsKey("localChatModel")
                ? String.valueOf(body.get("localChatModel") == null ? "" : body.get("localChatModel")).trim()
                : String.valueOf(current.get("localChatModel"));
        if (model.isEmpty() || model.length() > 128) throw new BusinessException("本地对话模型名称不能为空且不能超过128个字符");
        String baseUrl = body.containsKey("localChatBaseUrl")
                ? String.valueOf(body.get("localChatBaseUrl") == null ? "" : body.get("localChatBaseUrl")).trim()
                : String.valueOf(current.get("localChatBaseUrl"));
        if (baseUrl.isEmpty() || baseUrl.length() > 255 || !(baseUrl.startsWith("http://") || baseUrl.startsWith("https://"))) {
            throw new BusinessException("本地模型地址必须是 http(s) URL");
        }
        jdbc.update("""
                INSERT INTO hybrid_routing_config
                  (id, cloud_enabled, cloud_allowed_max_level, local_chat_model, local_chat_base_url, updated_by)
                VALUES (1, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE cloud_enabled=VALUES(cloud_enabled),
                  cloud_allowed_max_level=VALUES(cloud_allowed_max_level),
                  local_chat_model=VALUES(local_chat_model),
                  local_chat_base_url=VALUES(local_chat_base_url),
                  updated_by=VALUES(updated_by), updated_at=NOW()
                """, cloudEnabled ? 1 : 0, maxLevel, model, baseUrl, userId);
        return getConfig();
    }

    /**
     * Returns true when the request must stay local.
     */
    public boolean requiresLocal(String sensitivity, Map<String, Object> config) {
        String level = normalizeLevel(sensitivity);
        if (isLocalOnlyLevel(level)) return true;
        if (config == null || !asBool(config.get("cloudEnabled"))) return true;
        String max = normalizeLevel(String.valueOf(config.getOrDefault("cloudAllowedMaxLevel", "INTERNAL")));
        if (isLocalOnlyLevel(max)) return true;
        return RANK.getOrDefault(level, 1) > RANK.getOrDefault(max, 1);
    }

    public String normalizeLevel(String value) {
        String level = value == null ? "" : value.trim().toUpperCase();
        return LEVELS.contains(level) ? level : "RESTRICTED";
    }

    private boolean isLocalOnlyLevel(String level) {
        return "SENSITIVE".equals(level) || "RESTRICTED".equals(level);
    }

    private boolean asBool(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.intValue() != 0;
        return value != null && ("1".equals(String.valueOf(value)) || "true".equalsIgnoreCase(String.valueOf(value)));
    }

    private Map<String, Object> defaults() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cloudEnabled", true);
        out.put("cloudAllowedMaxLevel", "INTERNAL");
        out.put("localChatModel", "qwen2.5:3b");
        out.put("localChatBaseUrl", "http://host.docker.internal:11434");
        return out;
    }
}
