package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * InfoHub-aligned enterprise space management (4 tables: kb_space, kb_space_member,
 * kb_space_share, kb_space_join_request).
 *
 * Onboarding model: first creator initializes the primary enterprise space as ADMIN;
 * subsequent members join via admin-generated invite links (/register?invite=<code>)
 * with optional approval gate.
 */
@Service
public class SpaceService {
    private static final Set<String> ROLES = Set.of("admin", "editor", "viewer");
    private static final String INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;

    public SpaceService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listSpaces(Long userId, boolean systemAdmin) {
        String sql = systemAdmin
                ? """
                  SELECT s.*,
                         (SELECT COUNT(*) FROM kb_space_member m WHERE m.space_id=s.id) AS memberCount,
                         (SELECT COUNT(*) FROM kb_space_share sh WHERE sh.space_id=s.id AND sh.deleted_at IS NULL) AS kbCount,
                         (SELECT COUNT(*) FROM kb_space_join_request jr WHERE jr.space_id=s.id AND jr.status='pending') AS pendingRequestCount,
                         COALESCE((SELECT m2.role FROM kb_space_member m2 WHERE m2.space_id=s.id AND m2.user_id=? LIMIT 1), 'admin') AS myRole
                  FROM kb_space s
                  WHERE s.deleted_at IS NULL
                  ORDER BY s.is_primary DESC, s.created_at ASC
                  """
                : """
                  SELECT s.*,
                         (SELECT COUNT(*) FROM kb_space_member m WHERE m.space_id=s.id) AS memberCount,
                         (SELECT COUNT(*) FROM kb_space_share sh WHERE sh.space_id=s.id AND sh.deleted_at IS NULL) AS kbCount,
                         0 AS pendingRequestCount,
                         m_self.role AS myRole
                  FROM kb_space s
                  JOIN kb_space_member m_self ON m_self.space_id=s.id AND m_self.user_id=?
                  WHERE s.deleted_at IS NULL
                  ORDER BY s.is_primary DESC, s.created_at ASC
                  """;
        return jdbc.query(sql, (rs, n) -> mapSpace(rs, systemAdmin), userId);
    }

    @Transactional
    public Map<String, Object> createSpace(Map<String, Object> body, Long creatorUserId, boolean systemAdmin) {
        if (!systemAdmin) throw new SecurityException("仅系统管理员可创建新的企业知识空间");
        String name = requiredText(body.get("name"), "空间名称", 128);
        String description = optionalText(body.get("description"), 500);
        int validityDays = parseInt(body.get("inviteCodeValidityDays"), 7);
        String defaultRole = normalizeRole(body.get("defaultMemberRole"), "viewer");
        if ("admin".equals(defaultRole)) defaultRole = "editor";
        boolean requireApproval = asBool(body.get("requireApproval"));
        int memberLimit = Math.max(0, parseInt(body.get("memberLimit"), 0));

        String id = "space-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String inviteCode = generateInviteCode();
        LocalDateTime expiresAt = validityDays <= 0 ? null : LocalDateTime.now().plusDays(validityDays);

        jdbc.update("""
                INSERT INTO kb_space
                  (id, name, description, owner_user_id, invite_code, invite_code_expires_at,
                   invite_code_validity_days, default_member_role, require_approval, member_limit, is_primary)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """, id, name, description, creatorUserId, inviteCode,
                expiresAt == null ? null : Timestamp.valueOf(expiresAt),
                validityDays, defaultRole, requireApproval ? 1 : 0, memberLimit);

        jdbc.update("""
                INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                VALUES (?, ?, ?, 'admin')
                """, "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16), id, creatorUserId);

        return getSpaceDetail(id, creatorUserId, true);
    }

    public Map<String, Object> updateSpace(String spaceId, Map<String, Object> body, Long userId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, userId, systemAdmin);
        if (body.containsKey("name")) {
            jdbc.update("UPDATE kb_space SET name=? WHERE id=?", requiredText(body.get("name"), "空间名称", 128), spaceId);
        }
        if (body.containsKey("description")) {
            jdbc.update("UPDATE kb_space SET description=? WHERE id=?", optionalText(body.get("description"), 500), spaceId);
        }
        if (body.containsKey("defaultMemberRole")) {
            String role = normalizeRole(body.get("defaultMemberRole"), "viewer");
            if ("admin".equals(role)) throw new BusinessException("邀请链接默认角色不能设为 admin");
            jdbc.update("UPDATE kb_space SET default_member_role=? WHERE id=?", role, spaceId);
        }
        if (body.containsKey("requireApproval")) {
            jdbc.update("UPDATE kb_space SET require_approval=? WHERE id=?", asBool(body.get("requireApproval")) ? 1 : 0, spaceId);
        }
        if (body.containsKey("memberLimit")) {
            jdbc.update("UPDATE kb_space SET member_limit=? WHERE id=?", Math.max(0, parseInt(body.get("memberLimit"), 0)), spaceId);
        }
        if (body.containsKey("inviteCodeValidityDays")) {
            int days = parseInt(body.get("inviteCodeValidityDays"), 7);
            LocalDateTime expires = days <= 0 ? null : LocalDateTime.now().plusDays(days);
            jdbc.update("UPDATE kb_space SET invite_code_validity_days=?, invite_code_expires_at=? WHERE id=?",
                    days, expires == null ? null : Timestamp.valueOf(expires), spaceId);
        }
        return getSpaceDetail(spaceId, userId, systemAdmin);
    }

