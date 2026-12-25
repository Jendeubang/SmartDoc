package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.entity.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 文件夹级上传/删除审批拦截服务（对标 InfoHub folder_approval.go）：
 * - 当文件夹（或其任意上级文件夹）开启 approval_required=1 时，
 *   非豁免成员的上传进入待审批状态（暂不参与检索），删除转为待审批请求（不立即软删除）。
 * - 知识库 Owner、知识库管理负责人（Manager）与系统管理员自动豁免。
 */
@Service
public class FolderApprovalService {
    private final JdbcTemplate jdbc;
    private final KbFolderService kbFolderService;
    private final KnowledgeBaseService kbService;

    public FolderApprovalService(JdbcTemplate jdbc, KbFolderService kbFolderService, KnowledgeBaseService kbService) {
        this.jdbc = jdbc;
        this.kbFolderService = kbFolderService;
        this.kbService = kbService;
    }

    public boolean isExempt(String kbId, Long userId, boolean admin) {
        if (admin) return true;
        if (userId == null) return false;
        Map<String, Object> kb = kbService.getAny(kbId);
        if (kb == null) return false;
        return kbService.canManage(kb, userId, false, null);
    }

    @Transactional
    public boolean maybeQueueUploadApproval(Document doc, Long userId, boolean admin) {
        if (doc == null || doc.getFolderId() == null || doc.getFolderId().isBlank()) return false;
        String kbId = (doc.getKnowledgeBaseId() == null || doc.getKnowledgeBaseId().isBlank())
                ? "default" : doc.getKnowledgeBaseId();
        if (!kbFolderService.isApprovalRequired(kbId, doc.getFolderId())) return false;
        if (isExempt(kbId, userId, admin)) return false;

        jdbc.update("UPDATE document_governance SET status='in_review', updated_at=NOW() WHERE document_id=?", doc.getId());
        Integer existing = jdbc.queryForObject("""
                SELECT COUNT(*) FROM kb_folder_approval_request
                WHERE document_id=? AND action_type='upload' AND status='pending'
                """, Integer.class, doc.getId());
        if (existing != null && existing > 0) return true;

        String id = "far-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_folder_approval_request
                  (id, knowledge_base_id, folder_id, document_id, document_title, action_type, status,
                   requester_user_id, requester_name, created_at)
                VALUES (?, ?, ?, ?, ?, 'upload', 'pending', ?, ?, NOW())
                """, id, kbId, doc.getFolderId(), doc.getId(), doc.getTitle(), userId, resolveUserName(userId));
        return true;
    }

    @Transactional
    public boolean maybeQueueDeleteApproval(Document doc, Long userId, boolean admin) {
        if (doc == null || doc.getFolderId() == null || doc.getFolderId().isBlank()) return false;
        String kbId = (doc.getKnowledgeBaseId() == null || doc.getKnowledgeBaseId().isBlank())
                ? "default" : doc.getKnowledgeBaseId();
        if (!kbFolderService.isApprovalRequired(kbId, doc.getFolderId())) return false;
        if (isExempt(kbId, userId, admin)) return false;

        Integer existing = jdbc.queryForObject("""
                SELECT COUNT(*) FROM kb_folder_approval_request
                WHERE document_id=? AND action_type='delete' AND status='pending'
                """, Integer.class, doc.getId());
        if (existing != null && existing > 0) return true;

        String id = "far-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_folder_approval_request
                  (id, knowledge_base_id, folder_id, document_id, document_title, action_type, status,
                   requester_user_id, requester_name, created_at)
                VALUES (?, ?, ?, ?, ?, 'delete', 'pending', ?, ?, NOW())
                """, id, kbId, doc.getFolderId(), doc.getId(), doc.getTitle(), userId, resolveUserName(userId));
        return true;
    }

    public List<Map<String, Object>> listRequests(Long userId, boolean admin, String status, String kbId) {
        StringBuilder sql = new StringBuilder("""
                SELECT r.*, k.name AS kb_name, f.name AS folder_name
                FROM kb_folder_approval_request r
                LEFT JOIN knowledge_base k ON k.id = r.knowledge_base_id
                LEFT JOIN kb_folder f ON f.id = r.folder_id
                WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            sql.append(" AND r.status=?");
            args.add(status.trim().toLowerCase(Locale.ROOT));
        }
        if (kbId != null && !kbId.isBlank()) {
            sql.append(" AND r.knowledge_base_id=?");
            args.add(kbId.trim());
        }
        sql.append(" ORDER BY r.created_at DESC LIMIT 300");

        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("knowledgeBaseId", rs.getString("knowledge_base_id"));
            m.put("kbName", rs.getString("kb_name"));
            m.put("folderId", rs.getString("folder_id"));
            m.put("folderName", rs.getString("folder_name"));
            m.put("documentId", rs.getString("document_id"));
            m.put("documentTitle", rs.getString("document_title"));
            m.put("actionType", rs.getString("action_type"));
            m.put("status", rs.getString("status"));
            m.put("requesterUserId", rs.getObject("requester_user_id"));
            m.put("requesterName", rs.getString("requester_name"));
            m.put("reviewerUserId", rs.getObject("reviewer_user_id"));
            m.put("reviewerName", rs.getString("reviewer_name"));
            m.put("reason", rs.getString("reason"));
            m.put("createdAt", rs.getTimestamp("created_at"));
            m.put("reviewedAt", rs.getTimestamp("reviewed_at"));
            return m;
        }, args.toArray());

        if (admin) return rows;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String rowKb = String.valueOf(r.get("knowledgeBaseId"));
            Object reqUid = r.get("requesterUserId");
            boolean isRequester = reqUid != null && String.valueOf(userId).equals(String.valueOf(reqUid));
            boolean canReview = kbService.canReview(rowKb, userId, false);
            if (isRequester || canReview) {
                out.add(r);
            }
        }
        return out;
    }

    @Transactional
    public Map<String, Object> batchDecide(List<String> ids, String decision, String reason, Long userId, boolean admin) {
        if (ids == null || ids.isEmpty()) throw new BusinessException("请选择至少一条审批记录");
        String normDecision = decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT);
        if (!"approve".equals(normDecision) && !"reject".equals(normDecision)) {
            throw new BusinessException("不支持的审批动作: " + decision);
        }
        String reviewerName = resolveUserName(userId);
        List<String> succeeded = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();

        for (String id : ids) {
            try {
                List<Map<String, Object>> found = jdbc.queryForList(
                        "SELECT * FROM kb_folder_approval_request WHERE id=?", id);
                if (found.isEmpty()) {
                    failed.add(Map.of("id", id, "error", "审批记录不存在"));
                    continue;
                }
                Map<String, Object> req = found.get(0);
                if (!"pending".equalsIgnoreCase(String.valueOf(req.get("status")))) {
                    failed.add(Map.of("id", id, "error", "该申请已处理"));
                    continue;
                }
                String kbId = String.valueOf(req.get("knowledge_base_id"));
                if (!admin && !kbService.canReview(kbId, userId, false)) {
                    failed.add(Map.of("id", id, "error", "无权审批该知识库请求"));
                    continue;
                }
                String docId = String.valueOf(req.get("document_id"));
                String actionType = String.valueOf(req.get("action_type"));
                String newStatus = "approve".equals(normDecision) ? "approved" : "rejected";

                if ("upload".equalsIgnoreCase(actionType)) {
                    if ("approve".equals(normDecision)) {
                        jdbc.update("""
                                UPDATE document_governance
                                SET status='published', effective_from=COALESCE(effective_from, CURDATE()),
                                    reviewed_by=?, reviewed_at=NOW(), published_at=NOW(), reject_reason=NULL, updated_at=NOW()
                                WHERE document_id=?
                                """, userId, docId);
                    } else {
                        jdbc.update("""
                                UPDATE document_governance
                                SET status='draft', reject_reason=?, updated_at=NOW()
                                WHERE document_id=?
                                """, (reason == null || reason.isBlank()) ? "文件夹上传审批未通过" : reason.trim(), docId);
                    }
                } else if ("delete".equalsIgnoreCase(actionType) && "approve".equals(normDecision)) {
                    jdbc.update("UPDATE document SET status='deleted', update_time=NOW() WHERE id=?", docId);
                }

                jdbc.update("""
                        UPDATE kb_folder_approval_request
                        SET status=?, reviewer_user_id=?, reviewer_name=?, reason=?, reviewed_at=NOW()
                        WHERE id=?
                        """, newStatus, userId, reviewerName, reason == null ? null : reason.trim(), id);
                succeeded.add(id);
            } catch (Exception e) {
                failed.add(Map.of("id", id, "error", e.getMessage() == null ? "审批失败" : e.getMessage()));
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("succeeded", succeeded);
        res.put("failed", failed);
        res.put("succeededCount", succeeded.size());
        res.put("failedCount", failed.size());
        return res;
    }

    private String resolveUserName(Long userId) {
        if (userId == null) return "系统";
        try {
            List<String> rows = jdbc.query(
                    "SELECT COALESCE(NULLIF(nickname,''), username) FROM `user` WHERE id=?",
                    (rs, n) -> rs.getString(1), userId);
            if (!rows.isEmpty() && rows.get(0) != null) return rows.get(0);
        } catch (Exception ignored) { }
        return "用户#" + userId;
    }
}
