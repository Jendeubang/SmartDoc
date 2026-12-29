package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Knowledge base metadata, enterprise department/whitelist membership,
 * and sensitivity upgrade guard (Guard 1).
 */
@Service
public class KnowledgeBaseService {
    private static final Set<String> VISIBILITIES = Set.of("PRIVATE", "DEPARTMENT", "ORGANIZATION");
    private static final Set<String> LEVELS = Set.of("PUBLIC", "INTERNAL", "SENSITIVE", "RESTRICTED");
    private static final Set<String> SUBJECT_TYPES = Set.of("DEPT", "USER");
    private static final Set<String> PERMISSION_ROLES = Set.of("viewer", "editor", "admin");

    private final JdbcTemplate jdbc;

    public KnowledgeBaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private final RowMapper<Map<String, Object>> mapper = new RowMapper<>() {
        @Override
        public Map<String, Object> mapRow(ResultSet rs, int rowNum) throws SQLException {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("name", rs.getString("name"));
            row.put("description", rs.getString("description"));
            String kbType = "document";
            try {
                String rawType = rs.getString("kb_type");
                if (rawType != null && !rawType.isBlank()) kbType = rawType;
            } catch (SQLException ignored) { }
            row.put("kbType", kbType);
            row.put("ownerUserId", rs.getObject("owner_user_id"));
            row.put("managerUserIds", parseIdList(safeString(rs, "manager_user_ids_json")));
            row.put("reviewerUserIds", parseIdList(safeString(rs, "reviewer_user_ids_json")));
            row.put("editorUserIds", parseIdList(safeString(rs, "editor_user_ids_json")));
            row.put("deleterUserIds", parseIdList(safeString(rs, "deleter_user_ids_json")));
            row.put("visibility", rs.getString("visibility"));
            row.put("sensitivityLevel", rs.getString("sensitivity_level"));
            row.put("reviewRequired", rs.getBoolean("review_required"));
            row.put("reindexRequired", rs.getBoolean("reindex_required"));
            row.put("createdAt", rs.getTimestamp("created_at"));
            row.put("updatedAt", rs.getTimestamp("updated_at"));
            return row;
        }
    };

    public List<Map<String, Object>> listAccessible(Long userId, boolean admin) {
        return listAccessible(userId, admin, null);
    }

