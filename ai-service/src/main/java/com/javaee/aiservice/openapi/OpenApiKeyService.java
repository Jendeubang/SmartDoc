package com.javaee.aiservice.openapi;

import com.javaee.common.exception.BusinessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Open API Key lifecycle, capability-scope RBAC, KB-scope restriction,
 * RPM rate limiting, and X-Acting-User-ID employee identity resolution (modeled on InfoHub openapi).
 */
@Service
public class OpenApiKeyService {
    public static final Set<String> VALID_SCOPES = Set.of("retrieve", "chat", "ingest", "impersonate", "full_access");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String RATE_KEY_PREFIX = "openapi:rpm:";

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    public OpenApiKeyService(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    public Map<String, Object> createKey(Map<String, Object> body, Long creatorUserId) {
        String name = str(body.get("name"));
        if (name.isEmpty() || name.length() > 128) {
            throw new BusinessException("API Key 名称不能为空且不能超过128个字符");
        }
        Set<String> scopes = parseScopes(body.get("scopes"));
        if (scopes.isEmpty()) scopes.addAll(List.of("retrieve", "chat"));
        String allowedKbs = normalizeAllowedKbs(body.get("allowedKbIds"));
        int rpm = Math.max(1, Math.min(parseInt(body.get("rateLimitRpm"), 60), 6000));
        Integer expiresDays = body.get("expiresDays") == null || str(body.get("expiresDays")).isEmpty()
                ? null : Math.max(1, Math.min(parseInt(body.get("expiresDays"), 90), 3650));
        LocalDateTime expiresAt = expiresDays == null ? null : LocalDateTime.now().plusDays(expiresDays);

        String id = "oak-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String rawKey = generateRawKey();
        String prefix = rawKey.substring(0, Math.min(14, rawKey.length())) + "...";
        String hash = sha256Hex(rawKey);

        jdbc.update("""
                INSERT INTO open_api_key (id, name, key_prefix, key_hash, scopes, allowed_kb_ids, rate_limit_rpm, status, expires_at, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                """, id, name, prefix, hash, String.join(",", scopes), allowedKbs, rpm,
                expiresAt == null ? null : Timestamp.valueOf(expiresAt), creatorUserId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("apiKey", rawKey); // Plaintext returned ONLY once on creation
        out.put("keyPrefix", prefix);
        out.put("scopes", List.copyOf(scopes));
        out.put("allowedKbIds", "*".equals(allowedKbs) ? List.of("*") : Arrays.asList(allowedKbs.split(",")));
        out.put("rateLimitRpm", rpm);
        out.put("expiresAt", expiresAt);
        return out;
    }

    public List<Map<String, Object>> listKeys() {
        return jdbc.query("""
                SELECT id, name, key_prefix AS keyPrefix, scopes, allowed_kb_ids AS allowedKbIds,
                       rate_limit_rpm AS rateLimitRpm, status, expires_at AS expiresAt,
                       last_used_at AS lastUsedAt, created_by AS createdBy, created_at AS createdAt
                FROM open_api_key ORDER BY created_at DESC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("name", rs.getString("name"));
            row.put("keyPrefix", rs.getString("keyPrefix"));
            row.put("scopes", splitCsv(rs.getString("scopes")));
            row.put("allowedKbIds", splitCsv(rs.getString("allowedKbIds")));
            row.put("rateLimitRpm", rs.getInt("rateLimitRpm"));
            row.put("status", rs.getInt("status"));
            row.put("expiresAt", rs.getTimestamp("expiresAt"));
            row.put("lastUsedAt", rs.getTimestamp("lastUsedAt"));
            row.put("createdBy", rs.getObject("createdBy"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            return row;
        });
    }

    public void revokeKey(String id) {
        int updated = jdbc.update("UPDATE open_api_key SET status=0 WHERE id=?", id);
        if (updated == 0) throw new BusinessException("API Key 不存在");
    }

    public void deleteKey(String id) {
        jdbc.update("DELETE FROM open_api_external_doc WHERE api_key_id=?", id);
        jdbc.update("DELETE FROM open_api_key WHERE id=?", id);
    }

    /**
     * Authenticates an incoming Open API request and enforces capability scope, KB allowlist, and RPM limit.
     */
    public ApiKeyPrincipal authenticate(String rawKey, String requiredScope, String targetKbId) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new SecurityException("缺少 X-API-Key 认证凭证");
        }
        String hash = sha256Hex(rawKey.trim());
        List<ApiKeyPrincipal> found = jdbc.query("""
                SELECT id, name, scopes, allowed_kb_ids, rate_limit_rpm, status, expires_at, created_by
                FROM open_api_key WHERE key_hash=? LIMIT 1
                """, (rs, n) -> {
            Timestamp exp = rs.getTimestamp("expires_at");
            return new ApiKeyPrincipal(
                    rs.getString("id"),
                    rs.getString("name"),
                    new LinkedHashSet<>(splitCsv(rs.getString("scopes"))),
                    new LinkedHashSet<>(splitCsv(rs.getString("allowed_kb_ids"))),
                    rs.getInt("rate_limit_rpm"),
                    rs.getInt("status") == 1,
                    exp == null ? null : exp.toLocalDateTime(),
                    rs.getObject("created_by") == null ? null : rs.getLong("created_by")
            );
        }, hash);

        if (found.isEmpty()) {
            throw new SecurityException("无效的 API Key");
        }
        ApiKeyPrincipal principal = found.get(0);
        if (!principal.active()) {
            throw new SecurityException("该 API Key 已被吊销");
        }
        if (principal.expiresAt() != null && principal.expiresAt().isBefore(LocalDateTime.now())) {
            throw new SecurityException("该 API Key 已过期");
        }
        if (requiredScope != null && !principal.hasScope(requiredScope)) {
            throw new SecurityException("API Key 缺少所需能力权限：" + requiredScope);
        }
        if (targetKbId != null && !targetKbId.isBlank() && !principal.allowsKnowledgeBase(targetKbId)) {
            throw new SecurityException("API Key 无权访问目标知识库：" + targetKbId);
        }
        enforceRateLimit(principal);
        try {
            jdbc.update("UPDATE open_api_key SET last_used_at=NOW() WHERE id=?", principal.id());
        } catch (Exception ignored) { }
        return principal;
    }

    /**
     * Resolves X-Acting-User-ID (supports WeCom userid, numeric user id, username, or email).
     * Immediately blocks disabled / offboarded employees with SecurityException (HTTP 403).
     */
    public ActingUser resolveActingUser(String actingHeader, ApiKeyPrincipal key) {
        if (actingHeader != null && !actingHeader.isBlank()) {
            if (!key.hasScope("impersonate")) {
                throw new SecurityException("当前 API Key 未授予 impersonate 权限，禁止透传 X-Acting-User-ID");
            }
            String identifier = actingHeader.trim();
            List<ActingUser> users = jdbc.query("""
                    SELECT id, username, role, status FROM `user`
                    WHERE wecom_user_id=? OR username=? OR email=? OR CAST(id AS CHAR)=?
                    LIMIT 1
                    """, (rs, n) -> new ActingUser(
                    rs.getLong("id"),
                    rs.getString("username"),
                    rs.getString("role"),
                    rs.getInt("status") == 1
            ), identifier, identifier, identifier, identifier);
            if (users.isEmpty()) {
                throw new SecurityException("透传员工身份不存在：" + identifier);
            }
            ActingUser user = users.get(0);
            if (!user.active()) {
                throw new SecurityException("员工已离职或账号已停用，拒绝通过 Open API 访问知识库");
            }
            return user;
        }

        if (key.createdBy() != null) {
            List<ActingUser> owners = jdbc.query(
                    "SELECT id, username, role, status FROM `user` WHERE id=? LIMIT 1",
                    (rs, n) -> new ActingUser(rs.getLong("id"), rs.getString("username"), rs.getString("role"), rs.getInt("status") == 1),
                    key.createdBy());
            if (!owners.isEmpty() && owners.get(0).active()) {
                return owners.get(0);
            }
        }
        throw new SecurityException("API Key 缺少有效执行身份，请配置 X-Acting-User-ID");
    }

    public String findExternalDocumentId(String apiKeyId, String externalId) {
        if (externalId == null || externalId.isBlank()) return null;
        List<String> rows = jdbc.query(
                "SELECT document_id FROM open_api_external_doc WHERE api_key_id=? AND external_id=? LIMIT 1",
                (rs, n) -> rs.getString("document_id"), apiKeyId, externalId.trim());
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void saveExternalDocumentMapping(String apiKeyId, String externalId, String kbId, String documentId) {
        if (externalId == null || externalId.isBlank()) return;
        jdbc.update("""
                INSERT INTO open_api_external_doc (api_key_id, external_id, knowledge_base_id, document_id)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE knowledge_base_id=VALUES(knowledge_base_id),
                  document_id=VALUES(document_id), updated_at=NOW()
                """, apiKeyId, externalId.trim(), kbId, documentId);
    }

    private void enforceRateLimit(ApiKeyPrincipal key) {
        if (redis == null || key.rateLimitRpm() <= 0) return;
        try {
            long minuteBucket = System.currentTimeMillis() / 60_000L;
            String rateKey = RATE_KEY_PREFIX + key.id() + ":" + minuteBucket;
            Long count = redis.opsForValue().increment(rateKey);
            if (Long.valueOf(1L).equals(count)) {
                redis.expire(rateKey, Duration.ofSeconds(90));
            }
            if (count != null && count > key.rateLimitRpm()) {
                throw new BusinessException("Open API 请求频率超出每分钟配额（" + key.rateLimitRpm() + " RPM）");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception ignored) { }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private String generateRawKey() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        StringBuilder hex = new StringBuilder("sk-sd-");
        for (byte b : bytes) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private Set<String> parseScopes(Object raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) addScopeIfValid(out, str(item));
        } else if (raw != null) {
            for (String s : str(raw).split(",")) addScopeIfValid(out, s.trim());
        }
        return out;
    }

    private void addScopeIfValid(Set<String> out, String scope) {
        if (scope.isEmpty()) return;
        String lower = scope.toLowerCase(Locale.ROOT);
        if (!VALID_SCOPES.contains(lower)) throw new BusinessException("不支持的 Open API 能力位: " + scope);
        out.add(lower);
    }

    private String normalizeAllowedKbs(Object raw) {
        if (raw == null) return "*";
        if (raw instanceof List<?> list) {
            List<String> clean = list.stream().map(this::str).filter(s -> !s.isEmpty()).distinct().toList();
            return clean.isEmpty() || clean.contains("*") ? "*" : String.join(",", clean);
        }
        String s = str(raw);
        return s.isEmpty() ? "*" : s;
    }

    private List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private int parseInt(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        try { return v == null ? fallback : Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return fallback; }
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }

    public record ApiKeyPrincipal(String id, String name, Set<String> scopes, Set<String> allowedKbIds,
                                  int rateLimitRpm, boolean active, LocalDateTime expiresAt, Long createdBy) {
        public boolean hasScope(String scope) {
            return scopes.contains("full_access") || scopes.contains(scope);
        }

        public boolean allowsKnowledgeBase(String kbId) {
            return allowedKbIds.isEmpty() || allowedKbIds.contains("*") || allowedKbIds.contains(kbId);
        }
    }

    public record ActingUser(Long userId, String username, String role, boolean active) {}
}
