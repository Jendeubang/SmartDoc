package com.javaee.documentservice.controller;

import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.DocumentGovernanceService;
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
    private final RequestUserContext users;
    private final AuditService audit;

    public KnowledgeBaseController(KnowledgeBaseService service, DocumentMapper documentMapper,
                                   DocumentGovernanceService governance, RequestUserContext users,
                                   AuditService audit) {
        this.service = service;
        this.documentMapper = documentMapper;
        this.governance = governance;
        this.users = users;
        this.audit = audit;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        return Result.success(service.listAccessible(users.getRequiredUserId(), users.isAdmin()));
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

    @GetMapping("/{id}/documents")
    @Operation(summary = "获取知识库内的可访问文档及治理状态")
    public Result<List<Map<String, Object>>> documents(@PathVariable String id) {
        service.getAccessible(id, users.getRequiredUserId(), users.isAdmin());
        List<Document> documents = users.isAdmin()
                ? documentMapper.selectByStatus("active")
                : documentMapper.selectAccessibleByUserId(users.getRequiredUserId());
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
