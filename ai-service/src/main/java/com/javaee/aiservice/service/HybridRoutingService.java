package com.javaee.aiservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Knowledge-base level hybrid deployment policy.
 * PUBLIC/INTERNAL may use the cloud pool when enabled; SENSITIVE/RESTRICTED are
 * local-only (both local chat and local embedding). Any invalid or missing
 * policy value fails closed to local.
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
            Object embModel = raw.get("local_embedding_model");
            Object embUrl = raw.get("local_embedding_base_url");
            Object embReq = raw.get("local_embedding_required");
            out.put("localEmbeddingModel", embModel == null || String.valueOf(embModel).isBlank()
                    ? "qwen2.5:3b" : String.valueOf(embModel));
            out.put("localEmbeddingBaseUrl", embUrl == null || String.valueOf(embUrl).isBlank()
                    ? String.valueOf(out.get("localChatBaseUrl")) : String.valueOf(embUrl));
            out.put("localEmbeddingRequired", embReq != null && asBool(embReq));
            out.put("updatedBy", raw.get("updated_by"));
            out.put("updatedAt", raw.get("updated_at"));
            return out;
        } catch (Exception e) {
            return defaults();
        }
    }

    public Map<String, Object> updateConfig(Map<String, Object> body, Long userId) {
        Map<String, Object> current = getConfig();
        boolean cloudEnabled = body.containsKey("cloudEnabled")
                ? asBool(body.get("cloudEnabled"))
                : Boolean.TRUE.equals(current.get("cloudEnabled"));
        String maxLevel = body.containsKey("cloudAllowedMaxLevel")
                ? String.valueOf(body.get("cloudAllowedMaxLevel")).trim().toUpperCase(Locale.ROOT)
                : String.valueOf(current.get("cloudAllowedMaxLevel"));
        if (!CLOUD_ALLOWED.contains(maxLevel)) {
            throw new BusinessException("允许走云的最高密级只能是 PUBLIC 或 INTERNAL");
        }
        String model = body.containsKey("localChatModel")
                ? String.valueOf(body.get("localChatModel") == null ? "" : body.get("localChatModel")).trim()
                : String.valueOf(current.get("localChatModel"));
        if (model.isEmpty() || model.length() > 128) {
            throw new BusinessException("本地对话模型名称不能为空且不能超过128个字符");
        }
        String baseUrl = body.containsKey("localChatBaseUrl")
                ? String.valueOf(body.get("localChatBaseUrl") == null ? "" : body.get("localChatBaseUrl")).trim()
                : String.valueOf(current.get("localChatBaseUrl"));
        if (!isLocalEndpoint(baseUrl)) {
            throw new BusinessException("本地对话模型地址必须是本地或内网 http(s) URL，禁止配置公网云端地址");
        }

        String embModel = body.containsKey("localEmbeddingModel")
                ? String.valueOf(body.get("localEmbeddingModel") == null ? "" : body.get("localEmbeddingModel")).trim()
                : String.valueOf(current.getOrDefault("localEmbeddingModel", "qwen2.5:3b"));
        if (embModel.isEmpty() || embModel.length() > 128) {
            throw new BusinessException("本地向量模型名称不能为空且不能超过128个字符（例如 qwen2.5:3b）");
        }
        String embBaseUrl = body.containsKey("localEmbeddingBaseUrl")
                ? String.valueOf(body.get("localEmbeddingBaseUrl") == null ? "" : body.get("localEmbeddingBaseUrl")).trim()
                : String.valueOf(current.getOrDefault("localEmbeddingBaseUrl", baseUrl));
        if (embBaseUrl.isEmpty()) embBaseUrl = baseUrl;
        if (!isLocalEndpoint(embBaseUrl)) {
            throw new BusinessException("本地向量服务地址必须是本地或内网 http(s) URL，禁止配置公网云端地址");
        }
        boolean embRequired = body.containsKey("localEmbeddingRequired")
                ? asBool(body.get("localEmbeddingRequired"))
                : Boolean.TRUE.equals(current.getOrDefault("localEmbeddingRequired", false));

        jdbc.update("""
                INSERT INTO hybrid_routing_config
                  (id, cloud_enabled, cloud_allowed_max_level, local_chat_model, local_chat_base_url,
                   local_embedding_model, local_embedding_base_url, local_embedding_required, updated_by)
                VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE cloud_enabled=VALUES(cloud_enabled),
                  cloud_allowed_max_level=VALUES(cloud_allowed_max_level),
                  local_chat_model=VALUES(local_chat_model),
                  local_chat_base_url=VALUES(local_chat_base_url),
                  local_embedding_model=VALUES(local_embedding_model),
                  local_embedding_base_url=VALUES(local_embedding_base_url),
                  local_embedding_required=VALUES(local_embedding_required),
                  updated_by=VALUES(updated_by), updated_at=NOW()
                """, cloudEnabled ? 1 : 0, maxLevel, model, baseUrl, embModel, embBaseUrl, embRequired ? 1 : 0, userId);
        return getConfig();
    }

    /**
     * Returns true when the request must stay local (zero cloud egress).
     */
    public boolean requiresLocal(String sensitivity, Map<String, Object> config) {
        String level = normalizeLevel(sensitivity);
        if (isLocalOnlyLevel(level)) return true;
        if (config == null || !asBool(config.get("cloudEnabled"))) return true;
        String max = normalizeLevel(String.valueOf(config.getOrDefault("cloudAllowedMaxLevel", "INTERNAL")));
        if (isLocalOnlyLevel(max)) return true;
        return RANK.getOrDefault(level, 1) > RANK.getOrDefault(max, 1);
    }

    /**
     * Guard 2: assert local embedding settings are strictly local before vectorizing sensitive documents.
     */
    public void assertLocalEmbeddingGuard(String sensitivity, Map<String, Object> config) {
        if (!requiresLocal(sensitivity, config)) return;
        Map<String, Object> effective = config == null ? getConfig() : config;
        String model = String.valueOf(effective.getOrDefault("localEmbeddingModel", "")).trim();
        String baseUrl = String.valueOf(effective.getOrDefault("localEmbeddingBaseUrl",
                effective.getOrDefault("localChatBaseUrl", ""))).trim();
        if (model.isEmpty()) {
            throw new BusinessException("涉密知识库向量化失败：未配置本地模型（如 qwen2.5:3b），禁止使用云端向量模型");
        }
        if (!isLocalEndpoint(baseUrl)) {
            throw new BusinessException("涉密知识库向量化被拦截：本地向量服务地址非内网地址，已阻断数据出域");
        }
    }

    public String normalizeLevel(String value) {
        String level = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        return LEVELS.contains(level) ? level : "RESTRICTED";
    }

    public static boolean isLocalOnlyLevel(String level) {
        return "SENSITIVE".equalsIgnoreCase(level) || "RESTRICTED".equalsIgnoreCase(level);
    }

    /**
     * Strict intranet/local host validation so cloud domains can never be disguised as local Ollama endpoints.
     */
    public static boolean isLocalEndpoint(String url) {
        if (url == null || url.isBlank() || url.length() > 255) return false;
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            if ("localhost".equals(lower) || "127.0.0.1".equals(lower) || "::1".equals(lower)
                    || "host.docker.internal".equals(lower) || "ollama".equals(lower)) {
                return true;
            }
            if (lower.endsWith(".local") || lower.endsWith(".internal") || lower.endsWith(".lan") || !lower.contains(".")) {
                return true;
            }
            if (lower.startsWith("10.") || lower.startsWith("192.168.")) return true;
            if (lower.startsWith("172.")) {
                String[] parts = lower.split("\\.");
                if (parts.length >= 2) {
                    int second = Integer.parseInt(parts[1]);
                    return second >= 16 && second <= 31;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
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
        out.put("localEmbeddingModel", "qwen2.5:3b");
        out.put("localEmbeddingBaseUrl", "http://host.docker.internal:11434");
        out.put("localEmbeddingRequired", false);
        return out;
    }
}
