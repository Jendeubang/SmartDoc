package com.javaee.documentservice.controller;

import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.DocumentGovernanceService;
import com.javaee.documentservice.service.KbFolderService;
import com.javaee.documentservice.service.KnowledgeBaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/knowledge-bases")
@Tag(name = "知识库管理", description = "知识库元数据、归属文档、密级和审核开关")
public class KnowledgeBaseController {
    private final KnowledgeBaseService service;
    private final DocumentMapper documentMapper;
    private final DocumentGovernanceService governance;
    private final KbFolderService folderService;
    private final RequestUserContext users;
    private final AuditService audit;

    public KnowledgeBaseController(KnowledgeBaseService service, DocumentMapper documentMapper,
                                   DocumentGovernanceService governance, KbFolderService folderService,
                                   RequestUserContext users, AuditService audit) {
        this.service = service;
        this.documentMapper = documentMapper;
        this.governance = governance;
        this.folderService = folderService;
        this.users = users;
        this.audit = audit;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) String spaceId) {
        return Result.success(service.listAccessible(users.getRequiredUserId(), users.isAdmin(), spaceId));
    }

    @GetMapping("/{id}")
    public Result<Map<String, Object>> get(@PathVariable String id) {
        return Result.success(service.getAccessible(id, users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        Map<String, Object> kb = service.create(body, users.getRequiredUserId());
        audit.log("KB_CREATE", "knowledge_base", String.valueOf(kb.get("id")),
                Map.of("name", kb.get("name"), "sensitivityLevel", kb.get("sensitivityLevel")));
        return Result.success(kb);
    }

    @PutMapping("/{id}")
    public Result<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> before = service.getAccessible(id, users.getRequiredUserId(), users.isAdmin());
        Map<String, Object> kb = service.update(id, body, users.getRequiredUserId(), users.isAdmin());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", kb.get("name"));
        detail.put("visibility", kb.get("visibility"));
        detail.put("sensitivityLevel", kb.get("sensitivityLevel"));
        detail.put("reviewRequired", kb.get("reviewRequired"));
        if (!String.valueOf(before.get("sensitivityLevel")).equals(String.valueOf(kb.get("sensitivityLevel")))) {
            detail.put("sensitivityChangedFrom", before.get("sensitivityLevel"));
            audit.log("KB_SENSITIVITY_CHANGE", "knowledge_base", id, detail);
        } else {
            audit.log("KB_UPDATE", "knowledge_base", id, detail);
        }
        return Result.success(kb);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        service.delete(id, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_DELETE", "knowledge_base", id, null);
        return Result.success();
    }

    @PostMapping("/{id}/reindex-complete")
    public Result<Void> markReindexed(@PathVariable String id) {
        service.markReindexed(id, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_REINDEX_COMPLETE", "knowledge_base", id, null);
        return Result.success();
    }

    @GetMapping("/{id}/permissions")
    @Operation(summary = "查看知识库部门/个人白名单授权")
    public Result<List<Map<String, Object>>> permissions(@PathVariable String id) {
        return Result.success(service.listPermissions(id, users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping("/{id}/permissions")
    @Operation(summary = "新增或更新知识库部门/个人白名单授权")
    public Result<Map<String, Object>> grantPermission(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> granted = service.grantPermission(id, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_PERMISSION_GRANT", "knowledge_base", id, granted);
        return Result.success(granted);
    }

    @DeleteMapping("/{id}/permissions/{permissionId}")
    @Operation(summary = "移除知识库授权")
    public Result<Void> revokePermission(@PathVariable String id, @PathVariable String permissionId) {
        service.revokePermission(id, permissionId, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_PERMISSION_REVOKE", "knowledge_base", id, Map.of("permissionId", permissionId));
        return Result.success();
    }

    @PutMapping("/{id}/permissions/batch")
    @Operation(summary = "批量保存知识库可见范围与企微部门/成员授权")
    public Result<Map<String, Object>> savePermissionsBatch(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> updated = service.savePermissionsBatch(id, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_PERMISSION_BATCH", "knowledge_base", id,
                Map.of("visibility", updated.get("visibility"), "summary", updated.get("permissionSummary")));
        return Result.success(updated);
    }

    @PutMapping("/{id}/roles")
    @Operation(summary = "配置知识库负责人(Owner)及管理/审核/更新/删除职责成员")
    public Result<Map<String, Object>> updateRoles(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> updated = service.updateRoles(id, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_ROLES_UPDATE", "knowledge_base", id, Map.of(
                "ownerUserId", updated.getOrDefault("ownerUserId", ""),
                "ownerName", updated.getOrDefault("ownerName", ""),
                "managerCount", updated.get("managerUserIds") instanceof List<?> l ? l.size() : 0,
                "reviewerCount", updated.get("reviewerUserIds") instanceof List<?> l ? l.size() : 0,
                "editorCount", updated.get("editorUserIds") instanceof List<?> l ? l.size() : 0,
                "deleterCount", updated.get("deleterUserIds") instanceof List<?> l ? l.size() : 0
        ));
        return Result.success(updated);
    }

    @GetMapping("/{id}/documents")
    @Operation(summary = "获取知识库内的可访问文档及治理状态")
    public Result<List<Map<String, Object>>> documents(@PathVariable String id) {
        Long userId = users.getRequiredUserId();
        boolean admin = users.isAdmin();
        service.getAccessible(id, userId, admin);
        List<Document> rawDocs = admin
                ? documentMapper.selectByStatus("active")
                : documentMapper.selectAccessibleByUserId(userId);
        List<Document> documents = folderService.filterAccessibleDocuments(rawDocs, userId, admin);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Document document : documents) {
            if (!id.equals(document.getKnowledgeBaseId())) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", document.getId());
            item.put("title", document.getTitle());
            item.put("summary", document.getSummary());
            item.put("status", document.getStatus());
            item.put("parseStatus", document.getParseStatus());
            item.put("version", document.getVersion());
            item.put("userId", document.getUserId());
            item.put("createTime", document.getCreateTime());
            item.put("updateTime", document.getUpdateTime());
            item.put("knowledgeBaseId", document.getKnowledgeBaseId());
            item.put("folderId", document.getFolderId());
            item.put("sourceUrl", document.getSourceUrl());
            Map<String, Object> gov = governance.findRecord(document.getId());
            if (gov != null) {
                item.put("lifecycleStatus", gov.get("status"));
                item.put("retrievable", gov.get("retrievable"));
                item.put("docNo", gov.get("docNo"));
                item.put("docVersion", gov.get("docVersion"));
                item.put("effectiveFrom", gov.get("effectiveFrom"));
                item.put("effectiveTo", gov.get("effectiveTo"));
                item.put("ownerUserId", gov.get("ownerUserId"));
                item.put("ownerName", gov.get("ownerName"));
                item.put("reviewRequired", gov.get("reviewRequired"));
            } else {
                item.put("lifecycleStatus", "published");
                item.put("retrievable", true);
            }
            out.add(item);
        }
        return Result.success(out);
    }
}
