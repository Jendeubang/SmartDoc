package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.vo.DocumentVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Additive document lifecycle ledger. The legacy document.status remains the
 * trash/active flag; governance status is kept separately so existing document
 * APIs and permissions keep working.
 */
@Service
public class DocumentGovernanceService {
    public static final Set<String> STATES = Set.of("draft", "in_review", "published", "superseded", "expired", "archived");
    private static final Map<String, String> NEXT = Map.ofEntries(
            Map.entry("draft|submit_review", "in_review"),
            Map.entry("in_review|reject", "draft"),
            Map.entry("in_review|approve", "published"),
            Map.entry("published|expire", "expired"),
            Map.entry("published|deactivate", "expired"),
            Map.entry("published|new_version", "superseded"),
            Map.entry("expired|new_version", "superseded"),
            Map.entry("expired|archive", "archived"),
            Map.entry("superseded|archive", "archived")
    );

    private final JdbcTemplate jdbc;
    private final DocumentMapper documentMapper;
    private final KnowledgeBaseService knowledgeBases;

    public DocumentGovernanceService(JdbcTemplate jdbc, DocumentMapper documentMapper,
                                     KnowledgeBaseService knowledgeBases) {
        this.jdbc = jdbc;
        this.documentMapper = documentMapper;
        this.knowledgeBases = knowledgeBases;
    }

    /**
     * Called after a document is created. Ordinary KBs auto-publish; KBs with
     * reviewRequired start as draft. Re-uploading the same title in the same KB
     * creates a new revision with the previous doc_no and an incremented version.
     */
    @Transactional
    public Map<String, Object> initializeDocument(String documentId) {
        Map<String, Object> existing = findRecord(documentId);
        if (existing != null) return existing;
        Document document = documentMapper.selectById(documentId);
        if (document == null) return null;
        String kbId = document.getKnowledgeBaseId() == null || document.getKnowledgeBaseId().isBlank()
                ? "default" : document.getKnowledgeBaseId();
        boolean review = knowledgeBases.requiresReview(kbId);
        String docNo = "DOC-" + documentId.replace("-", "").substring(0, Math.min(8, documentId.replace("-", "").length())).toUpperCase();
        String version = "A/0";
        List<Map<String, Object>> previous = jdbc.queryForList("""
                SELECT g.doc_no, g.doc_version FROM document_governance g
                JOIN document d ON d.id=g.document_id
                WHERE d.knowledge_base_id=? AND d.title=? AND g.document_id<>? AND d.status='active'
                ORDER BY g.created_at DESC LIMIT 1
                """, kbId, document.getTitle(), documentId);
        if (!previous.isEmpty()) {
            docNo = String.valueOf(previous.get(0).get("doc_no"));
            version = nextVersion(String.valueOf(previous.get(0).get("doc_version")));
        }
        LocalDateTime now = LocalDateTime.now();
        String id = "gov-" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("""
                INSERT INTO document_governance
                  (id, document_id, knowledge_base_id, doc_no, doc_version, status, owner_user_id,
                   published_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, documentId, kbId, docNo, version, review ? "draft" : "published",
                document.getUserId(), review ? null : now, now, now);
        if (!review) supersedeOtherPublished(documentId, kbId, docNo, now);
        return findRecord(documentId);
    }

    public Map<String, Object> findRecord(String documentId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT g.*, d.title, d.user_id, d.knowledge_base_id AS document_kb_id,
                       d.folder_id AS folder_id, f.name AS folder_name,
                       d.status AS document_status, k.name AS kb_name,
                       k.review_required, k.sensitivity_level,
                       COALESCE(NULLIF(u.nickname,''), u.username) AS owner_name,
                       COALESCE(NULLIF(r.nickname,''), r.username) AS reviewer_name
                FROM document_governance g
                JOIN document d ON d.id=g.document_id
                LEFT JOIN knowledge_base k ON k.id=COALESCE(d.knowledge_base_id, g.knowledge_base_id)
                LEFT JOIN kb_folder f ON f.id=d.folder_id
                LEFT JOIN `user` u ON u.id=g.owner_user_id
                LEFT JOIN `user` r ON r.id=g.reviewed_by
                WHERE g.document_id=?
                """, (rs, n) -> mapRow(rs), documentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getString("id"));
        row.put("documentId", rs.getString("document_id"));
        row.put("knowledgeBaseId", rs.getString("document_kb_id") != null ? rs.getString("document_kb_id") : rs.getString("knowledge_base_id"));
        row.put("docNo", rs.getString("doc_no"));
        row.put("docVersion", rs.getString("doc_version"));
        row.put("status", rs.getString("status"));
        row.put("ownerUserId", rs.getObject("owner_user_id"));
        row.put("ownerName", rs.getString("owner_name"));
        row.put("effectiveFrom", rs.getDate("effective_from"));
        row.put("effectiveTo", rs.getDate("effective_to"));
        row.put("effective_from", rs.getDate("effective_from"));
        row.put("effective_to", rs.getDate("effective_to"));
        row.put("reviewedBy", rs.getObject("reviewed_by"));
        row.put("reviewerName", rs.getString("reviewer_name"));
        row.put("reviewedAt", rs.getTimestamp("reviewed_at"));
        row.put("publishedAt", rs.getTimestamp("published_at"));
        row.put("rejectReason", rs.getString("reject_reason"));
        row.put("deactivateReason", rs.getString("deactivate_reason"));
        row.put("createdAt", rs.getTimestamp("created_at"));
        row.put("updatedAt", rs.getTimestamp("updated_at"));
        row.put("title", rs.getString("title"));
        row.put("folderId", rs.getString("folder_id"));
        row.put("folderName", rs.getString("folder_name"));
        row.put("kbName", rs.getString("kb_name"));
        row.put("reviewRequired", rs.getBoolean("review_required"));
        row.put("sensitivityLevel", rs.getString("sensitivity_level"));
        row.put("documentStatus", rs.getString("document_status"));
        row.put("ownerUserId", rs.getObject("owner_user_id"));
        applyRetrievable(row);
        return row;
    }