    public Map<String, Object> regenerateInviteCode(String spaceId, Integer validityDays, Long userId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, userId, systemAdmin);
        int days = validityDays == null ? 7 : Math.max(0, Math.min(validityDays, 365));
        String code = generateInviteCode();
        LocalDateTime expires = days <= 0 ? null : LocalDateTime.now().plusDays(days);
        jdbc.update("""
                UPDATE kb_space
                SET invite_code=?, invite_code_validity_days=?, invite_code_expires_at=?, updated_at=NOW()
                WHERE id=? AND deleted_at IS NULL
                """, code, days, expires == null ? null : Timestamp.valueOf(expires), spaceId);
        return Map.of("spaceId", spaceId, "inviteCode", code, "validityDays", days,
                "expiresAt", expires == null ? "" : expires.toString());
    }

    /**
     * Public endpoint used by /register?invite=<code> to preview target enterprise space & approval mode.
     */
    public Map<String, Object> previewInviteCode(String inviteCode) {
        String code = inviteCode == null ? "" : inviteCode.trim().toUpperCase(Locale.ROOT);
        if (code.isEmpty()) throw new BusinessException("邀请码不能为空");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, name, description, invite_code, invite_code_expires_at,
                       default_member_role, require_approval, member_limit,
                       (SELECT COUNT(*) FROM kb_space_member m WHERE m.space_id = kb_space.id) AS member_count
                FROM kb_space
                WHERE UPPER(invite_code)=? AND deleted_at IS NULL
                LIMIT 1
                """, code);
        if (rows.isEmpty()) throw new BusinessException("邀请链接无效或已失效，请联系管理员重新生成");
        Map<String, Object> row = rows.get(0);
        Object rawExp = row.get("invite_code_expires_at");
        LocalDateTime expiresAt = null;
        if (rawExp instanceof LocalDateTime ldt) {
            expiresAt = ldt;
        } else if (rawExp instanceof Timestamp ts) {
            expiresAt = ts.toLocalDateTime();
        }
        if (expiresAt != null && expiresAt.isBefore(LocalDateTime.now())) {
            throw new BusinessException("该邀请链接已过期，请联系管理员重新生成");
        }
        int limit = ((Number) row.getOrDefault("member_limit", 0)).intValue();
        int current = ((Number) row.getOrDefault("member_count", 0)).intValue();
        if (limit > 0 && current >= limit) {
            throw new BusinessException("该空间成员人数已达上限");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("spaceId", row.get("id"));
        out.put("spaceName", row.get("name"));
        out.put("description", row.get("description"));
        out.put("defaultMemberRole", row.get("default_member_role"));
        out.put("requireApproval", asBool(row.get("require_approval")));
        out.put("expiresAt", expiresAt);
        return out;
    }

    public List<Map<String, Object>> listMembers(String spaceId, Long userId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, userId, systemAdmin);
        return jdbc.query("""
                SELECT m.id, m.space_id AS spaceId, m.user_id AS userId, m.role, m.created_at AS createdAt,
                       u.username, u.nickname, u.email, u.status AS userStatus, u.wecom_user_id AS wecomUserId
                FROM kb_space_member m
                JOIN `user` u ON u.id = m.user_id
                WHERE m.space_id=?
                ORDER BY FIELD(m.role,'admin','editor','viewer'), m.created_at ASC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("spaceId", rs.getString("spaceId"));
            row.put("userId", rs.getLong("userId"));
            row.put("role", rs.getString("role"));
            row.put("username", rs.getString("username"));
            row.put("nickname", rs.getString("nickname"));
            row.put("email", rs.getString("email"));
            row.put("userStatus", rs.getInt("userStatus"));
            row.put("wecomUserId", rs.getString("wecomUserId"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            return row;
        }, spaceId);
    }

    public void upsertMember(String spaceId, Long targetUserId, String role, Long actorUserId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, actorUserId, systemAdmin);
        String safeRole = normalizeRole(role, "viewer");
        Integer userExists = jdbc.queryForObject("SELECT COUNT(*) FROM `user` WHERE id=?", Integer.class, targetUserId);
        if (userExists == null || userExists == 0) throw new BusinessException("目标用户不存在");
        String id = "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_space_member (id, space_id, user_id, role)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE role=VALUES(role), updated_at=NOW()
                """, id, spaceId, targetUserId, safeRole);
    }

    public void removeMember(String spaceId, Long targetUserId, Long actorUserId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, actorUserId, systemAdmin);
        jdbc.update("DELETE FROM kb_space_member WHERE space_id=? AND user_id=?", spaceId, targetUserId);
    }

    public List<Map<String, Object>> listSharedKnowledgeBases(String spaceId, Long userId, boolean systemAdmin) {
        assertSpaceMemberOrAdmin(spaceId, userId, systemAdmin);
        return jdbc.query("""
                SELECT sh.id, sh.knowledge_base_id AS knowledgeBaseId, sh.space_id AS spaceId,
                       sh.permission, sh.created_at AS createdAt,
                       k.name AS kbName, k.description AS kbDescription,
                       k.sensitivity_level AS sensitivityLevel, k.visibility
                FROM kb_space_share sh
                JOIN knowledge_base k ON k.id = sh.knowledge_base_id AND k.deleted = 0
                WHERE sh.space_id=? AND sh.deleted_at IS NULL
                ORDER BY sh.created_at DESC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("knowledgeBaseId", rs.getString("knowledgeBaseId"));
            row.put("spaceId", rs.getString("spaceId"));
            row.put("permission", rs.getString("permission"));
            row.put("kbName", rs.getString("kbName"));
            row.put("kbDescription", rs.getString("kbDescription"));
            row.put("sensitivityLevel", rs.getString("sensitivityLevel"));
            row.put("visibility", rs.getString("visibility"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            return row;
        }, spaceId);
    }

    public Map<String, Object> shareKnowledgeBase(String spaceId, String kbId, String permission,
                                                  Long actorUserId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, actorUserId, systemAdmin);
        String safePerm = normalizeRole(permission, "viewer");
        Integer kbExists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM knowledge_base WHERE id=? AND deleted=0", Integer.class, kbId);
        if (kbExists == null || kbExists == 0) throw new BusinessException("知识库不存在");
        String id = "sps-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_space_share (id, knowledge_base_id, space_id, shared_by_user_id, permission, deleted_at)
                VALUES (?, ?, ?, ?, ?, NULL)
                ON DUPLICATE KEY UPDATE permission=VALUES(permission), shared_by_user_id=VALUES(shared_by_user_id),
                  deleted_at=NULL, updated_at=NOW()
                """, id, kbId, spaceId, actorUserId, safePerm);
        return Map.of("spaceId", spaceId, "knowledgeBaseId", kbId, "permission", safePerm);
    }

    public void unshareKnowledgeBase(String spaceId, String kbId, Long actorUserId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, actorUserId, systemAdmin);
        jdbc.update("UPDATE kb_space_share SET deleted_at=NOW() WHERE space_id=? AND knowledge_base_id=?", spaceId, kbId);
    }

    public List<Map<String, Object>> listJoinRequests(String spaceId, Long userId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, userId, systemAdmin);
        return jdbc.query("""
                SELECT jr.id, jr.space_id AS spaceId, jr.user_id AS userId, jr.status,
                       jr.requested_role AS requestedRole, jr.message, jr.review_message AS reviewMessage,
                       jr.created_at AS createdAt, jr.reviewed_at AS reviewedAt,
                       u.username, u.email, u.status AS userStatus
                FROM kb_space_join_request jr
                JOIN `user` u ON u.id = jr.user_id
                WHERE jr.space_id=?
                ORDER BY FIELD(jr.status,'pending','approved','rejected'), jr.created_at DESC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("spaceId", rs.getString("spaceId"));
            row.put("userId", rs.getLong("userId"));
            row.put("status", rs.getString("status"));
            row.put("requestedRole", rs.getString("requestedRole"));
            row.put("message", rs.getString("message"));
            row.put("reviewMessage", rs.getString("reviewMessage"));
            row.put("username", rs.getString("username"));
            row.put("email", rs.getString("email"));
            row.put("userStatus", rs.getInt("userStatus"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            row.put("reviewedAt", rs.getTimestamp("reviewedAt"));
            return row;
        }, spaceId);
    }

    @Transactional
    public Map<String, Object> reviewJoinRequest(String spaceId, String requestId, boolean approve,
                                                 String roleOverride, String reviewMessage,
                                                 Long reviewerId, boolean systemAdmin) {
        assertSpaceAdmin(spaceId, reviewerId, systemAdmin);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM kb_space_join_request WHERE id=? AND space_id=?", requestId, spaceId);
        if (rows.isEmpty()) throw new BusinessException("加入申请不存在");
        Map<String, Object> req = rows.get(0);
        if (!"pending".equals(String.valueOf(req.get("status")))) {
            throw new BusinessException("该申请已处理");
        }
        Long targetUserId = ((Number) req.get("user_id")).longValue();
        String finalRole = normalizeRole(roleOverride == null ? req.get("requested_role") : roleOverride, "viewer");
        String nextStatus = approve ? "approved" : "rejected";
        jdbc.update("""
                UPDATE kb_space_join_request
                SET status=?, requested_role=?, reviewed_by=?, reviewed_at=NOW(), review_message=?, updated_at=NOW()
                WHERE id=?
                """, nextStatus, finalRole, reviewerId, optionalText(reviewMessage, 500), requestId);

        if (approve) {
            jdbc.update("UPDATE `user` SET status=1, update_time=NOW() WHERE id=?", targetUserId);
            String memberId = "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbc.update("""
                    INSERT INTO kb_space_member (id, space_id, user_id, role)
                    VALUES (?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE role=VALUES(role), updated_at=NOW()
                    """, memberId, spaceId, targetUserId, finalRole);
        }
        return Map.of("requestId", requestId, "status", nextStatus, "userId", targetUserId, "role", finalRole);
    }

    public Map<String, Object> getSpaceDetail(String spaceId, Long userId, boolean systemAdmin) {
        List<Map<String, Object>> all = listSpaces(userId, systemAdmin);
        return all.stream()
                .filter(s -> spaceId.equals(String.valueOf(s.get("id"))))
                .findFirst()
                .orElseThrow(() -> new BusinessException("空间不存在或无权访问"));
    }

    private void assertSpaceAdmin(String spaceId, Long userId, boolean systemAdmin) {
        if (systemAdmin) return;
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_space_member WHERE space_id=? AND user_id=? AND role='admin'",
                Integer.class, spaceId, userId);
        if (c == null || c == 0) throw new SecurityException("仅空间管理员或系统管理员可执行该操作");
    }

    private void assertSpaceMemberOrAdmin(String spaceId, Long userId, boolean systemAdmin) {
        if (systemAdmin) return;
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_space_member WHERE space_id=? AND user_id=?",
                Integer.class, spaceId, userId);
        if (c == null || c == 0) throw new SecurityException("您不是该空间的成员");
    }

    private Map<String, Object> mapSpace(java.sql.ResultSet rs, boolean includeInviteCode) throws java.sql.SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getString("id"));
        row.put("name", rs.getString("name"));
        row.put("description", rs.getString("description"));
        row.put("ownerUserId", rs.getObject("owner_user_id"));
        String myRole = rs.getString("myRole");
        boolean canManage = includeInviteCode || "admin".equalsIgnoreCase(myRole);
        row.put("myRole", myRole);
        row.put("canManage", canManage);
        row.put("inviteCode", canManage ? rs.getString("invite_code") : null);
        row.put("inviteCodeExpiresAt", rs.getTimestamp("invite_code_expires_at"));
        row.put("inviteCodeValidityDays", rs.getInt("invite_code_validity_days"));
        row.put("defaultMemberRole", rs.getString("default_member_role"));
        row.put("requireApproval", rs.getBoolean("require_approval"));
        row.put("memberLimit", rs.getInt("member_limit"));
        row.put("isPrimary", rs.getBoolean("is_primary"));
        row.put("memberCount", rs.getInt("memberCount"));
        row.put("kbCount", rs.getInt("kbCount"));
        row.put("pendingRequestCount", rs.getInt("pendingRequestCount"));
        row.put("createdAt", rs.getTimestamp("created_at"));
        return row;
    }

    public static String generateInviteCode() {
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            sb.append(INVITE_ALPHABET.charAt(RANDOM.nextInt(INVITE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String requiredText(Object raw, String label, int max) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (s.isEmpty()) throw new BusinessException(label + "不能为空");
        if (s.length() > max) throw new BusinessException(label + "不能超过" + max + "个字符");
        return s;
    }

    private String optionalText(Object raw, int max) {
        String s = raw == null ? "" : String.valueOf(raw).trim();
        if (s.length() > max) throw new BusinessException("内容不能超过" + max + "个字符");
        return s.isEmpty() ? null : s;
    }

    private String normalizeRole(Object raw, String fallback) {
        String s = raw == null ? "" : String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return fallback;
        if (!ROLES.contains(s)) throw new BusinessException("角色只能为 admin、editor 或 viewer");
        return s;
    }

    private int parseInt(Object raw, int fallback) {
        if (raw instanceof Number n) return n.intValue();
        try { return raw == null ? fallback : Integer.parseInt(String.valueOf(raw).trim()); } catch (Exception e) { return fallback; }
    }

    private boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }
}
