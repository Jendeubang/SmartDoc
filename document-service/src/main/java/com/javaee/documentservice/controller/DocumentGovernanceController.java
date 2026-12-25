package com.javaee.documentservice.controller;

import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.DocumentGovernanceService;
import com.javaee.documentservice.service.FolderApprovalService;
import com.javaee.documentservice.service.GovernanceWeComNotifier;
import com.javaee.documentservice.service.PageAclService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/governance")
public class DocumentGovernanceController {
    private final DocumentGovernanceService governance;
    private final RequestUserContext users;
    private final AuditService audit;
    private final JdbcTemplate jdbc;

    @Autowired
    private PageAclService pageAclService;

    @Autowired
    private FolderApprovalService folderApprovalService;

    @Autowired(required = false)
    private GovernanceWeComNotifier weComNotifier;

    public DocumentGovernanceController(DocumentGovernanceService governance, RequestUserContext users,
                                        AuditService audit, JdbcTemplate jdbc) {
        this.governance = governance;
        this.users = users;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    @GetMapping("/ledger")
    public Result<List<Map<String, Object>>> ledger(@RequestParam(required = false) String kbId,
                                                    @RequestParam(required = false) String status,
                                                    @RequestParam(required = false) Integer expiringDays) {
        return Result.success(governance.ledger(users.getRequiredUserId(), users.isAdmin(), kbId, status, expiringDays));
    }

    @GetMapping("/documents/{documentId}")
    public Result<Map<String, Object>> get(@PathVariable String documentId) {
        Map<String, Object> row = governance.findRecord(documentId);
        if (row == null) throw new com.javaee.common.exception.BusinessException("文档治理记录不存在");
        return Result.success(row);
    }

    @PutMapping("/documents/{documentId}")
    public Result<Map<String, Object>> update(@PathVariable String documentId, @RequestBody Map<String, Object> body) {
        Map<String, Object> before = governance.findRecord(documentId);
        Map<String, Object> row = governance.updateMetadata(documentId, body, users.getRequiredUserId(), users.isAdmin());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("beforeDocNo", before == null ? null : before.get("docNo"));
        detail.put("afterDocNo", row.get("docNo"));
        detail.put("beforeDocVersion", before == null ? null : before.get("docVersion"));
        detail.put("afterDocVersion", row.get("docVersion"));
        detail.put("effectiveFrom", row.get("effectiveFrom"));
        detail.put("effectiveTo", row.get("effectiveTo"));
        audit.log("GOVERNANCE_METADATA_UPDATE", "document", documentId, detail);
        return Result.success(row);
    }

    @PostMapping("/documents/{documentId}/transition")
    public Result<Map<String, Object>> transition(@PathVariable String documentId,
                                                  @RequestBody Map<String, Object> body) {
        String action = String.valueOf(body.getOrDefault("action", body.getOrDefault("event", ""))).trim();
        Map<String, Object> before = governance.findRecord(documentId);
        Map<String, Object> row = governance.transition(documentId, action, body,
                users.getRequiredUserId(), users.isAdmin());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("fromStatus", before == null ? null : before.get("status"));
        detail.put("toStatus", row.get("status"));
        detail.put("docNo", row.get("docNo"));
        detail.put("reason", body.get("reason"));
        audit.log("GOVERNANCE_" + action.toUpperCase(), "document", documentId, detail);
        if (weComNotifier != null) {
            weComNotifier.notifyAsync(action, row, body.get("reason"));
        }
        return Result.success(row);
    }

    @PostMapping("/ledger/backfill")
    public Result<Map<String, Object>> backfillLedger() {
        int count = governance.backfillMissingDocuments();
        audit.log("GOVERNANCE_BACKFILL", "document_governance", "all", Map.of("backfilled", count));
        return Result.success(Map.of("backfilled", count));
    }

    @PostMapping("/documents/batch-transition")
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> batchTransition(@RequestBody Map<String, Object> body) {
        String action = String.valueOf(body.getOrDefault("action", "")).trim();
        List<String> docIds = body.get("documentIds") instanceof List<?> l
                ? l.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList()
                : List.of();
        Map<String, Object> res = governance.batchTransition(docIds, action, body,
                users.getRequiredUserId(), users.isAdmin());
        audit.log("GOVERNANCE_BATCH_" + action.toUpperCase(), "document", "batch",
                Map.of("count", docIds.size(), "succeeded", res.get("succeededCount"), "failed", res.get("failedCount")));
        return Result.success(res);
    }

    @PostMapping("/documents/batch-owner")
    public Result<Map<String, Object>> batchOwner(@RequestBody Map<String, Object> body) {
        Map<String, Object> res = governance.batchAssignOwner(body, users.getRequiredUserId(), users.isAdmin());
        audit.log("GOVERNANCE_BATCH_OWNER", "document_governance", "batch", res);
        return Result.success(res);
    }

    @GetMapping("/folder-approvals")
    public Result<List<Map<String, Object>>> folderApprovals(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String kbId) {
        return Result.success(folderApprovalService.listRequests(users.getRequiredUserId(), users.isAdmin(), status, kbId));
    }

    @PostMapping("/folder-approvals/batch-decide")
    public Result<Map<String, Object>> batchDecideFolderApprovals(@RequestBody Map<String, Object> body) {
        List<String> ids = body.get("ids") instanceof List<?> l
                ? l.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList()
                : List.of();
        String decision = String.valueOf(body.getOrDefault("decision", "")).trim();
        String reason = body.get("reason") == null ? null : String.valueOf(body.get("reason"));
        Map<String, Object> res = folderApprovalService.batchDecide(ids, decision, reason,
                users.getRequiredUserId(), users.isAdmin());
        audit.log("FOLDER_APPROVAL_" + decision.toUpperCase(), "kb_folder_approval", "batch", res);
        return Result.success(res);
    }

    @GetMapping("/page-acl/my")
    public Result<Map<String, Object>> myPageAcl() {
        return Result.success(pageAclService.getMyAccess(users.getRequiredUserId(), users.isAdmin()));
    }

    @GetMapping("/page-acl/policy")
    public Result<Map<String, Object>> getPageAclPolicy() {
        if (!users.isAdmin()) throw new BusinessException("仅系统管理员可查看与配置页面权限");
        return Result.success(pageAclService.getPolicy());
    }

    @PutMapping("/page-acl/policy")
    public Result<Map<String, Object>> savePageAclPolicy(@RequestBody Map<String, Object> body) {
        if (!users.isAdmin()) throw new BusinessException("仅系统管理员可配置页面权限");
        Map<String, Object> saved = pageAclService.savePolicy(body, users.getRequiredUserId());
        audit.log("PAGE_ACL_UPDATE", "page_acl", "default", Map.of("globalDisabled", saved.get("globalDisabled")));
        return Result.success(saved);
    }

    @GetMapping("/users")
    public Result<List<Map<String, Object>>> users() {
        return Result.success(jdbc.query(
                "SELECT id AS id, username AS username, nickname AS nickname FROM `user` WHERE status=1 ORDER BY id",
                (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getObject("id"));
                    row.put("username", rs.getString("username"));
                    row.put("nickname", rs.getString("nickname"));
                    return row;
                }));
    }
}
