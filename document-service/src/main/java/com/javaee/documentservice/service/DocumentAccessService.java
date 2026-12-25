package com.javaee.documentservice.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.config.security.InternalServiceTokenProvider;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.entity.DocumentAccess;
import com.javaee.documentservice.mapper.DocumentAccessMapper;
import com.javaee.documentservice.security.RequestUserContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 文档与用户的协作访问控制。
 */
// 对应简历第 6 条「企业空间与在线协同」：grantAccess 为文档授予 owner/editor/viewer 协作角色（支持过期时间）。
@Service
public class DocumentAccessService {

    private static final Set<String> READ_ROLES = Set.of("owner", "editor", "viewer");
    private static final Set<String> WRITE_ROLES = Set.of("owner", "editor");

    @Autowired
    private DocumentAccessMapper documentAccessMapper;

    @Autowired
    private RequestUserContext requestUserContext;

    @Value("${user.service.url:http://localhost:8081}")
    private String userServiceUrl;
    @Autowired private InternalServiceTokenProvider internalServiceTokenProvider;

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private KbFolderService kbFolderService;

    private final RestTemplate restTemplate = new RestTemplate();

    /**
     * 校验用户是否存在于 user-service
     */
    private boolean userExists(Long userId) {
        try {
            String url = userServiceUrl + "/api/internal/users/" + userId;
            HttpHeaders headers = new HttpHeaders(); headers.set("X-Internal-Service-Token", internalServiceTokenProvider.getRequiredToken());
            org.springframework.http.ResponseEntity<java.util.Map> response = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), java.util.Map.class);
            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                Object code = response.getBody().get("code");
                // user-service 返回 code=200 表示成功，code=606 表示用户不存在
                return code != null && (code instanceof Number ? ((Number) code).intValue() == 200 : "200".equals(code.toString()));
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    // 查询文档的全部协作者及其角色、过期状态
    public List<Map<String, Object>> getCollaborators(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return Collections.emptyList();
        }
        List<DocumentAccess> list = documentAccessMapper.selectList(new QueryWrapper<DocumentAccess>()
                .eq("document_id", documentId));
        return list.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("userId", a.getUserId());
            m.put("role", a.getRole());
            m.put("expiresAt", a.getExpiresAt());
            m.put("expired", a.getExpiresAt() != null && a.getExpiresAt().isBefore(LocalDateTime.now()));
            m.put("createTime", a.getCreateTime());
            return m;
        }).collect(Collectors.toList());
    }

    // 撤销某用户对文档的协作授权
    public void revokeAccess(String documentId, Long userId) {
        if (documentId == null || documentId.isBlank()) {
            throw new BusinessException("文档ID不能为空");
        }
        if (userId == null) {
            throw new BusinessException("用户ID不能为空");
        }
        documentAccessMapper.delete(new QueryWrapper<DocumentAccess>()
                .eq("document_id", documentId)
                .eq("user_id", userId));
    }

    public void grantOwnerAccess(String documentId, String bucketName, Long userId) {
        grantAccess(documentId, bucketName, userId, "owner", 0);
    }

    public void grantAccess(String documentId, String bucketName, Long userId, String role) {
        grantAccess(documentId, bucketName, userId, role, 0);
    }

    // 授予协作者 owner/editor/viewer 角色，可按小时设置过期时间；已存在则更新授权
    public void grantAccess(String documentId, String bucketName, Long userId, String role, Integer expiresHours) {
        if (documentId == null || documentId.isBlank()) {
            throw new BusinessException("文档ID不能为空");
        }
        if (bucketName == null || bucketName.isBlank()) {
            throw new BusinessException("存储桶不能为空");
        }
        if (userId == null) {
            throw new BusinessException("用户ID不能为空");
        }
        // 校验被授权用户是否存在
        if (!userExists(userId)) {
            throw new BusinessException("用户不存在，请检查用户ID是否正确");
        }
        String normalizedRole = normalizeRole(role);
        int normalizedExpiry = expiresHours == null ? 0 : expiresHours;
        if (normalizedExpiry < 0 || normalizedExpiry > 8760) {
            throw new BusinessException("协作有效期必须在 0 到 8760 小时之间");
        }
        LocalDateTime expiresAt = normalizedExpiry == 0 ? null : LocalDateTime.now().plusHours(normalizedExpiry);
        DocumentAccess existing = documentAccessMapper.selectOne(new QueryWrapper<DocumentAccess>()
                .eq("document_id", documentId)
                .eq("user_id", userId));
        LocalDateTime now = LocalDateTime.now();
        if (existing == null) {
            DocumentAccess access = new DocumentAccess();
            access.setDocumentId(documentId);
            access.setBucketName(bucketName);
            access.setUserId(userId);
            access.setRole(normalizedRole);
            access.setExpiresAt(expiresAt);
            access.setCreateTime(now);
            access.setUpdateTime(now);
            documentAccessMapper.insert(access);
            return;
        }
        existing.setBucketName(bucketName);
        existing.setRole(normalizedRole);
        existing.setExpiresAt(expiresAt);
        existing.setUpdateTime(now);
        documentAccessMapper.updateById(existing);
    }

    // 断言当前用户可读文档，否则抛出无权异常
    public void assertCanRead(Document document, Long userId) {
        if (!canAccess(document, userId, READ_ROLES)) {
            throw new BusinessException("无权访问此文档");
        }
    }

    // 断言当前用户可写文档，否则抛出无权异常
    public void assertCanWrite(Document document, Long userId) {
        if (!canAccess(document, userId, WRITE_ROLES)) {
            throw new BusinessException("无权修改此文档（仅文档创建者、知识库负责人、管理员或指定更新维护人可修改）");
        }
    }

    // 断言当前用户可删除文档：系统管理员、文档创建者、知识库负责人(Owner)或知识库指定的删除权限人
    public void assertCanDelete(Document document, Long userId) {
        if (document == null || userId == null) {
            throw new BusinessException("无权删除此文档");
        }
        if (requestUserContext.isAdmin() || isOwner(document, userId)) {
            return;
        }
        String kbId = document.getKnowledgeBaseId();
        if (jdbcTemplate != null && kbId != null && !kbId.isBlank()) {
            try {
                List<Map<String, Object>> kbs = jdbcTemplate.queryForList(
                        "SELECT owner_user_id, deleter_user_ids_json FROM knowledge_base WHERE id=? AND deleted=0", kbId);
                if (!kbs.isEmpty()) {
                    Map<String, Object> kb = kbs.get(0);
                    if (String.valueOf(userId).equals(String.valueOf(kb.get("owner_user_id")))) {
                        return;
                    }
                    String deletersJson = kb.get("deleter_user_ids_json") == null ? "" : String.valueOf(kb.get("deleter_user_ids_json"));
                    if (KnowledgeBaseService.parseIdList(deletersJson).contains(userId)) {
                        return;
                    }
                }
            } catch (Exception ignored) { }
        }
        throw new BusinessException("无权删除此文档（仅知识库负责人、指定删除权限人、文档创建者或系统管理员可删除）");
    }

    // 断言当前用户可评论/建议：所有者、管理员或有效协作角色均可
    public void assertCanComment(Document document, Long userId) {
        if (isOwner(document, userId)) return;
        if (requestUserContext.isAdmin()) return;
        Long count = documentAccessMapper.selectCount(new QueryWrapper<DocumentAccess>()
                .eq("document_id", document.getId())
                .eq("user_id", userId)
                .in("role", READ_ROLES)
                .and(w -> w.isNull("expires_at").or().gt("expires_at", LocalDateTime.now())));
        if (count == null || count == 0) throw new BusinessException("当前文档权限不允许评论或建议");
    }

    // 判断用户是否为文档所有者
    public boolean isOwner(Document document, Long userId) {
        return document != null && userId != null
                && document.getUserId() != null && document.getUserId().equals(userId);
    }

    // 核心权限判断：所有者、平台管理员或未过期的文档协作授权
    private boolean canAccess(Document document, Long userId, Set<String> allowedRoles) {
        if (document == null || userId == null) {
            return false;
        }
        if (isOwner(document, userId)) {
            return true;
        }
        // A platform administrator may inspect and govern every document. Content
        // immutability is enforced separately for published/in-review documents.
        if (requestUserContext.isAdmin()) {
            return true;
        }
        Long count = documentAccessMapper.selectCount(new QueryWrapper<DocumentAccess>()
                .eq("document_id", document.getId())
                .eq("user_id", userId)
                .in("role", allowedRoles)
                .and(w -> w.isNull("expires_at").or().gt("expires_at", LocalDateTime.now())));
        if (count != null && count > 0) {
            return true;
        }
        if (!canAccessViaKnowledgeBase(document.getKnowledgeBaseId(), userId, allowedRoles)) {
            return false;
        }
        if (kbFolderService != null) {
            boolean writeRequired = !allowedRoles.contains("viewer");
            return kbFolderService.canAccessDocumentFolder(document, userId, false, writeRequired);
        }
        return true;
    }

    private boolean canAccessViaKnowledgeBase(String kbId, Long userId, Set<String> allowedRoles) {
        if (jdbcTemplate == null || kbId == null || kbId.isBlank() || userId == null) {
            return false;
        }
        try {
            List<Map<String, Object>> kbs = jdbcTemplate.queryForList(
                    """
                    SELECT owner_user_id, visibility,
                           manager_user_ids_json, reviewer_user_ids_json, editor_user_ids_json, deleter_user_ids_json
                    FROM knowledge_base WHERE id=? AND deleted=0
                    """, kbId);
            if (kbs.isEmpty()) return false;
            Map<String, Object> kb = kbs.get(0);
            if (String.valueOf(userId).equals(String.valueOf(kb.get("owner_user_id")))) {
                return true;
            }
            Integer activeUser = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM `user` WHERE id=? AND status=1", Integer.class, userId);
            if (activeUser == null || activeUser == 0) return false;
            boolean readOnlyCheck = allowedRoles.contains("viewer");
            List<Long> managers = KnowledgeBaseService.parseIdList(kb.get("manager_user_ids_json") == null ? null : String.valueOf(kb.get("manager_user_ids_json")));
            List<Long> editors = KnowledgeBaseService.parseIdList(kb.get("editor_user_ids_json") == null ? null : String.valueOf(kb.get("editor_user_ids_json")));
            List<Long> reviewers = KnowledgeBaseService.parseIdList(kb.get("reviewer_user_ids_json") == null ? null : String.valueOf(kb.get("reviewer_user_ids_json")));
            List<Long> deleters = KnowledgeBaseService.parseIdList(kb.get("deleter_user_ids_json") == null ? null : String.valueOf(kb.get("deleter_user_ids_json")));
            if (managers.contains(userId) || editors.contains(userId)) {
                return true;
            }
            if (readOnlyCheck && (reviewers.contains(userId) || deleters.contains(userId))) {
                return true;
            }
            if (readOnlyCheck && "ORGANIZATION".equals(String.valueOf(kb.get("visibility")))) {
                return true;
            }
            Set<String> userDepts = kbFolderService != null
                    ? kbFolderService.resolveUserDepartmentChain(userId)
                    : Collections.emptySet();
            List<Map<String, Object>> perms = jdbcTemplate.queryForList(
                    "SELECT subject_type, subject_id, role FROM kb_permission WHERE knowledge_base_id = ?", kbId);
            String uidStr = String.valueOf(userId);
            for (Map<String, Object> p : perms) {
                String st = p.get("subject_type") == null ? "" : String.valueOf(p.get("subject_type")).trim().toUpperCase(Locale.ROOT);
                String sid = p.get("subject_id") == null ? "" : String.valueOf(p.get("subject_id")).trim();
                String role = p.get("role") == null ? "" : String.valueOf(p.get("role")).trim().toLowerCase(Locale.ROOT);
                boolean matched = ("USER".equals(st) && uidStr.equals(sid))
                        || ("DEPT".equals(st) && userDepts.contains(sid));
                if (!matched) continue;
                if ("admin".equals(role) || allowedRoles.contains(role)) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private String minSpaceRole(String a, String b) {
        int ra = "admin".equals(a) ? 3 : ("editor".equals(a) ? 2 : 1);
        int rb = "admin".equals(b) ? 3 : ("editor".equals(b) ? 2 : 1);
        int m = Math.min(ra, rb);
        return m >= 3 ? "admin" : (m == 2 ? "editor" : "viewer");
    }

    private String normalizeRole(String role) {
        String normalized = role == null ? "editor" : role.trim().toLowerCase(Locale.ROOT);
        if (!READ_ROLES.contains(normalized)) {
            throw new BusinessException("不支持的协作角色: " + role);
        }
        return normalized;
    }
}
