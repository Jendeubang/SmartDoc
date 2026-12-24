package com.javaee.documentservice.controller;

import com.javaee.common.model.Result;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.DocumentGovernanceService;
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
        return Result.success(row);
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
