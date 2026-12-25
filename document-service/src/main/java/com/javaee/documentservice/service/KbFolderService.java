package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.entity.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 知识库多级文件夹与独立权限控制服务（直连企微通讯录部门 + 个人授权）。
 * 权限模式：
 * - INHERIT：继承父文件夹或所属知识库权限（默认）
 * - ALL：所有对该知识库有访问权限的在职员工可见
 * - CUSTOM：仅管理员、知识库所有者、文件夹创建者以及 kb_folder_permission 显式授权的部门/成员可见
 * - ADMIN_ONLY：仅平台管理员与知识库所有者可见
 */
@Service
public class KbFolderService {
    private static final Set<String> MODES = Set.of("INHERIT", "ALL", "CUSTOM", "ADMIN_ONLY");
    private static final Set<String> SUBJECT_TYPES = Set.of("DEPT", "USER");
    private static final Set<String> ROLES = Set.of("viewer", "editor");

    private final JdbcTemplate jdbc;
    private final KnowledgeBaseService kbService;

    public KbFolderService(JdbcTemplate jdbc, KnowledgeBaseService kbService) {
        this.jdbc = jdbc;
        this.kbService = kbService;
    }

    /**
     * 列出用户在指定知识库中可见的文件夹列表（含权限摘要、权限明细与文档数）。
     */
    public List<Map<String, Object>> listFolders(String kbId, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        boolean canManageKb = Boolean.TRUE.equals(kb.get("canManage"));
        List<Map<String, Object>> allFolders = queryRawFolders(kbId);
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> f : allFolders) {
            byId.put(String.valueOf(f.get("id")), f);
        }
        Set<String> userDepts = resolveUserDepartmentChain(userId);
        Map<String, List<Map<String, Object>>> permsByFolder = loadPermissionsByKb(kbId);
        Map<String, Integer> docCounts = countActiveDocsByFolder(kbId);
        Long kbOwnerId = kb.get("ownerUserId") instanceof Number n ? n.longValue() : null;

