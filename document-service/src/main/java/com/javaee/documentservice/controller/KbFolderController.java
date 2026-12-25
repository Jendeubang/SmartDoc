package com.javaee.documentservice.controller;

import com.javaee.common.model.Result;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.KbFolderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/knowledge-bases/{kbId}")
@Tag(name = "知识库文件夹与分级权限", description = "管理知识库内多级文件夹与企微部门/成员独立权限")
public class KbFolderController {
    private final KbFolderService folderService;
    private final RequestUserContext users;
    private final AuditService audit;

    public KbFolderController(KbFolderService folderService, RequestUserContext users, AuditService audit) {
        this.folderService = folderService;
        this.users = users;
        this.audit = audit;
    }

    @GetMapping("/folders")
    @Operation(summary = "列出知识库内当前用户可见的文件夹")
    public Result<List<Map<String, Object>>> list(@PathVariable String kbId) {
        return Result.success(folderService.listFolders(kbId, users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping("/folders")
    @Operation(summary = "新建知识库文件夹")
    public Result<Map<String, Object>> create(@PathVariable String kbId, @RequestBody Map<String, Object> body) {
        Map<String, Object> created = folderService.createFolder(kbId, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_FOLDER_CREATE", "kb_folder", String.valueOf(created.get("id")),
                Map.of("knowledgeBaseId", kbId, "name", created.get("name"), "permissionMode", created.get("permissionMode")));
        return Result.success(created);
    }

    @PutMapping("/folders/{folderId}")
    @Operation(summary = "修改文件夹名称、上级或权限模式")
    public Result<Map<String, Object>> update(@PathVariable String kbId, @PathVariable String folderId,
                                              @RequestBody Map<String, Object> body) {
        Map<String, Object> updated = folderService.updateFolder(kbId, folderId, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_FOLDER_UPDATE", "kb_folder", folderId,
                Map.of("knowledgeBaseId", kbId, "name", updated.get("name"), "permissionMode", updated.get("permissionMode")));
        return Result.success(updated);
    }

    @DeleteMapping("/folders/{folderId}")
    @Operation(summary = "删除文件夹（内部文档自动保留并移至父级/根目录）")
    public Result<Void> delete(@PathVariable String kbId, @PathVariable String folderId) {
        folderService.deleteFolder(kbId, folderId, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_FOLDER_DELETE", "kb_folder", folderId, Map.of("knowledgeBaseId", kbId));
        return Result.success();
    }

    @GetMapping("/folders/{folderId}/permissions")
    @Operation(summary = "查看文件夹独立授权列表")
    public Result<List<Map<String, Object>>> permissions(@PathVariable String kbId, @PathVariable String folderId) {
        return Result.success(folderService.listFolderPermissions(kbId, folderId, users.getRequiredUserId(), users.isAdmin()));
    }

    @PutMapping("/folders/{folderId}/permissions/batch")
    @Operation(summary = "批量保存文件夹权限模式与企微部门/成员授权")
    public Result<Map<String, Object>> savePermissionsBatch(@PathVariable String kbId,
                                                            @PathVariable String folderId,
                                                            @RequestBody Map<String, Object> body) {
        Map<String, Object> updated = folderService.saveFolderPermissionsBatch(kbId, folderId, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("KB_FOLDER_PERMISSION_UPDATE", "kb_folder", folderId,
                Map.of("knowledgeBaseId", kbId, "permissionMode", updated.get("permissionMode"), "summary", updated.get("permissionSummary")));
        return Result.success(updated);
    }

    @PostMapping("/folders/ensure")
    @Operation(summary = "确保同名文件夹存在（存在则复用，不存在则按继承权限创建）")
    public Result<Map<String, Object>> ensure(@PathVariable String kbId, @RequestBody Map<String, Object> body) {
        String name = body == null || body.get("name") == null ? "" : String.valueOf(body.get("name"));
        String parentId = body == null || body.get("parentId") == null ? null : String.valueOf(body.get("parentId"));
        return Result.success(folderService.ensureFolder(kbId, name, parentId, users.getRequiredUserId(), users.isAdmin()));
    }

    @PutMapping("/documents/{docId}/folder")
    @Operation(summary = "将文档移动到指定文件夹（传空则移回根目录）")
    public Result<Void> moveDocument(@PathVariable String kbId, @PathVariable String docId,
                                     @RequestBody(required = false) Map<String, Object> body) {
        String folderId = body == null || body.get("folderId") == null ? null : String.valueOf(body.get("folderId"));
        folderService.moveDocumentToFolder(kbId, docId, folderId, users.getRequiredUserId(), users.isAdmin());
        audit.log("DOCUMENT_MOVE_FOLDER", "document", docId,
                Map.of("knowledgeBaseId", kbId, "folderId", folderId == null ? "" : folderId));
        return Result.success();
    }
}