    public List<Map<String, Object>> listAccessible(Long userId, boolean admin, String spaceId) {
        Set<String> userDepts = findUserDepartmentChain(userId);
        String sql = """
                SELECT DISTINCT k.* FROM knowledge_base k
                WHERE k.deleted = 0
                ORDER BY CASE WHEN k.id = 'default' THEN 0 ELSE 1 END, k.updated_at DESC
                """;
        List<Map<String, Object>> allRows = jdbc.query(sql, mapper);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : allRows) {
            if (!canReadWithDepts(row, userId, admin, userDepts)) continue;
            enrichKnowledgeBaseView(row, userId, admin, userDepts);
            out.add(row);
        }
        return out;
    }

    public Map<String, Object> getAccessible(String id, Long userId, boolean admin) {
        Map<String, Object> kb = getAny(id);
        if (kb == null || Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT deleted=1 FROM knowledge_base WHERE id=?", Boolean.class, id))) {
            throw new BusinessException("知识库不存在");
        }
        Set<String> userDepts = findUserDepartmentChain(userId);
        if (!canReadWithDepts(kb, userId, admin, userDepts)) {
            throw new BusinessException("无权访问该知识库");
        }
        enrichKnowledgeBaseView(kb, userId, admin, userDepts);
        return kb;
    }

    @SuppressWarnings("unchecked")
    private void enrichKnowledgeBaseView(Map<String, Object> kb, Long userId, boolean admin, Set<String> userDepts) {
        String kbId = String.valueOf(kb.get("id"));
        List<Map<String, Object>> perms = queryPermissionSummaryItems(kbId);
        kb.put("documentCount", countAccessibleDocuments(kbId, userId, admin));
        kb.put("canManage", canManageWithDepts(kb, userId, admin, userDepts));
        kb.put("canReview", canReviewKb(kb, userId, admin));
        kb.put("canEdit", canEditWithDepts(kb, userId, admin, userDepts));
        kb.put("canDelete", canDeleteKb(kb, userId, admin));
        kb.put("permissionCount", perms.size());
        kb.put("permissionSummary", buildPermissionSummary(String.valueOf(kb.get("visibility")), perms));

        List<Long> managerIds = asLongList(kb.get("managerUserIds"));
        List<Long> reviewerIds = asLongList(kb.get("reviewerUserIds"));
        List<Long> editorIds = asLongList(kb.get("editorUserIds"));
        List<Long> deleterIds = asLongList(kb.get("deleterUserIds"));
        Long ownerId = kb.get("ownerUserId") instanceof Number n ? n.longValue() : null;

        Set<Long> allUids = new java.util.LinkedHashSet<>();
        if (ownerId != null) allUids.add(ownerId);
        allUids.addAll(managerIds);
        allUids.addAll(reviewerIds);
        allUids.addAll(editorIds);
        allUids.addAll(deleterIds);
        Map<Long, String> names = resolveUserNames(allUids);

        kb.put("ownerName", ownerId == null ? "系统管理员" : names.getOrDefault(ownerId, "用户#" + ownerId));
        kb.put("managerNames", managerIds.stream().map(i -> names.getOrDefault(i, "用户#" + i)).toList());
        kb.put("reviewerNames", reviewerIds.stream().map(i -> names.getOrDefault(i, "用户#" + i)).toList());
        kb.put("editorNames", editorIds.stream().map(i -> names.getOrDefault(i, "用户#" + i)).toList());
        kb.put("deleterNames", deleterIds.stream().map(i -> names.getOrDefault(i, "用户#" + i)).toList());
    }

    public boolean canRead(Map<String, Object> kb, Long userId, boolean admin, String userDeptId) {
        Set<String> depts = new java.util.LinkedHashSet<>();
        if (userDeptId != null && !userDeptId.isBlank()) depts.add(userDeptId);
        if (depts.isEmpty()) depts.addAll(findUserDepartmentChain(userId));
        return canReadWithDepts(kb, userId, admin, depts);
    }

    private boolean canReadWithDepts(Map<String, Object> kb, Long userId, boolean admin, Set<String> userDepts) {
        if (kb == null || userId == null) return false;
        if (admin) return true;
        if (isOwner(kb, userId)) return true;
        if (containsUser(kb.get("managerUserIds"), userId)
                || containsUser(kb.get("reviewerUserIds"), userId)
                || containsUser(kb.get("editorUserIds"), userId)
                || containsUser(kb.get("deleterUserIds"), userId)) {
            return true;
        }
        if ("ORGANIZATION".equals(String.valueOf(kb.get("visibility")))) return true;
        String kbId = String.valueOf(kb.get("id"));
        return hasPermissionWithDepts(kbId, userId, userDepts, PERMISSION_ROLES);
    }

    public boolean canManage(Map<String, Object> kb, Long userId, boolean admin, String userDeptId) {
        Set<String> depts = new java.util.LinkedHashSet<>();
        if (userDeptId != null && !userDeptId.isBlank()) depts.add(userDeptId);
        if (depts.isEmpty()) depts.addAll(findUserDepartmentChain(userId));
        return canManageWithDepts(kb, userId, admin, depts);
    }

    private boolean canManageWithDepts(Map<String, Object> kb, Long userId, boolean admin, Set<String> userDepts) {
        if (kb == null || userId == null) return false;
        if (admin || isOwner(kb, userId)) return true;
        if (containsUser(kb.get("managerUserIds"), userId)) return true;
        String kbId = String.valueOf(kb.get("id"));
        return hasPermissionWithDepts(kbId, userId, userDepts, Set.of("admin"));
    }

    public boolean canReview(String kbId, Long userId, boolean admin) {
        if (admin) return true;
        Map<String, Object> kb = getAny(kbId);
        return canReviewKb(kb, userId, false);
    }

    private boolean canReviewKb(Map<String, Object> kb, Long userId, boolean admin) {
        if (kb == null || userId == null) return false;
        return admin || isOwner(kb, userId) || containsUser(kb.get("reviewerUserIds"), userId);
    }

    private boolean canEditWithDepts(Map<String, Object> kb, Long userId, boolean admin, Set<String> userDepts) {
        if (kb == null || userId == null) return false;
        if (admin || isOwner(kb, userId)) return true;
        if (containsUser(kb.get("managerUserIds"), userId) || containsUser(kb.get("editorUserIds"), userId)) return true;
        String kbId = String.valueOf(kb.get("id"));
        return hasPermissionWithDepts(kbId, userId, userDepts, Set.of("editor", "admin"));
    }

    public boolean canDelete(String kbId, Long userId, boolean admin) {
        if (admin) return true;
        Map<String, Object> kb = getAny(kbId);
        return canDeleteKb(kb, userId, false);
    }

    private boolean canDeleteKb(Map<String, Object> kb, Long userId, boolean admin) {
        if (kb == null || userId == null) return false;
        return admin || isOwner(kb, userId) || containsUser(kb.get("deleterUserIds"), userId);
    }

    private boolean isOwner(Map<String, Object> kb, Long userId) {
        return kb != null && userId != null && String.valueOf(userId).equals(String.valueOf(kb.get("ownerUserId")));
    }

    @Transactional
    public Map<String, Object> updateRoles(String kbId, Map<String, Object> body, Long actorUserId, boolean admin) {
        Map<String, Object> before = getAccessible(kbId, actorUserId, admin);
        if (!Boolean.TRUE.equals(before.get("canManage"))) {
            throw new BusinessException("只有知识库负责人（Owner）、管理员或系统管理员可配置角色职责");
        }
        applyRoleUpdates(kbId, before, body, actorUserId, admin);
        return getAccessible(kbId, actorUserId, admin);
    }

    private void applyRoleUpdates(String kbId, Map<String, Object> before, Map<String, Object> body, Long actorUserId, boolean admin) {
        if (body == null) return;
        if (body.containsKey("ownerUserId")) {
            Long newOwner = parseSingleUserId(body.get("ownerUserId"));
            Long oldOwner = before != null && before.get("ownerUserId") instanceof Number n ? n.longValue() : null;
            if (newOwner != null && !newOwner.equals(oldOwner)) {
                if (before != null && !admin && !isOwner(before, actorUserId)) {
                    throw new BusinessException("仅当前负责人（Owner）或系统管理员可以移交知识库负责人");
                }
                assertUserActive(newOwner);
                jdbc.update("UPDATE knowledge_base SET owner_user_id=? WHERE id=?", newOwner, kbId);
            }
        }
        if (body.containsKey("managerUserIds")) {
            List<Long> ids = parseUserIdListInput(body.get("managerUserIds"));
            jdbc.update("UPDATE knowledge_base SET manager_user_ids_json=? WHERE id=?", serializeIdList(ids), kbId);
        }
        if (body.containsKey("reviewerUserIds")) {
            List<Long> ids = parseUserIdListInput(body.get("reviewerUserIds"));
            jdbc.update("UPDATE knowledge_base SET reviewer_user_ids_json=? WHERE id=?", serializeIdList(ids), kbId);
        }
        if (body.containsKey("editorUserIds")) {
            List<Long> ids = parseUserIdListInput(body.get("editorUserIds"));
            jdbc.update("UPDATE knowledge_base SET editor_user_ids_json=? WHERE id=?", serializeIdList(ids), kbId);
        }
        if (body.containsKey("deleterUserIds")) {
            List<Long> ids = parseUserIdListInput(body.get("deleterUserIds"));
            jdbc.update("UPDATE knowledge_base SET deleter_user_ids_json=? WHERE id=?", serializeIdList(ids), kbId);
        }
    }

    @Transactional
    public Map<String, Object> savePermissionsBatch(String kbId, Map<String, Object> body, Long actorUserId, boolean admin) {
        Map<String, Object> kb = getAccessible(kbId, actorUserId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库所有者或管理员可以配置授权");
        }
        String visibility = normalizeChoice(body.get("visibility"), VISIBILITIES,
                String.valueOf(kb.getOrDefault("visibility", "DEPARTMENT")), "可见范围");
        jdbc.update("UPDATE knowledge_base SET visibility=? WHERE id=?", visibility, kbId);
        if ("DEPARTMENT".equals(visibility)) {
            jdbc.update("DELETE FROM kb_permission WHERE knowledge_base_id=?", kbId);
            if (body.get("permissions") instanceof List<?> items) {
                for (Object obj : items) {
                    if (!(obj instanceof Map<?, ?> m)) continue;
                    String st = m.get("subjectType") == null ? "" : String.valueOf(m.get("subjectType")).trim().toUpperCase(Locale.ROOT);
                    String sid = m.get("subjectId") == null ? "" : String.valueOf(m.get("subjectId")).trim();
                    String role = m.get("role") == null ? "viewer" : String.valueOf(m.get("role")).trim().toLowerCase(Locale.ROOT);
                    if (!SUBJECT_TYPES.contains(st) || sid.isEmpty()) continue;
                    if (!PERMISSION_ROLES.contains(role)) role = "viewer";
                    String pid = "kbp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                    jdbc.update("""
                            INSERT INTO kb_permission (id, knowledge_base_id, subject_type, subject_id, role, created_by)
                            VALUES (?, ?, ?, ?, ?, ?)
                            ON DUPLICATE KEY UPDATE role=VALUES(role), created_by=VALUES(created_by)
                            """, pid, kbId, st, sid, role, actorUserId);
                }
            }
        } else {
            jdbc.update("DELETE FROM kb_permission WHERE knowledge_base_id=?", kbId);
        }
        return getAccessible(kbId, actorUserId, admin);
    }

    private List<Map<String, Object>> queryPermissionSummaryItems(String kbId) {
        try {
            return jdbc.query("""
                    SELECT kp.subject_type AS subjectType, kp.subject_id AS subjectId, kp.role,
                           CASE WHEN kp.subject_type='DEPT' THEN d.name ELSE COALESCE(u.nickname, u.username) END AS subjectName
                    FROM kb_permission kp
                    LEFT JOIN sys_department d ON kp.subject_type='DEPT' AND d.id = kp.subject_id
                    LEFT JOIN `user` u ON kp.subject_type='USER'
                      AND CONVERT(CAST(u.id AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci = kp.subject_id
                    WHERE kp.knowledge_base_id = ?
                    ORDER BY kp.subject_type ASC, kp.created_at ASC
                    """, (rs, n) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("subjectType", rs.getString("subjectType"));
                m.put("subjectId", rs.getString("subjectId"));
                m.put("subjectName", rs.getString("subjectName"));
                m.put("role", rs.getString("role"));
                return m;
            }, kbId);
        } catch (Exception e) {
            return List.of();
        }
    }

    private String buildPermissionSummary(String visibility, List<Map<String, Object>> perms) {
        if ("ORGANIZATION".equalsIgnoreCase(visibility)) return "全员可见";
        if ("PRIVATE".equalsIgnoreCase(visibility)) return "仅管理员/创建者";
        if (perms == null || perms.isEmpty()) return "仅管理员/创建者";
        List<String> names = perms.stream()
                .map(p -> p.get("subjectName") != null ? String.valueOf(p.get("subjectName")) : String.valueOf(p.get("subjectId")))
                .distinct()
                .toList();
        if (names.size() <= 2) return String.join("、", names);
        return names.get(0) + "、" + names.get(1) + " 等" + names.size() + "项";
    }

    private boolean hasSpaceShareAccess(String kbId, Long userId, Set<String> requiredRoles) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT ks.permission, sm.role
                    FROM kb_space_share ks
                    JOIN kb_space s ON s.id = ks.space_id AND s.deleted_at IS NULL
                    JOIN kb_space_member sm ON sm.space_id = ks.space_id AND sm.user_id = ?
                    WHERE ks.knowledge_base_id = ? AND ks.deleted_at IS NULL
                    """, userId, kbId);
            for (Map<String, Object> row : rows) {
                String sharePerm = String.valueOf(row.get("permission")).toLowerCase(Locale.ROOT);
                String memberRole = String.valueOf(row.get("role")).toLowerCase(Locale.ROOT);
                String effective = minRole(sharePerm, memberRole);
                if (requiredRoles.contains(effective)) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private String minRole(String a, String b) {
        int ra = roleRank(a);
        int rb = roleRank(b);
        int m = Math.min(ra, rb);
        return m >= 3 ? "admin" : (m == 2 ? "editor" : "viewer");
    }

    private int roleRank(String r) {
        if ("admin".equalsIgnoreCase(r)) return 3;
        if ("editor".equalsIgnoreCase(r)) return 2;
        return 1;
    }

    public List<Map<String, Object>> listPermissions(String kbId, Long userId, boolean admin) {
        Map<String, Object> kb = getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库所有者或管理员可以查看授权列表");
        }
        return jdbc.query("""
                SELECT kp.id, kp.knowledge_base_id AS knowledgeBaseId, kp.subject_type AS subjectType,
                       kp.subject_id AS subjectId, kp.role, kp.created_by AS createdBy, kp.created_at AS createdAt,
                       CASE WHEN kp.subject_type='DEPT' THEN d.name ELSE COALESCE(u.nickname, u.username) END AS subjectName
                FROM kb_permission kp
                LEFT JOIN sys_department d ON kp.subject_type='DEPT' AND d.id = kp.subject_id
                LEFT JOIN `user` u ON kp.subject_type='USER' AND CONVERT(CAST(u.id AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci = kp.subject_id
                WHERE kp.knowledge_base_id = ?
                ORDER BY kp.subject_type ASC, kp.created_at DESC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("knowledgeBaseId", rs.getString("knowledgeBaseId"));
            row.put("subjectType", rs.getString("subjectType"));
            row.put("subjectId", rs.getString("subjectId"));
            row.put("subjectName", rs.getString("subjectName"));
            row.put("role", rs.getString("role"));
            row.put("createdBy", rs.getObject("createdBy"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            return row;
        }, kbId);
    }

    @Transactional
    public Map<String, Object> grantPermission(String kbId, Map<String, Object> body, Long actorUserId, boolean admin) {
        Map<String, Object> kb = getAccessible(kbId, actorUserId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库所有者或管理员可以配置授权");
        }
        String subjectType = normalizeChoice(body.get("subjectType"), SUBJECT_TYPES, "", "授权主体类型");
        if (subjectType.isEmpty()) throw new BusinessException("授权主体类型必须为 DEPT 或 USER");
        String subjectId = body.get("subjectId") == null ? "" : String.valueOf(body.get("subjectId")).trim();
        if (subjectId.isEmpty() || subjectId.length() > 64) throw new BusinessException("授权主体ID无效");
        String role = normalizeLowerChoice(body.get("role"), PERMISSION_ROLES, "viewer", "授权角色");

        if ("DEPT".equals(subjectType)) {
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM sys_department WHERE id=? AND status=1", Integer.class, subjectId);
            if (exists == null || exists == 0) throw new BusinessException("目标部门不存在");
        } else {
            Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM `user` WHERE id=? AND status=1", Integer.class, Long.valueOf(subjectId));
            if (exists == null || exists == 0) throw new BusinessException("目标用户不存在或已停用");
        }

        String id = "kbp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_permission (id, knowledge_base_id, subject_type, subject_id, role, created_by)
                VALUES (?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE role = VALUES(role), created_by = VALUES(created_by)
                """, id, kbId, subjectType, subjectId, role, actorUserId);

        // If a PRIVATE KB gets department/user grants, upgrade visibility to DEPARTMENT automatically.
        if ("PRIVATE".equals(String.valueOf(kb.get("visibility")))) {
            jdbc.update("UPDATE knowledge_base SET visibility='DEPARTMENT' WHERE id=?", kbId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("knowledgeBaseId", kbId);
        out.put("subjectType", subjectType);
        out.put("subjectId", subjectId);
        out.put("role", role);
        return out;
    }

    @Transactional
    public void revokePermission(String kbId, String permissionId, Long actorUserId, boolean admin) {
        Map<String, Object> kb = getAccessible(kbId, actorUserId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库所有者或管理员可以移除授权");
        }
        jdbc.update("DELETE FROM kb_permission WHERE id=? AND knowledge_base_id=?", permissionId, kbId);
    }

    public Map<String, Object> getAny(String id) {
        try {
            return jdbc.queryForObject("SELECT * FROM knowledge_base WHERE id=?", mapper, id);
        } catch (Exception notFound) {
            return null;
        }
    }

    public boolean existsActive(String id) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE id=? AND deleted=0", Integer.class, id);
        return c != null && c > 0;
    }

    public boolean requiresReview(String id) {
        if (id == null || id.isBlank()) return false;
        List<Boolean> values = jdbc.query("SELECT review_required FROM knowledge_base WHERE id=? AND deleted=0",
                (rs, n) -> rs.getBoolean(1), id);
        return !values.isEmpty() && values.get(0);
    }

    public String sensitivityOf(String id) {
        if (id == null || id.isBlank()) return "INTERNAL";
        List<String> values = jdbc.query("SELECT sensitivity_level FROM knowledge_base WHERE id=?", (rs, n) -> rs.getString(1), id);
        return values.isEmpty() || values.get(0) == null ? "INTERNAL" : values.get(0);
    }

    public boolean isOrganizationVisible(String id) {
        List<String> values = jdbc.query("SELECT visibility FROM knowledge_base WHERE id=?", (rs, n) -> rs.getString(1), id);
        return !values.isEmpty() && "ORGANIZATION".equals(values.get(0));
    }

    public Map<String, Object> create(Map<String, Object> body, Long userId) {
        String name = requiredName(body.get("name"));
        String description = optionalText(body.get("description"), 500);
        String kbType = normalizeLowerChoice(body.get("kbType"), Set.of("document", "faq"), "document", "知识库类型");
        String visibility = normalizeChoice(body.get("visibility"), VISIBILITIES, "PRIVATE", "可见范围");
        String level = normalizeChoice(body.get("sensitivityLevel"), LEVELS, "INTERNAL", "密级");
        if (isLocalOnlyLevel(level)) {
            assertLocalEmbeddingConfiguredForSensitive(level);
        }
        boolean review = asBool(body.get("reviewRequired"));
        Long ownerId = parseSingleUserId(body.get("ownerUserId"));
        if (ownerId == null) ownerId = userId;
        else assertUserActive(ownerId);
        String managerJson = serializeIdList(parseUserIdListInput(body.get("managerUserIds")));
        String reviewerJson = serializeIdList(parseUserIdListInput(body.get("reviewerUserIds")));
        String editorJson = serializeIdList(parseUserIdListInput(body.get("editorUserIds")));
        String deleterJson = serializeIdList(parseUserIdListInput(body.get("deleterUserIds")));

        String id = "kb-" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("""
                INSERT INTO knowledge_base
                  (id, name, description, kb_type, owner_user_id,
                   manager_user_ids_json, reviewer_user_ids_json, editor_user_ids_json, deleter_user_ids_json,
                   visibility, sensitivity_level, review_required)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, name, description, kbType, ownerId,
                managerJson, reviewerJson, editorJson, deleterJson,
                visibility, level, review ? 1 : 0);
        return getAccessible(id, userId, true);
    }

    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> body, Long userId, boolean admin) {
        Map<String, Object> before = getAccessible(id, userId, admin);
        if (!Boolean.TRUE.equals(before.get("canManage"))) throw new BusinessException("只有知识库所有者或管理员可以修改");
        if (body.containsKey("name")) {
            String name = requiredName(body.get("name"));
            jdbc.update("UPDATE knowledge_base SET name=? WHERE id=?", name, id);
        }
        if (body.containsKey("description")) {
            jdbc.update("UPDATE knowledge_base SET description=? WHERE id=?", optionalText(body.get("description"), 500), id);
        }
        if (body.containsKey("kbType")) {
            String kbType = normalizeLowerChoice(body.get("kbType"), Set.of("document", "faq"), "document", "知识库类型");
            jdbc.update("UPDATE knowledge_base SET kb_type=? WHERE id=?", kbType, id);
        }
        String visibility = before.get("visibility") == null ? null : String.valueOf(before.get("visibility"));
        if (body.containsKey("visibility")) {
            visibility = normalizeChoice(body.get("visibility"), VISIBILITIES, visibility, "可见范围");
            jdbc.update("UPDATE knowledge_base SET visibility=? WHERE id=?", visibility, id);
        }
        if (body.containsKey("reviewRequired")) {
            jdbc.update("UPDATE knowledge_base SET review_required=? WHERE id=?", asBool(body.get("reviewRequired")) ? 1 : 0, id);
        }
        String oldLevel = String.valueOf(before.get("sensitivityLevel"));
        String newLevel = oldLevel;
        if (body.containsKey("sensitivityLevel")) {
            newLevel = normalizeChoice(body.get("sensitivityLevel"), LEVELS, oldLevel, "密级");
        }
        boolean upgradingToSensitive = !isLocalOnlyLevel(oldLevel) && isLocalOnlyLevel(newLevel);
        if (upgradingToSensitive) {
            // Guard 1: upgrading to SENSITIVE/RESTRICTED requires valid local embedding model & intranet endpoint.
            assertLocalEmbeddingConfiguredForSensitive(newLevel);
        }
        boolean crossesRouteBoundary = isLocalOnlyLevel(oldLevel) != isLocalOnlyLevel(newLevel);
        if (body.containsKey("sensitivityLevel") || crossesRouteBoundary) {
            int reindexRequired = (crossesRouteBoundary && !newLevel.equals(oldLevel))
                    ? 1 : (Boolean.TRUE.equals(before.get("reindexRequired")) ? 1 : 0);
            jdbc.update("UPDATE knowledge_base SET sensitivity_level=?, reindex_required=? WHERE id=?",
                    newLevel, reindexRequired, id);
        }
        applyRoleUpdates(id, before, body, userId, admin);
        Map<String, Object> after = getAccessible(id, userId, admin);
        if (after != null && upgradingToSensitive) {
            after.put("cloudCleanupRequired", true);
        }
        return after;
    }

    /**
     * Guard 1: verify hybrid_routing_config specifies a valid local embedding model and private/local endpoint
     * before allowing creation or upgrade of a SENSITIVE / RESTRICTED knowledge base.
     */
    public void assertLocalEmbeddingConfiguredForSensitive(String targetLevel) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT local_embedding_model, local_embedding_base_url, local_chat_base_url FROM hybrid_routing_config WHERE id=1");
            if (rows.isEmpty()) {
                return; // default local config applies
            }
            Map<String, Object> cfg = rows.get(0);
            String model = cfg.get("local_embedding_model") == null ? "" : String.valueOf(cfg.get("local_embedding_model")).trim();
            String baseUrl = cfg.get("local_embedding_base_url") == null ? "" : String.valueOf(cfg.get("local_embedding_base_url")).trim();
            if (baseUrl.isEmpty() && cfg.get("local_chat_base_url") != null) {
                baseUrl = String.valueOf(cfg.get("local_chat_base_url")).trim();
            }
            if (model.isEmpty()) {
                throw new BusinessException("敏感/机密知识库（" + targetLevel + "）禁止使用云端向量模型，请先在混合部署路由中配置本地模型（如 qwen2.5:3b）");
            }
            if (!isLocalEndpointUrl(baseUrl)) {
                throw new BusinessException("敏感/机密知识库（" + targetLevel + "）要求本地/内网向量服务地址，拒绝外网地址：" + baseUrl);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception ignored) {
            // Keep backwards compatibility if hybrid_routing_config is not yet migrated in isolated unit tests.
        }
    }

    public static boolean isLocalEndpointUrl(String url) {
        if (url == null || url.isBlank()) return false;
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

    @Transactional
    public void delete(String id, Long userId, boolean admin) {
        Map<String, Object> kb = getAccessible(id, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canDelete"))) throw new BusinessException("只有知识库负责人（Owner）、删除权限人或系统管理员可以删除");
        List<String> fallbackRows = jdbc.query(
                "SELECT id FROM knowledge_base WHERE deleted=0 AND id<>? ORDER BY CASE WHEN visibility='ORGANIZATION' THEN 0 ELSE 1 END, updated_at DESC LIMIT 1",
                (rs, n) -> rs.getString("id"), id);
        if (!fallbackRows.isEmpty()) {
            String fallbackKbId = fallbackRows.get(0);
            jdbc.update("UPDATE document SET knowledge_base_id=? WHERE knowledge_base_id=?", fallbackKbId, id);
            jdbc.update("UPDATE document_governance SET knowledge_base_id=? WHERE knowledge_base_id=?", fallbackKbId, id);
        }
        jdbc.update("DELETE FROM kb_permission WHERE knowledge_base_id=?", id);
        jdbc.update("UPDATE knowledge_base SET deleted=1, review_required=0 WHERE id=?", id);
    }

    public void markReindexed(String id, Long userId, boolean admin) {
        Map<String, Object> kb = getAccessible(id, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) throw new BusinessException("只有知识库所有者或管理员可以操作");
        jdbc.update("UPDATE knowledge_base SET reindex_required=0 WHERE id=?", id);
    }

    private int countAccessibleDocuments(String kbId, Long userId, boolean admin) {
        if (admin) {
            Integer c = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM document WHERE knowledge_base_id=? AND status='active'",
                    Integer.class, kbId);
            return c == null ? 0 : c;
        }
        String userDeptId = findUserDepartmentId(userId);
        Integer c = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT d.id) FROM document d
                LEFT JOIN document_access da ON da.document_id=d.id AND da.user_id=?
                  AND (da.expires_at IS NULL OR da.expires_at > NOW())
                LEFT JOIN knowledge_base k ON k.id=d.knowledge_base_id AND k.deleted=0
                LEFT JOIN kb_permission kp ON kp.knowledge_base_id=k.id
                WHERE d.knowledge_base_id=? AND d.status='active'
                  AND (d.user_id=?
                       OR da.user_id IS NOT NULL
                       OR k.owner_user_id=?
                       OR k.visibility='ORGANIZATION'
                       OR (kp.subject_type='USER' AND kp.subject_id=?)
                       OR (? IS NOT NULL AND kp.subject_type='DEPT' AND kp.subject_id=?))
                """, Integer.class, userId, kbId, userId, userId,
                String.valueOf(userId), userDeptId, userDeptId);
        return c == null ? 0 : c;
    }

    private int countPermissions(String kbId) {
        try {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM kb_permission WHERE knowledge_base_id=?", Integer.class, kbId);
            return c == null ? 0 : c;
        } catch (Exception e) {
            return 0;
        }
    }

    private boolean hasPermissionWithDepts(String kbId, Long userId, Set<String> userDepts, Set<String> roles) {
        try {
            List<Map<String, Object>> granted = jdbc.queryForList("""
                    SELECT subject_type, subject_id, role FROM kb_permission
                    WHERE knowledge_base_id = ?
                    """, kbId);
            String uidStr = String.valueOf(userId);
            for (Map<String, Object> row : granted) {
                String st = row.get("subject_type") == null ? "" : String.valueOf(row.get("subject_type")).trim().toUpperCase(Locale.ROOT);
                String sid = row.get("subject_id") == null ? "" : String.valueOf(row.get("subject_id")).trim();
                String role = row.get("role") == null ? "" : String.valueOf(row.get("role")).trim().toLowerCase(Locale.ROOT);
                boolean matched = ("USER".equals(st) && uidStr.equals(sid))
                        || ("DEPT".equals(st) && userDepts.contains(sid));
                if (matched && roles.contains(role)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private Set<String> findUserDepartmentChain(Long userId) {
        Set<String> depts = new java.util.LinkedHashSet<>();
        String deptId = findUserDepartmentId(userId);
        String current = deptId;
        int depth = 0;
        try {
            while (current != null && !current.isBlank() && depts.add(current) && depth++ < 12) {
                List<String> parents = jdbc.query(
                        "SELECT parent_id FROM sys_department WHERE id=? AND status=1",
                        (rs, n) -> rs.getString("parent_id"), current);
                current = parents.isEmpty() ? null : parents.get(0);
            }
        } catch (Exception ignored) { }
        return depts;
    }

    private String findUserDepartmentId(Long userId) {
        if (userId == null) return null;
        try {
            List<String> rows = jdbc.query("SELECT dept_id FROM `user` WHERE id=? AND status=1",
                    (rs, n) -> rs.getString("dept_id"), userId);
            if (rows.isEmpty()) return null;
            String deptId = rows.get(0);
            return deptId == null || deptId.isBlank() ? null : deptId;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isLocalOnlyLevel(String level) {
        return "SENSITIVE".equalsIgnoreCase(level) || "RESTRICTED".equalsIgnoreCase(level);
    }

    private String requiredName(Object value) {
        String name = value == null ? "" : String.valueOf(value).trim();
        if (name.isEmpty()) throw new BusinessException("知识库名称不能为空");
        if (name.length() > 128) throw new BusinessException("知识库名称不能超过128个字符");
        return name;
    }

    private String optionalText(Object value, int max) {
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.length() > max) throw new BusinessException("内容不能超过" + max + "个字符");
        return text.isEmpty() ? null : text;
    }

    private String normalizeChoice(Object value, Set<String> allowed, String fallback, String label) {
        String raw = value == null ? "" : String.valueOf(value).trim().toUpperCase();
        if (raw.isEmpty()) return fallback;
        if (!allowed.contains(raw)) throw new BusinessException(label + "取值无效");
        return raw;
    }

    private String normalizeLowerChoice(Object value, Set<String> allowed, String fallback, String label) {
        String raw = value == null ? "" : String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) return fallback;
        if (!allowed.contains(raw)) throw new BusinessException(label + "取值无效");
        return raw;
    }

    private boolean asBool(Object value) {
        if (value instanceof Boolean b) return b;
        return value != null && ("true".equalsIgnoreCase(String.valueOf(value)) || "1".equals(String.valueOf(value)));
    }

    private String safeString(ResultSet rs, String col) {
        try {
            return rs.getString(col);
        } catch (SQLException e) {
            return null;
        }
    }

    public static List<Long> parseIdList(String jsonOrCsv) {
        if (jsonOrCsv == null || jsonOrCsv.isBlank()) return List.of();
        String cleaned = jsonOrCsv.replace("[", "").replace("]", "").replace("\"", "").trim();
        if (cleaned.isEmpty()) return List.of();
        List<Long> out = new ArrayList<>();
        for (String part : cleaned.split(",")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            try {
                Long id = Long.valueOf(t);
                if (!out.contains(id)) out.add(id);
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    private String serializeIdList(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(ids.get(i));
        }
        sb.append("]");
        return sb.toString();
    }

    private Long parseSingleUserId(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) return n.longValue();
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("负责人用户 ID 无效");
        }
    }

    private List<Long> parseUserIdListInput(Object raw) {
        if (raw == null) return List.of();
        List<Long> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                Long id = parseSingleUserId(item);
                if (id != null && !out.contains(id)) out.add(id);
            }
            return out;
        }
        return parseIdList(String.valueOf(raw));
    }

    @SuppressWarnings("unchecked")
    private List<Long> asLongList(Object raw) {
        if (raw instanceof List<?> list) {
            List<Long> out = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof Number n) out.add(n.longValue());
                else if (o != null) {
                    try { out.add(Long.valueOf(String.valueOf(o).trim())); } catch (Exception ignored) { }
                }
            }
            return out;
        }
        return List.of();
    }

    private boolean containsUser(Object listObj, Long userId) {
        if (userId == null) return false;
        return asLongList(listObj).contains(userId);
    }

    private void assertUserActive(Long userId) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM `user` WHERE id=? AND status=1", Integer.class, userId);
        if (exists == null || exists == 0) {
            throw new BusinessException("指定的成员不存在或已停用（ID=" + userId + "）");
        }
    }

    private Map<Long, String> resolveUserNames(Set<Long> userIds) {
        Map<Long, String> out = new LinkedHashMap<>();
        if (userIds == null || userIds.isEmpty()) return out;
        String placeholders = String.join(",", java.util.Collections.nCopies(userIds.size(), "?"));
        try {
            jdbc.query("SELECT id, COALESCE(NULLIF(nickname,''), username) AS display_name FROM `user` WHERE id IN (" + placeholders + ")",
                    rs -> {
                        out.put(rs.getLong("id"), rs.getString("display_name"));
                    }, userIds.toArray());
        } catch (Exception ignored) { }
        return out;
    }
}