        List<Map<String, Object>> visible = new ArrayList<>();
        for (Map<String, Object> f : allFolders) {
            String folderId = String.valueOf(f.get("id"));
            boolean readable = admin || canManageKb
                    || canAccessFolderInternal(folderId, kbOwnerId, userId, userDepts, byId, permsByFolder, false);
            if (!readable) continue;

            Map<String, Object> item = new LinkedHashMap<>(f);
            List<Map<String, Object>> perms = permsByFolder.getOrDefault(folderId, List.of());
            item.put("permissions", perms);
            item.put("permissionSummary", buildPermissionSummary(String.valueOf(f.get("permissionMode")), perms));
            item.put("documentCount", docCounts.getOrDefault(folderId, 0));
            item.put("canManage", admin || canManageKb);
            item.put("canEdit", admin || canManageKb
                    || canAccessFolderInternal(folderId, kbOwnerId, userId, userDepts, byId, permsByFolder, true));
            visible.add(item);
        }
        return visible;
    }

    @Transactional
    public Map<String, Object> createFolder(String kbId, Map<String, Object> body, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库管理员或所有者可以新建文件夹");
        }
        String name = requiredName(body.get("name"));
        String parentId = blankToNull(body.get("parentId"));
        if (parentId != null && !existsInKb(kbId, parentId)) {
            throw new BusinessException("上级文件夹不存在");
        }
        String mode = normalizeMode(body.get("permissionMode"), "INHERIT");
        boolean approvalRequired = Boolean.TRUE.equals(body.get("approvalRequired"));
        int sortOrder = parseInt(body.get("sortOrder"), 0);
        String id = "fld-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_folder (id, knowledge_base_id, parent_id, name, permission_mode, approval_required, sort_order, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, kbId, parentId, name, mode, approvalRequired ? 1 : 0, sortOrder, userId);

        if (body.get("permissions") instanceof List<?> permList && !permList.isEmpty()) {
            replacePermissionsInternal(id, permList, userId);
            if ("INHERIT".equals(mode)) {
                jdbc.update("UPDATE kb_folder SET permission_mode='CUSTOM' WHERE id=?", id);
            }
        }
        return getFolder(kbId, id, userId, admin);
    }

    @Transactional
    public Map<String, Object> updateFolder(String kbId, String folderId, Map<String, Object> body, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库管理员或所有者可以修改文件夹");
        }
        if (!existsInKb(kbId, folderId)) {
            throw new BusinessException("文件夹不存在");
        }
        if (body.containsKey("name")) {
            jdbc.update("UPDATE kb_folder SET name=? WHERE id=? AND knowledge_base_id=?",
                    requiredName(body.get("name")), folderId, kbId);
        }
        if (body.containsKey("parentId")) {
            String newParent = blankToNull(body.get("parentId"));
            if (folderId.equals(newParent)) {
                throw new BusinessException("不能将文件夹移动到自身下");
            }
            if (newParent != null && !existsInKb(kbId, newParent)) {
                throw new BusinessException("目标上级文件夹不存在");
            }
            if (newParent != null && isDescendant(kbId, folderId, newParent)) {
                throw new BusinessException("不能将文件夹移动到其子文件夹下");
            }
            jdbc.update("UPDATE kb_folder SET parent_id=? WHERE id=? AND knowledge_base_id=?",
                    newParent, folderId, kbId);
        }
        if (body.containsKey("permissionMode")) {
            String mode = normalizeMode(body.get("permissionMode"), "INHERIT");
            jdbc.update("UPDATE kb_folder SET permission_mode=? WHERE id=? AND knowledge_base_id=?",
                    mode, folderId, kbId);
        }
        if (body.containsKey("approvalRequired")) {
            boolean approvalRequired = Boolean.TRUE.equals(body.get("approvalRequired"))
                    || "true".equalsIgnoreCase(String.valueOf(body.get("approvalRequired")));
            jdbc.update("UPDATE kb_folder SET approval_required=? WHERE id=? AND knowledge_base_id=?",
                    approvalRequired ? 1 : 0, folderId, kbId);
        }
        if (body.containsKey("sortOrder")) {
            jdbc.update("UPDATE kb_folder SET sort_order=? WHERE id=? AND knowledge_base_id=?",
                    parseInt(body.get("sortOrder"), 0), folderId, kbId);
        }
        return getFolder(kbId, folderId, userId, admin);
    }

    @Transactional
    public void deleteFolder(String kbId, String folderId, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库管理员或所有者可以删除文件夹");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, parent_id FROM kb_folder WHERE id=? AND knowledge_base_id=?", folderId, kbId);
        if (rows.isEmpty()) {
            throw new BusinessException("文件夹不存在");
        }
        String parentId = rows.get(0).get("parent_id") == null ? null : String.valueOf(rows.get(0).get("parent_id"));
        // 文档和子文件夹自动上移至父级（或根目录），不会丢失文档
        jdbc.update("UPDATE document SET folder_id=? WHERE knowledge_base_id=? AND folder_id=?", parentId, kbId, folderId);
        jdbc.update("UPDATE kb_folder SET parent_id=? WHERE knowledge_base_id=? AND parent_id=?", parentId, kbId, folderId);
        jdbc.update("DELETE FROM kb_folder_permission WHERE folder_id=?", folderId);
        jdbc.update("DELETE FROM kb_folder WHERE id=? AND knowledge_base_id=?", folderId, kbId);
    }

    public List<Map<String, Object>> listFolderPermissions(String kbId, String folderId, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库管理员或所有者可以查看文件夹权限");
        }
        if (!existsInKb(kbId, folderId)) {
            throw new BusinessException("文件夹不存在");
        }
        return loadPermissionsByKb(kbId).getOrDefault(folderId, List.of());
    }

    @Transactional
    public Map<String, Object> saveFolderPermissionsBatch(String kbId, String folderId, Map<String, Object> body, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库管理员或所有者可以配置文件夹权限");
        }
        if (!existsInKb(kbId, folderId)) {
            throw new BusinessException("文件夹不存在");
        }
        String mode = normalizeMode(body.get("permissionMode"), "INHERIT");
        jdbc.update("UPDATE kb_folder SET permission_mode=? WHERE id=? AND knowledge_base_id=?", mode, folderId, kbId);
        if ("CUSTOM".equals(mode)) {
            Object raw = body.get("permissions");
            List<?> items = raw instanceof List<?> list ? list : List.of();
            replacePermissionsInternal(folderId, items, userId);
        } else {
            jdbc.update("DELETE FROM kb_folder_permission WHERE folder_id=?", folderId);
        }
        return getFolder(kbId, folderId, userId, admin);
    }

    @Transactional
    public void moveDocumentToFolder(String kbId, String docId, String folderId, Long userId, boolean admin) {
        Map<String, Object> kb = kbService.getAccessible(kbId, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new BusinessException("只有知识库管理员或所有者可以调整文档目录");
        }
        String cleanFolder = blankToNull(folderId);
        if (cleanFolder != null && !existsInKb(kbId, cleanFolder)) {
            throw new BusinessException("目标文件夹不存在");
        }
        int updated = jdbc.update(
                "UPDATE document SET folder_id=? WHERE id=? AND knowledge_base_id=? AND status='active'",
                cleanFolder, docId, kbId);
        if (updated == 0) {
            throw new BusinessException("文档不存在或不属于当前知识库");
        }
    }

    /**
     * 确保指定知识库下存在同名子目录（供企微群聊图片/文件自动沉淀使用），存在则复用，不存在则按 INHERIT 创建。
     */
    @Transactional
    public Map<String, Object> ensureFolder(String kbId, String rawName, String rawParentId, Long userId, boolean admin) {
        kbService.getAccessible(kbId, userId, admin);
        String name = requiredName(rawName);
        String parentId = blankToNull(rawParentId);
        List<Map<String, Object>> existing = parentId == null
                ? jdbc.queryForList("SELECT id FROM kb_folder WHERE knowledge_base_id=? AND name=? AND (parent_id IS NULL OR parent_id='') LIMIT 1", kbId, name)
                : jdbc.queryForList("SELECT id FROM kb_folder WHERE knowledge_base_id=? AND name=? AND parent_id=? LIMIT 1", kbId, name, parentId);
        if (!existing.isEmpty()) {
            String id = String.valueOf(existing.get(0).get("id"));
            return queryRawFolders(kbId).stream().filter(f -> id.equals(String.valueOf(f.get("id")))).findFirst().orElse(Map.of("id", id, "name", name));
        }
        String id = "fld-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_folder (id, knowledge_base_id, parent_id, name, permission_mode, approval_required, sort_order, created_by)
                VALUES (?, ?, ?, ?, 'INHERIT', 0, 0, ?)
                """, id, kbId, parentId, name, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("knowledgeBaseId", kbId);
        out.put("parentId", parentId);
        out.put("name", name);
        out.put("permissionMode", "INHERIT");
        out.put("approvalRequired", false);
        return out;
    }

    /**
     * 判断某文件夹（或其任意祖先目录）是否开启了上传/删除需审批。
     */
    public boolean isApprovalRequired(String kbId, String folderId) {
        if (folderId == null || folderId.isBlank()) return false;
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> f : queryRawFolders(kbId)) {
            byId.put(String.valueOf(f.get("id")), f);
        }
        String cursor = folderId;
        Set<String> seen = new HashSet<>();
        while (cursor != null && !cursor.isBlank() && seen.add(cursor) && seen.size() <= 16) {
            Map<String, Object> folder = byId.get(cursor);
            if (folder == null) return false;
            if (Boolean.TRUE.equals(folder.get("approvalRequired"))) return true;
            Object parent = folder.get("parentId");
            cursor = parent == null ? null : String.valueOf(parent);
        }
        return false;
    }

    /**
     * 核心过滤方法：供文档列表与 RAG `/api/documents/accessible-ids` 统一调用，
     * 确保未授权文件夹内的文档既不出现在列表，也绝不会被 RAG 检索或引用。
     */
    public List<Document> filterAccessibleDocuments(List<Document> documents, Long userId, boolean admin) {
        if (admin || documents == null || documents.isEmpty()) {
            return documents == null ? List.of() : documents;
        }
        boolean anyWithFolder = documents.stream().anyMatch(d -> d.getFolderId() != null && !d.getFolderId().isBlank());
        if (!anyWithFolder) {
            return documents;
        }
        Set<String> userDepts = resolveUserDepartmentChain(userId);
        Map<String, Map<String, Map<String, Object>>> foldersCache = new HashMap<>();
        Map<String, Map<String, List<Map<String, Object>>>> permsCache = new HashMap<>();
        Map<String, Long> kbOwnerCache = new HashMap<>();

        List<Document> allowed = new ArrayList<>(documents.size());
        for (Document doc : documents) {
            String folderId = doc.getFolderId();
            if (folderId == null || folderId.isBlank()) {
                allowed.add(doc);
                continue;
            }
            String kbId = (doc.getKnowledgeBaseId() == null || doc.getKnowledgeBaseId().isBlank())
                    ? "default" : doc.getKnowledgeBaseId();
            Map<String, Map<String, Object>> byId = foldersCache.computeIfAbsent(kbId, id -> {
                Map<String, Map<String, Object>> m = new LinkedHashMap<>();
                for (Map<String, Object> f : queryRawFolders(id)) m.put(String.valueOf(f.get("id")), f);
                return m;
            });
            // 若 folderId 不在 kb_folder（例如历史脏值），按根目录处理
            if (!byId.containsKey(folderId)) {
                allowed.add(doc);
                continue;
            }
            Map<String, List<Map<String, Object>>> permsByFolder = permsCache.computeIfAbsent(kbId, this::loadPermissionsByKb);
            Long kbOwnerId = kbOwnerCache.computeIfAbsent(kbId, id -> {
                Map<String, Object> kb = kbService.getAny(id);
                return kb != null && kb.get("ownerUserId") instanceof Number n ? n.longValue() : null;
            });
            if (canAccessFolderInternal(folderId, kbOwnerId, userId, userDepts, byId, permsByFolder, false)) {
                allowed.add(doc);
            }
        }
        return allowed;
    }

    /**
     * 单文档文件夹权限判定（供 DocumentAccessService 调用）。
     */
    public boolean canAccessDocumentFolder(Document document, Long userId, boolean admin, boolean writeRequired) {
        if (admin || document == null) return true;
        String folderId = document.getFolderId();
        if (folderId == null || folderId.isBlank()) return true;
        String kbId = (document.getKnowledgeBaseId() == null || document.getKnowledgeBaseId().isBlank())
                ? "default" : document.getKnowledgeBaseId();
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> f : queryRawFolders(kbId)) byId.put(String.valueOf(f.get("id")), f);
        if (!byId.containsKey(folderId)) return true;
        Map<String, Object> kb = kbService.getAny(kbId);
        Long kbOwnerId = kb != null && kb.get("ownerUserId") instanceof Number n ? n.longValue() : null;
        Set<String> userDepts = resolveUserDepartmentChain(userId);
        Map<String, List<Map<String, Object>>> permsByFolder = loadPermissionsByKb(kbId);
        return canAccessFolderInternal(folderId, kbOwnerId, userId, userDepts, byId, permsByFolder, writeRequired);
    }

    private boolean canAccessFolderInternal(String folderId,
                                            Long kbOwnerId,
                                            Long userId,
                                            Set<String> userDepts,
                                            Map<String, Map<String, Object>> byId,
                                            Map<String, List<Map<String, Object>>> permsByFolder,
                                            boolean writeRequired) {
        if (userId == null) return false;
        if (kbOwnerId != null && kbOwnerId.equals(userId)) return true;

        String cursor = folderId;
        Set<String> visited = new HashSet<>();
        while (cursor != null && !cursor.isBlank() && visited.add(cursor) && visited.size() <= 16) {
            Map<String, Object> folder = byId.get(cursor);
            if (folder == null) return true;
            String mode = String.valueOf(folder.getOrDefault("permissionMode", "INHERIT")).toUpperCase(Locale.ROOT);
            if ("INHERIT".equals(mode)) {
                Object parent = folder.get("parentId");
                cursor = parent == null ? null : String.valueOf(parent);
                continue;
            }
            if ("ALL".equals(mode)) {
                return !writeRequired;
            }
            if ("ADMIN_ONLY".equals(mode)) {
                return false;
            }
            if ("CUSTOM".equals(mode)) {
                List<Map<String, Object>> perms = permsByFolder.getOrDefault(cursor, List.of());
                String uidStr = String.valueOf(userId);
                for (Map<String, Object> p : perms) {
                    String st = String.valueOf(p.get("subjectType")).toUpperCase(Locale.ROOT);
                    String sid = String.valueOf(p.get("subjectId"));
                    String role = String.valueOf(p.getOrDefault("role", "viewer")).toLowerCase(Locale.ROOT);
                    boolean matched = ("USER".equals(st) && uidStr.equals(sid))
                            || ("DEPT".equals(st) && userDepts.contains(sid));
                    if (!matched) continue;
                    if (!writeRequired || "editor".equals(role) || "admin".equals(role)) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        }
        // 所有层级均为 INHERIT -> 继承知识库本身权限
        return true;
    }

    /**
     * 解析用户所属企微部门及其全部上级部门链（支持多级组织架构：授权父部门时，子部门成员自动拥有权限）。
     */
    public Set<String> resolveUserDepartmentChain(Long userId) {
        Set<String> depts = new LinkedHashSet<>();
        if (userId == null) return depts;
        try {
            List<String> rows = jdbc.query("SELECT dept_id FROM `user` WHERE id=? AND status=1",
                    (rs, n) -> rs.getString("dept_id"), userId);
            if (rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()) return depts;
            String current = rows.get(0).trim();
            int depth = 0;
            while (current != null && !current.isBlank() && depts.add(current) && depth++ < 12) {
                List<String> parents = jdbc.query(
                        "SELECT parent_id FROM sys_department WHERE id=? AND status=1",
                        (rs, n) -> rs.getString("parent_id"), current);
                current = parents.isEmpty() ? null : parents.get(0);
            }
        } catch (Exception ignored) { }
        return depts;
    }

    private void replacePermissionsInternal(String folderId, List<?> items, Long actorUserId) {
        jdbc.update("DELETE FROM kb_folder_permission WHERE folder_id=?", folderId);
        for (Object obj : items) {
            if (!(obj instanceof Map<?, ?> m)) continue;
            String st = m.get("subjectType") == null ? "" : String.valueOf(m.get("subjectType")).trim().toUpperCase(Locale.ROOT);
            String sid = m.get("subjectId") == null ? "" : String.valueOf(m.get("subjectId")).trim();
            String role = m.get("role") == null ? "viewer" : String.valueOf(m.get("role")).trim().toLowerCase(Locale.ROOT);
            if (!SUBJECT_TYPES.contains(st) || sid.isEmpty()) continue;
            if (!ROLES.contains(role)) role = "viewer";
            String pid = "fp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbc.update("""
                    INSERT INTO kb_folder_permission (id, folder_id, subject_type, subject_id, role, created_by)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE role=VALUES(role), created_by=VALUES(created_by)
                    """, pid, folderId, st, sid, role, actorUserId);
        }
    }

    private Map<String, Object> getFolder(String kbId, String folderId, Long userId, boolean admin) {
        return listFolders(kbId, userId, admin).stream()
                .filter(f -> folderId.equals(String.valueOf(f.get("id"))))
                .findFirst()
                .orElseThrow(() -> new BusinessException("文件夹不存在"));
    }

    private List<Map<String, Object>> queryRawFolders(String kbId) {
        try {
            return jdbc.query("""
                    SELECT id, knowledge_base_id AS knowledgeBaseId, parent_id AS parentId,
                           name, permission_mode AS permissionMode, COALESCE(approval_required, 0) AS approvalRequired,
                           sort_order AS sortOrder, created_by AS createdBy, created_at AS createdAt, updated_at AS updatedAt
                    FROM kb_folder
                    WHERE knowledge_base_id = ?
                    ORDER BY sort_order ASC, created_at ASC
                    """, (rs, n) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getString("id"));
                row.put("knowledgeBaseId", rs.getString("knowledgeBaseId"));
                row.put("parentId", rs.getString("parentId"));
                row.put("name", rs.getString("name"));
                row.put("permissionMode", rs.getString("permissionMode"));
                row.put("approvalRequired", rs.getBoolean("approvalRequired"));
                row.put("sortOrder", rs.getInt("sortOrder"));
                row.put("createdBy", rs.getObject("createdBy"));
                row.put("createdAt", rs.getTimestamp("createdAt"));
                row.put("updatedAt", rs.getTimestamp("updatedAt"));
                return row;
            }, kbId);
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, List<Map<String, Object>>> loadPermissionsByKb(String kbId) {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT fp.id, fp.folder_id AS folderId, fp.subject_type AS subjectType,
                           fp.subject_id AS subjectId, fp.role, fp.created_at AS createdAt,
                           CASE WHEN fp.subject_type='DEPT' THEN d.name ELSE COALESCE(u.nickname, u.username) END AS subjectName
                    FROM kb_folder_permission fp
                    JOIN kb_folder f ON f.id = fp.folder_id AND f.knowledge_base_id = ?
                    LEFT JOIN sys_department d ON fp.subject_type='DEPT' AND d.id = fp.subject_id
                    LEFT JOIN `user` u ON fp.subject_type='USER'
                      AND CONVERT(CAST(u.id AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci = fp.subject_id
                    ORDER BY fp.subject_type ASC, fp.created_at ASC
                    """, rs -> {
                String fid = rs.getString("folderId");
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("id", rs.getString("id"));
                p.put("folderId", fid);
                p.put("subjectType", rs.getString("subjectType"));
                p.put("subjectId", rs.getString("subjectId"));
                p.put("subjectName", rs.getString("subjectName"));
                p.put("role", rs.getString("role"));
                result.computeIfAbsent(fid, k -> new ArrayList<>()).add(p);
            }, kbId);
        } catch (Exception ignored) { }
        return result;
    }

    private Map<String, Integer> countActiveDocsByFolder(String kbId) {
        Map<String, Integer> counts = new HashMap<>();
        try {
            jdbc.query("""
                    SELECT folder_id, COUNT(*) AS cnt
                    FROM document
                    WHERE knowledge_base_id = ? AND status = 'active' AND folder_id IS NOT NULL AND folder_id <> ''
                    GROUP BY folder_id
                    """, rs -> {
                counts.put(rs.getString("folder_id"), rs.getInt("cnt"));
            }, kbId);
        } catch (Exception ignored) { }
        return counts;
    }

    private String buildPermissionSummary(String mode, List<Map<String, Object>> perms) {
        String m = mode == null ? "INHERIT" : mode.toUpperCase(Locale.ROOT);
        if ("INHERIT".equals(m)) return "继承知识库";
        if ("ALL".equals(m)) return "全员可见";
        if ("ADMIN_ONLY".equals(m)) return "仅管理员";
        if (perms == null || perms.isEmpty()) return "仅管理员";
        List<String> names = perms.stream()
                .map(p -> p.get("subjectName") != null ? String.valueOf(p.get("subjectName")) : String.valueOf(p.get("subjectId")))
                .distinct()
                .toList();
        if (names.size() <= 2) return String.join("、", names);
        return names.get(0) + "、" + names.get(1) + " 等" + names.size() + "项";
    }

    private boolean existsInKb(String kbId, String folderId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_folder WHERE id=? AND knowledge_base_id=?",
                Integer.class, folderId, kbId);
        return c != null && c > 0;
    }

    private boolean isDescendant(String kbId, String ancestorId, String candidateId) {
        Map<String, String> parentMap = new HashMap<>();
        for (Map<String, Object> f : queryRawFolders(kbId)) {
            parentMap.put(String.valueOf(f.get("id")), f.get("parentId") == null ? null : String.valueOf(f.get("parentId")));
        }
        String cursor = candidateId;
        Set<String> seen = new HashSet<>();
        while (cursor != null && seen.add(cursor)) {
            if (ancestorId.equals(cursor)) return true;
            cursor = parentMap.get(cursor);
        }
        return false;
    }

    private String requiredName(Object raw) {
        String name = raw == null ? "" : String.valueOf(raw).trim();
        if (name.isEmpty()) throw new BusinessException("文件夹名称不能为空");
        if (name.length() > 128) throw new BusinessException("文件夹名称不能超过 128 个字符");
        return name;
    }

    private String normalizeMode(Object raw, String fallback) {
        String m = raw == null ? "" : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (m.isEmpty()) return fallback;
        if (!MODES.contains(m)) throw new BusinessException("不支持的文件夹权限模式: " + raw);
        return m;
    }

    private String blankToNull(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    private int parseInt(Object raw, int fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(raw).trim()); } catch (Exception e) { return fallback; }
    }
}