    public List<Map<String, Object>> ledger(Long userId, boolean admin, String kbId,
                                            String status, Integer expiringDays) {
        try {
            Integer missing = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM document d
                    LEFT JOIN document_governance g ON g.document_id=d.id
                    WHERE d.status='active' AND g.document_id IS NULL
                    """, Integer.class);
            if (missing != null && missing > 0) {
                backfillMissingDocuments();
            }
        } catch (Exception ignored) { }

        Set<String> allowed = new HashSet<>();
        if (!admin) {
            for (Document document : documentMapper.selectAccessibleByUserId(userId)) allowed.add(document.getId());
            if (allowed.isEmpty()) return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT g.*, d.title, d.knowledge_base_id AS document_kb_id, d.status AS document_status,
                       d.folder_id AS folder_id, f.name AS folder_name,
                       k.name AS kb_name, k.review_required, k.sensitivity_level,
                       COALESCE(NULLIF(u.nickname,''), u.username) AS owner_name,
                       COALESCE(NULLIF(r.nickname,''), r.username) AS reviewer_name
                FROM document_governance g
                JOIN document d ON d.id=g.document_id
                LEFT JOIN knowledge_base k ON k.id=COALESCE(d.knowledge_base_id, g.knowledge_base_id)
                LEFT JOIN kb_folder f ON f.id=d.folder_id
                LEFT JOIN `user` u ON u.id=g.owner_user_id
                LEFT JOIN `user` r ON r.id=g.reviewed_by
                WHERE d.status='active'
                """);
        List<Object> args = new ArrayList<>();
        if (kbId != null && !kbId.isBlank()) { sql.append(" AND COALESCE(d.knowledge_base_id, g.knowledge_base_id)=?"); args.add(kbId); }
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) { sql.append(" AND g.status=?"); args.add(status); }
        if (expiringDays != null && expiringDays > 0) {
            sql.append(" AND g.status='published' AND g.effective_to IS NOT NULL AND g.effective_to BETWEEN CURDATE() AND DATE_ADD(CURDATE(), INTERVAL ? DAY)");
            args.add(expiringDays);
        }
        sql.append(" ORDER BY g.updated_at DESC");
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, n) -> mapRow(rs), args.toArray());
        if (admin) return rows;
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (allowed.contains(String.valueOf(row.get("documentId")))) filtered.add(row);
        }
        return filtered;
    }

    @Transactional
    public Map<String, Object> updateMetadata(String documentId, Map<String, Object> body, Long userId, boolean admin) {
        Map<String, Object> row = requireRecord(documentId);
        assertManager(documentId, row, userId, admin);
        if (body.containsKey("docNo")) {
            String value = String.valueOf(body.get("docNo") == null ? "" : body.get("docNo")).trim();
            if (value.isEmpty() || value.length() > 100) throw new BusinessException("文号不能为空且不能超过100个字符");
            jdbc.update("UPDATE document_governance SET doc_no=? WHERE document_id=?", value, documentId);
        }
        if (body.containsKey("docVersion")) {
            String value = String.valueOf(body.get("docVersion") == null ? "" : body.get("docVersion")).trim();
            if (value.isEmpty() || value.length() > 32) throw new BusinessException("版本不能为空且不能超过32个字符");
            jdbc.update("UPDATE document_governance SET doc_version=? WHERE document_id=?", value, documentId);
        }
        LocalDate from = parseDate(body.containsKey("effectiveFrom") ? body.get("effectiveFrom") : row.get("effectiveFrom"));
        LocalDate to = parseDate(body.containsKey("effectiveTo") ? body.get("effectiveTo") : row.get("effectiveTo"));
        if (from != null && to != null && to.isBefore(from)) throw new BusinessException("失效日期不能早于生效日期");
        if (body.containsKey("effectiveFrom")) jdbc.update("UPDATE document_governance SET effective_from=? WHERE document_id=?", from == null ? null : Date.valueOf(from), documentId);
        if (body.containsKey("effectiveTo")) jdbc.update("UPDATE document_governance SET effective_to=? WHERE document_id=?", to == null ? null : Date.valueOf(to), documentId);
        if (body.containsKey("ownerUserId")) {
            Object value = body.get("ownerUserId");
            Long owner = value == null || String.valueOf(value).isBlank() ? null : Long.valueOf(String.valueOf(value));
            jdbc.update("UPDATE document_governance SET owner_user_id=? WHERE document_id=?", owner, documentId);
        }
        jdbc.update("UPDATE document_governance SET updated_at=NOW() WHERE document_id=?", documentId);
        return requireRecord(documentId);
    }

    /**
     * 将历史存量/未登记治理记录的 active 文档自动补录到 document_governance 台账。
     */
    @Transactional
    public int backfillMissingDocuments() {
        List<String> missingIds = jdbc.query("""
                SELECT d.id FROM document d
                LEFT JOIN document_governance g ON g.document_id=d.id
                WHERE d.status='active' AND g.document_id IS NULL
                """, (rs, n) -> rs.getString("id"));
        int count = 0;
        for (String docId : missingIds) {
            if (initializeDocument(docId) != null) count++;
        }
        return count;
    }

    /**
     * 批量流转文档治理状态（如批量提交审核、批量通过发布、批量驳回、批量停用/归档）。
     */
    public Map<String, Object> batchTransition(List<String> documentIds, String action, Map<String, Object> body,
                                               Long userId, boolean admin) {
        if (documentIds == null || documentIds.isEmpty()) throw new BusinessException("请至少选择一份文档");
        Map<String, Object> effectiveBody = new LinkedHashMap<>(body == null ? Map.of() : body);
        if ("approve".equals(action) && text(effectiveBody.get("effectiveFrom")) == null) {
            effectiveBody.put("effectiveFrom", LocalDate.now().toString());
        }
        List<String> succeeded = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();
        for (String docId : documentIds) {
            try {
                transition(docId, action, effectiveBody, userId, admin);
                succeeded.add(docId);
            } catch (Exception e) {
                failed.add(Map.of("documentId", docId, "error", e.getMessage() == null ? "操作失败" : e.getMessage()));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("succeeded", succeeded);
        out.put("failed", failed);
        out.put("succeededCount", succeeded.size());
        out.put("failedCount", failed.size());
        return out;
    }

    /**
     * 批量指派责任人（支持按勾选文档列表，或按知识库 + 可选文件夹一键批量指派）。
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> batchAssignOwner(Map<String, Object> body, Long userId, boolean admin) {
        if (body == null) throw new BusinessException("请求参数不能为空");
        Long ownerUserId = body.get("ownerUserId") == null || String.valueOf(body.get("ownerUserId")).isBlank()
                ? null : Long.valueOf(String.valueOf(body.get("ownerUserId")).trim());

        List<String> targetDocIds = new ArrayList<>();
        if (body.get("documentIds") instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) targetDocIds.add(String.valueOf(item).trim());
            }
        } else if (body.get("knowledgeBaseId") != null && !String.valueOf(body.get("knowledgeBaseId")).isBlank()) {
            String kbId = String.valueOf(body.get("knowledgeBaseId")).trim();
            String folderId = body.get("folderId") == null ? "" : String.valueOf(body.get("folderId")).trim();
            Map<String, Object> kb = knowledgeBases.getAccessible(kbId, userId, admin);
            if (!admin && !Boolean.TRUE.equals(kb.get("canManage"))) {
                throw new BusinessException("只有该知识库的负责人/管理人或系统管理员可按目录批量指派责任人");
            }
            backfillMissingDocuments();
            if ("__ROOT__".equals(folderId)) {
                targetDocIds.addAll(jdbc.query(
                        "SELECT id FROM document WHERE status='active' AND knowledge_base_id=? AND (folder_id IS NULL OR folder_id='')",
                        (rs, n) -> rs.getString("id"), kbId));
            } else if (!folderId.isEmpty()) {
                targetDocIds.addAll(jdbc.query(
                        "SELECT id FROM document WHERE status='active' AND knowledge_base_id=? AND folder_id=?",
                        (rs, n) -> rs.getString("id"), kbId, folderId));
            } else {
                targetDocIds.addAll(jdbc.query(
                        "SELECT id FROM document WHERE status='active' AND knowledge_base_id=?",
                        (rs, n) -> rs.getString("id"), kbId));
            }
        }

        if (targetDocIds.isEmpty()) {
            return Map.of("updatedCount", 0, "documentIds", List.of());
        }
        int updated = 0;
        for (String docId : targetDocIds) {
            Map<String, Object> rec = findRecord(docId);
            if (rec == null) rec = initializeDocument(docId);
            if (rec == null) continue;
            assertManager(docId, rec, userId, admin);
            updated += jdbc.update(
                    "UPDATE document_governance SET owner_user_id=?, updated_at=NOW() WHERE document_id=?",
                    ownerUserId, docId);
        }
        return Map.of("updatedCount", updated, "documentIds", targetDocIds);
    }

    @Transactional
    public Map<String, Object> transition(String documentId, String action, Map<String, Object> body,
                                          Long userId, boolean admin) {
        Map<String, Object> row = requireRecord(documentId);
        if ("approve".equals(action) || "reject".equals(action)
                || "expire".equals(action) || "deactivate".equals(action) || "archive".equals(action)) {
            assertReviewer(row, userId, admin);
        } else {
            assertManager(documentId, row, userId, admin);
        }
        String from = String.valueOf(row.get("status"));
        String to = NEXT.get(from + "|" + action);
        if (to == null) throw new BusinessException("当前状态不允许执行该操作");
        String reason = text(body.get("reason"));
        LocalDate effectiveFrom = parseDate(body.containsKey("effectiveFrom") ? body.get("effectiveFrom") : row.get("effectiveFrom"));
        LocalDate effectiveTo = parseDate(body.containsKey("effectiveTo") ? body.get("effectiveTo") : row.get("effectiveTo"));
        if (effectiveFrom != null && effectiveTo != null && effectiveTo.isBefore(effectiveFrom)) {
            throw new BusinessException("失效日期不能早于生效日期");
        }
        LocalDateTime now = LocalDateTime.now();
        if ("submit_review".equals(action)) {
            if (text(row.get("docNo")) == null || text(row.get("docVersion")) == null) {
                throw new BusinessException("提交审核前必须填写文号和版本");
            }
            if ("reviewRequired".equals(action)) throw new BusinessException("参数无效");
            jdbc.update("UPDATE document_governance SET status=?, updated_at=? WHERE document_id=?", to, now, documentId);
        } else if ("approve".equals(action)) {
            if (effectiveFrom == null) throw new BusinessException("审核通过必须填写生效日期");
            jdbc.update("""
                    UPDATE document_governance SET status=?, reviewed_by=?, reviewed_at=?, published_at=?,
                      effective_from=?, effective_to=?, reject_reason=NULL, deactivate_reason=NULL, updated_at=?
                    WHERE document_id=?
                    """, to, userId, now, now, Date.valueOf(effectiveFrom),
                    effectiveTo == null ? null : Date.valueOf(effectiveTo), now, documentId);
            supersedeOtherPublished(documentId, String.valueOf(row.get("knowledgeBaseId")),
                    String.valueOf(row.get("docNo")), now);
        } else if ("reject".equals(action)) {
            if (reason == null) throw new BusinessException("驳回必须填写原因");
            jdbc.update("UPDATE document_governance SET status=?, reject_reason=?, updated_at=? WHERE document_id=?",
                    to, reason, now, documentId);
        } else if ("expire".equals(action) || "deactivate".equals(action)) {
            if (reason == null) throw new BusinessException("停用或失效必须填写原因");
            jdbc.update("UPDATE document_governance SET status=?, deactivate_reason=?, updated_at=? WHERE document_id=?",
                    to, reason, now, documentId);
        } else if ("archive".equals(action)) {
            Date expiry = (Date) row.get("effectiveTo");
            if (expiry != null && expiry.toLocalDate().plusDays(90).isAfter(LocalDate.now())) {
                throw new BusinessException("有效期满90天后才能归档");
            }
            jdbc.update("UPDATE document_governance SET status=?, updated_at=? WHERE document_id=?", to, now, documentId);
        } else {
            jdbc.update("UPDATE document_governance SET status=?, updated_at=? WHERE document_id=?", to, now, documentId);
        }
        return requireRecord(documentId);
    }

    /**
     * In-review documents and published documents inside review-required KBs
     * cannot have their body replaced directly. Drafts and non-review KBs remain
     * directly editable so version history, diff, and rollback work smoothly.
     */
    public boolean isContentLocked(String documentId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT g.status, COALESCE(k.review_required, 0) AS review_required
                FROM document_governance g
                LEFT JOIN knowledge_base k ON k.id = g.knowledge_base_id
                WHERE g.document_id = ?
                """, documentId);
        if (rows.isEmpty()) return false;
        String status = String.valueOf(rows.get(0).get("status"));
        if ("in_review".equals(status)) return true;
        boolean reviewRequired = rows.get(0).get("review_required") instanceof Number n
                ? n.intValue() != 0
                : Boolean.TRUE.equals(rows.get(0).get("review_required"));
        return reviewRequired && !"draft".equals(status);
    }

    public boolean isInReview(String documentId) {
        List<String> values = jdbc.query("SELECT status FROM document_governance WHERE document_id=?", (rs, n) -> rs.getString(1), documentId);
        return !values.isEmpty() && "in_review".equals(values.get(0));
    }

    public List<String> filterRetrievableIds(List<String> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) return List.of();
        Map<String, Map<String, Object>> rows = new HashMap<>();
        int batchSize = 500;
        for (int start = 0; start < documentIds.size(); start += batchSize) {
            List<String> batch = documentIds.subList(start, Math.min(documentIds.size(), start + batchSize));
            String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
            String sql = "SELECT document_id, status, effective_from, effective_to FROM document_governance WHERE document_id IN (" + placeholders + ")";
            for (Map<String, Object> row : jdbc.queryForList(sql, batch.toArray())) {
                rows.put(String.valueOf(row.get("document_id")), row);
            }
        }
        LocalDate today = LocalDate.now();
        List<String> out = new ArrayList<>();
        for (String id : documentIds) {
            Map<String, Object> row = rows.get(id);
            if (row == null) { out.add(id); continue; }
            if (isRetrievable(row, today)) out.add(id);
        }
        return out;
    }

    public void enrichDocument(DocumentVO vo) {
        if (vo == null) return;
        Map<String, Object> row = findRecord(vo.getId());
        if (row != null) {
            vo.setKnowledgeBaseId(String.valueOf(row.get("knowledgeBaseId")));
            vo.setLifecycleStatus(String.valueOf(row.get("status")));
            vo.setRetrievable(isRetrievable(row, LocalDate.now()));
            vo.setReviewRequired(Boolean.TRUE.equals(row.get("reviewRequired")));
            vo.setSensitivityLevel(String.valueOf(row.get("sensitivityLevel")));
        } else if (vo.getKnowledgeBaseId() != null) {
            vo.setLifecycleStatus("published");
            vo.setRetrievable(true);
            vo.setSensitivityLevel(knowledgeBases.sensitivityOf(vo.getKnowledgeBaseId()));
        }
    }

    private boolean isRetrievable(Map<String, Object> row, LocalDate today) {
        if (!"published".equals(String.valueOf(row.get("status")))) return false;
        LocalDate from = toLocalDate(row.get("effective_from"));
        LocalDate to = toLocalDate(row.get("effective_to"));
        return (from == null || !today.isBefore(from)) && (to == null || !today.isAfter(to));
    }

    private void applyRetrievable(Map<String, Object> row) {
        boolean retrievable = isRetrievable(row, LocalDate.now());
        row.put("retrievable", retrievable);
        row.put("retrievalStatusLabel", retrievable ? "正常参与检索" : "已退出检索");
    }

    private LocalDate toLocalDate(Object value) {
        if (value == null) return null;
        if (value instanceof Date d) return d.toLocalDate();
        if (value instanceof java.util.Date d) return new Date(d.getTime()).toLocalDate();
        if (value instanceof LocalDate d) return d;
        try { return LocalDate.parse(String.valueOf(value).substring(0, 10)); } catch (Exception e) { return null; }
    }

    private LocalDate parseDate(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) return null;
        try { return LocalDate.parse(text.length() > 10 ? text.substring(0, 10) : text); }
        catch (Exception e) { throw new BusinessException("日期格式必须为 YYYY-MM-DD"); }
    }

    private Map<String, Object> requireRecord(String documentId) {
        Map<String, Object> row = findRecord(documentId);
        if (row == null) throw new BusinessException("文档治理记录不存在");
        return row;
    }

    private void assertReviewer(Map<String, Object> row, Long userId, boolean admin) {
        if (admin) return;
        String kbId = String.valueOf(row.get("knowledgeBaseId"));
        if (knowledgeBases.canReview(kbId, userId, false)) return;
        throw new BusinessException("只有该知识库指定的审核人、负责人（Owner）或系统管理员可以执行审核与状态变更");
    }

    private void assertManager(String documentId, Map<String, Object> row, Long userId, boolean admin) {
        if (admin) return;
        Document document = documentMapper.selectById(documentId);
        if (document != null && userId.equals(document.getUserId())) return;
        String kbId = String.valueOf(row.get("knowledgeBaseId"));
        Map<String, Object> kb = knowledgeBases.getAny(kbId);
        if (kb != null && (String.valueOf(userId).equals(String.valueOf(kb.get("ownerUserId")))
                || knowledgeBases.canReview(kbId, userId, false)
                || knowledgeBases.canManage(kb, userId, false, null))) {
            return;
        }
        throw new BusinessException("只有文档创建者、知识库负责人、管理员或审核人可以操作治理状态");
    }

    private void supersedeOtherPublished(String documentId, String kbId, String docNo, LocalDateTime now) {
        jdbc.update("""
                UPDATE document_governance SET status='superseded', updated_at=?
                WHERE document_id<>? AND doc_no=? AND status='published'
                """, now, documentId, docNo);
    }

    private String nextVersion(String old) {
        if (old == null || old.isBlank()) return "A/1";
        int slash = old.lastIndexOf('/');
        if (slash >= 0) {
            try { return old.substring(0, slash + 1) + (Integer.parseInt(old.substring(slash + 1)) + 1); }
            catch (Exception ignored) { }
        }
        return old + "-2";
    }

    private String text(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
