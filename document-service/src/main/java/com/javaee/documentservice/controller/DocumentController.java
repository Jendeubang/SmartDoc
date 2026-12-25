package com.javaee.documentservice.controller;

/**
 * 【简历：文档服务 API】
 * 提供文档 CRUD、文档内容管理等接口。
 */

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.documentservice.dto.DocumentCategoryDTO;
import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.dto.DocumentQueryDTO;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.entity.DocumentCategory;
import com.javaee.documentservice.entity.DocumentVersion;
import com.javaee.documentservice.mapper.DocumentCategoryMapper;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.DocumentAccessService;
import com.javaee.documentservice.service.DocumentGovernanceService;
import com.javaee.documentservice.service.DocumentService;
import com.javaee.documentservice.service.KbFolderService;
import com.javaee.documentservice.service.KnowledgeBaseService;
import com.javaee.documentservice.service.WebUrlIngestService;
import com.javaee.documentservice.vo.DocumentVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 文档管理控制器
 * 提供文档的CRUD和版本控制REST API接口
 */
@RestController
@RequestMapping("/api/documents")
@Tag(name = "文档管理", description = "文档创建、更新、删除、查询、版本控制等接口")
public class DocumentController {

    @Autowired
    private DocumentService documentService;

    @Autowired
    private RequestUserContext requestUserContext;

    @Autowired
    private DocumentAccessService documentAccessService;

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private DocumentCategoryMapper documentCategoryMapper;

    @Autowired
    private KnowledgeBaseService knowledgeBaseService;

    @Autowired
    private KbFolderService kbFolderService;

    @Autowired
    private DocumentGovernanceService governanceService;

    @Autowired
    private AuditService auditService;

    @Autowired
    private WebUrlIngestService webUrlIngestService;

    @Autowired
    private com.javaee.documentservice.service.FolderApprovalService folderApprovalService;

    @GetMapping("/access/ids")
    @Operation(summary = "获取可访问文档ID", description = "供权限感知RAG等内部能力获取当前用户实时可访问的文档范围（同时校验知识库与文件夹权限）")
    public Result<List<String>> accessibleDocumentIds() {
        Long userId = requestUserContext.getRequiredUserId();
        boolean admin = requestUserContext.isAdmin();
        List<Document> raw = admin
                ? documentMapper.selectByStatus("active")
                : documentMapper.selectAccessibleByUserId(userId);
        List<Document> accessible = kbFolderService.filterAccessibleDocuments(raw, userId, admin);
        List<String> ids = accessible.stream().map(Document::getId).toList();
        return Result.success(governanceService.filterRetrievableIds(ids));
    }

    @GetMapping("/access/catalog")
    @Operation(summary = "获取可访问文档目录", description = "返回当前用户实时可访问的文档元数据，供 Agent 精确回答数量、名称和索引覆盖率")
    public Result<List<DocumentVO>> accessibleDocumentCatalog() {
        Long userId = requestUserContext.getRequiredUserId();
        return Result.success(documentService.getByUserId(userId));
    }

    @GetMapping("/{id}/access")
    @Operation(summary = "校验文档权限", description = "校验当前用户对文档的读或写权限")
    public Result<Map<String, Object>> checkAccess(@PathVariable String id,
                                                   @RequestParam(defaultValue = "read") String mode) {
        Long userId = requestUserContext.getRequiredUserId();
        Document document = documentMapper.selectById(id);
        if (document == null || !"active".equals(document.getStatus())) throw new BusinessException("文档不存在");
        if ("write".equalsIgnoreCase(mode)) documentAccessService.assertCanWrite(document, userId);
        else documentAccessService.assertCanRead(document, userId);
        return Result.success(Map.of("documentId", id, "mode", mode, "allowed", true));
    }

    /**
     * 创建文档
     * @param dto 创建文档请求参数
     * @return 文档VO
     */
    @PostMapping
    @Operation(summary = "创建文档", description = "创建新文档，自动保存初始版本")
    public Result<DocumentVO> create(@RequestBody DocumentCreateDTO dto) {
        Long userId = requestUserContext.getRequiredUserId();
        if (dto.getKnowledgeBaseId() == null || dto.getKnowledgeBaseId().isBlank()) {
            dto.setKnowledgeBaseId("default");
        }
        knowledgeBaseService.getAccessible(dto.getKnowledgeBaseId(), userId, requestUserContext.isAdmin());
        DocumentVO document = documentService.create(dto, userId);
        governanceService.initializeDocument(document.getId());
        boolean queued = folderApprovalService.maybeQueueUploadApproval(
                documentMapper.selectById(document.getId()), userId, requestUserContext.isAdmin());
        if (queued) {
            document.setLifecycleStatus("in_review");
            document.setRetrievable(false);
        }
        auditService.log("DOCUMENT_CREATE", "document", document.getId(),
                Map.of("title", String.valueOf(document.getTitle()), "knowledgeBaseId", dto.getKnowledgeBaseId()));
        return Result.success(document);
    }

    @PostMapping("/import-url")
    @Operation(summary = "网页 URL 一键抓取入库", description = "校验公网地址并提取网页纯文本正文，自动归档至知识库")
    public Result<DocumentVO> importFromUrl(@RequestBody Map<String, Object> body) {
        Long userId = requestUserContext.getRequiredUserId();
        String url = body == null || body.get("url") == null ? "" : String.valueOf(body.get("url")).trim();
        String kbId = body == null || body.get("knowledgeBaseId") == null || String.valueOf(body.get("knowledgeBaseId")).isBlank()
                ? "default" : String.valueOf(body.get("knowledgeBaseId")).trim();
        String customTitle = body == null || body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        String category = body == null || body.get("category") == null ? "网页采集" : String.valueOf(body.get("category")).trim();
        knowledgeBaseService.getAccessible(kbId, userId, requestUserContext.isAdmin());

        WebUrlIngestService.ExtractedPage page = webUrlIngestService.fetchAndExtract(url);
        DocumentCreateDTO dto = new DocumentCreateDTO();
        dto.setTitle(customTitle.isBlank() ? page.title() : customTitle);
        dto.setContent(page.content());
        dto.setKnowledgeBaseId(kbId);
        if (body != null && body.get("folderId") != null && !String.valueOf(body.get("folderId")).isBlank()) {
            dto.setFolderId(String.valueOf(body.get("folderId")).trim());
        }
        dto.setCategory(category.isBlank() ? "网页采集" : category);
        dto.setSourceUrl(page.url());
        dto.setOverwrite(Boolean.TRUE.equals(body != null ? body.get("overwrite") : null));

        DocumentVO document = documentService.create(dto, userId);
        governanceService.initializeDocument(document.getId());
        boolean queued = folderApprovalService.maybeQueueUploadApproval(
                documentMapper.selectById(document.getId()), userId, requestUserContext.isAdmin());
        if (queued) {
            document.setLifecycleStatus("in_review");
            document.setRetrievable(false);
        }
        auditService.log("DOCUMENT_IMPORT_URL", "document", document.getId(),
                Map.of("title", String.valueOf(document.getTitle()), "url", page.url(), "knowledgeBaseId", kbId));
        return Result.success(document);
    }

    @PostMapping("/import-text")
    @Operation(summary = "在线新建纯文本/Markdown文档", description = "无需上传文件，直接在知识库中录入并持久化纯文本或Markdown文档")
    public Result<DocumentVO> importPlainText(@RequestBody Map<String, Object> body) {
        Long userId = requestUserContext.getRequiredUserId();
        String title = body == null || body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        String content = body == null || body.get("content") == null ? "" : String.valueOf(body.get("content")).trim();
        String kbId = body == null || body.get("knowledgeBaseId") == null || String.valueOf(body.get("knowledgeBaseId")).isBlank()
                ? "default" : String.valueOf(body.get("knowledgeBaseId")).trim();
        String category = body == null || body.get("category") == null ? "在线录入" : String.valueOf(body.get("category")).trim();
        if (title.isBlank()) throw new BusinessException("文档标题不能为空");
        if (content.isBlank()) throw new BusinessException("文档正文不能为空");
        knowledgeBaseService.getAccessible(kbId, userId, requestUserContext.isAdmin());

        DocumentCreateDTO dto = new DocumentCreateDTO();
        dto.setTitle(title);
        dto.setContent(content);
        dto.setKnowledgeBaseId(kbId);
        if (body != null && body.get("folderId") != null && !String.valueOf(body.get("folderId")).isBlank()) {
            dto.setFolderId(String.valueOf(body.get("folderId")).trim());
        }
        dto.setCategory(category.isBlank() ? "在线录入" : category);
        dto.setOverwrite(Boolean.TRUE.equals(body != null ? body.get("overwrite") : null));

        DocumentVO document = documentService.create(dto, userId);
        governanceService.initializeDocument(document.getId());
        boolean queued = folderApprovalService.maybeQueueUploadApproval(
                documentMapper.selectById(document.getId()), userId, requestUserContext.isAdmin());
        if (queued) {
            document.setLifecycleStatus("in_review");
            document.setRetrievable(false);
        }
        auditService.log("DOCUMENT_IMPORT_TEXT", "document", document.getId(),
                Map.of("title", title, "knowledgeBaseId", kbId, "chars", content.length()));
        return Result.success(document);
    }

    @PostMapping("/check-duplicate")
    @Operation(summary = "校验文档 SHA-256 去重", description = "上传前根据 SHA-256 指纹或标题检查知识库中是否已存在重复文档")
    public Result<Map<String, Object>> checkDuplicate(@RequestBody Map<String, Object> body) {
        Long userId = requestUserContext.getRequiredUserId();
        String kbId = body == null || body.get("knowledgeBaseId") == null || String.valueOf(body.get("knowledgeBaseId")).isBlank()
                ? "default" : String.valueOf(body.get("knowledgeBaseId")).trim();
        String contentHash = body == null || body.get("contentHash") == null ? null : String.valueOf(body.get("contentHash")).trim();
        String title = body == null || body.get("title") == null ? null : String.valueOf(body.get("title")).trim();
        knowledgeBaseService.getAccessible(kbId, userId, requestUserContext.isAdmin());
        return Result.success(documentService.checkDuplicate(kbId, contentHash, title, userId));
    }

    /**
     * 更新文档
     * @param id 文档ID
     * @param dto 更新文档请求参数
     * @return 更新后的文档VO
     */
    @PutMapping("/{id}")
    @Operation(summary = "更新文档", description = "更新文档内容，自动保存历史版本")
    public Result<DocumentVO> update(
            @Parameter(description = "文档ID") @PathVariable String id,
            @RequestBody DocumentUpdateDTO dto) {
        Long userId = requestUserContext.getRequiredUserId();
        DocumentVO document = documentService.update(id, dto, userId);
        return Result.success(document);
    }

    @PostMapping("/{id}/reparse")
    @Operation(summary = "Reparse original upload", description = "Re-extract document text from the original uploaded file")
    public Result<DocumentVO> reparse(@PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        return Result.success(documentService.reparseSource(id, userId));
    }
    /**
     * 删除文档
     * @param id 文档ID
     * @return 无
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "删除文档", description = "软删除文档，将文档状态标记为已删除；若所在文件夹开启审批则转入删除审批队列")
    public Result<Map<String, Object>> delete(@Parameter(description = "文档ID") @PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        com.javaee.documentservice.entity.Document existing = documentMapper.selectById(id);
        if (existing != null) {
            documentAccessService.assertCanDelete(existing, userId);
            if (folderApprovalService.maybeQueueDeleteApproval(existing, userId, requestUserContext.isAdmin())) {
                auditService.log("DOCUMENT_DELETE_APPROVAL_REQUESTED", "document", id,
                        Map.of("title", String.valueOf(existing.getTitle()), "folderId", String.valueOf(existing.getFolderId())));
                return Result.success(Map.of("pendingApproval", true, "message", "已提交删除审批，待知识库负责人或管理员批准"));
            }
        }
        documentService.delete(id, userId);
        auditService.log("DOCUMENT_DELETE", "document", id, null);
        return Result.success(Map.of("pendingApproval", false, "message", "文档已删除"));
    }

    /**
     * 添加文档协作者
     * @param id 文档ID
     * @param collaboratorUserId 协作者用户ID
     * @param role 协作角色
     * @return 无
     */
    @PostMapping("/{id}/collaborators/{collaboratorUserId}")
    @Operation(summary = "添加文档协作者", description = "为文档授权协作者，角色支持 owner/editor/viewer")
    public Result<Void> grantAccess(
            @Parameter(description = "文档ID") @PathVariable String id,
            @Parameter(description = "协作者用户ID") @PathVariable Long collaboratorUserId,
            @Parameter(description = "协作角色") @RequestParam(defaultValue = "editor") String role,
            @Parameter(description = "有效期小时数，0 表示永久") @RequestParam(defaultValue = "0") Integer expiresHours) {
        Long userId = requestUserContext.getRequiredUserId();
        documentService.grantAccess(id, collaboratorUserId, role, expiresHours, userId);
        return Result.success();
    }

    /**
     * 获取文档协作者列表
     * @param id 文档ID
     * @return 协作者列表
     */
    @GetMapping("/{id}/collaborators")
    @Operation(summary = "获取文档协作者列表", description = "获取文档所有已授权的协作者")
    public Result<List<Map<String, Object>>> listCollaborators(
            @Parameter(description = "文档ID") @PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        Document doc = documentMapper.selectById(id);
        if (doc == null) throw new BusinessException("文档不存在");
        documentAccessService.assertCanRead(doc, userId);
        List<Map<String, Object>> collaborators = documentAccessService.getCollaborators(id);
        boolean ownerIncluded = collaborators.stream()
                .anyMatch(access -> doc.getUserId() != null && doc.getUserId().equals(access.get("userId")));
        if (!ownerIncluded && doc.getUserId() != null) {
            Map<String, Object> owner = new java.util.LinkedHashMap<>();
            owner.put("userId", doc.getUserId());
            owner.put("role", "owner");
            owner.put("expiresAt", null);
            owner.put("expired", false);
            owner.put("createTime", doc.getCreateTime());
            collaborators.add(0, owner);
        }
        return Result.success(collaborators);
    }

    /**
     * 移除文档协作者
     * @param id 文档ID
     * @param collaboratorUserId 协作者用户ID
     * @return 无
     */
    @DeleteMapping("/{id}/collaborators/{collaboratorUserId}")
    @Operation(summary = "移除文档协作者", description = "取消指定用户对文档的协作权限")
    public Result<Void> revokeAccess(
            @Parameter(description = "文档ID") @PathVariable String id,
            @Parameter(description = "协作者用户ID") @PathVariable Long collaboratorUserId) {
        Long userId = requestUserContext.getRequiredUserId();
        Document doc = documentMapper.selectById(id);
        if (doc == null) throw new BusinessException("文档不存在");
        // 只有文档创建者（owner）才能取消授权，协作者自己不能取消
        if (!documentAccessService.isOwner(doc, userId)) {
            throw new BusinessException("只有文档创建者可以取消授权");
        }
        documentAccessService.revokeAccess(id, collaboratorUserId);
        return Result.success();
    }

    @GetMapping("/categories")
    @Operation(summary = "获取分类板块", description = "获取当前用户创建的文档分类板块")
    public Result<List<DocumentCategory>> listCategories() {
        Long userId = requestUserContext.getRequiredUserId();
        List<DocumentCategory> categories = documentCategoryMapper.selectList(
                new LambdaQueryWrapper<DocumentCategory>()
                        .eq(DocumentCategory::getUserId, userId)
                        .orderByAsc(DocumentCategory::getCreateTime));
        return Result.success(categories);
    }

    @PostMapping("/categories")
    @Operation(summary = "新建分类板块", description = "为当前用户创建一个可选择的文档分类板块")
    public Result<DocumentCategory> createCategory(@RequestBody DocumentCategoryDTO dto) {
        Long userId = requestUserContext.getRequiredUserId();
        String name = dto == null || dto.getName() == null ? "" : dto.getName().trim();
        if (name.isBlank() || name.length() > 50) {
            throw new BusinessException("分类名称不能为空且不能超过 50 个字符");
        }
        Long exists = documentCategoryMapper.selectCount(new LambdaQueryWrapper<DocumentCategory>()
                .eq(DocumentCategory::getUserId, userId)
                .eq(DocumentCategory::getName, name));
        if (exists != null && exists > 0) {
            throw new BusinessException("该分类板块已存在");
        }
        String color = dto.getColor();
        if (color == null || !color.matches("#[0-9a-fA-F]{6}")) {
            color = "#ACA0CE";
        }
        DocumentCategory category = new DocumentCategory();
        category.setUserId(userId);
        category.setName(name);
        category.setColor(color);
        category.setCreateTime(LocalDateTime.now());
        category.setUpdateTime(LocalDateTime.now());
        documentCategoryMapper.insert(category);
        return Result.success(category);
    }

    @DeleteMapping("/categories")
    @Operation(summary = "按名称删除分类板块", description = "兼容历史文档分类；删除后对应文档自动归为未分类")
    public Result<Void> deleteCategoryByName(@RequestParam String name) {
        Long userId = requestUserContext.getRequiredUserId();
        String categoryName = name == null ? "" : name.trim();
        if (categoryName.isBlank()) {
            throw new BusinessException("分类名称不能为空");
        }
        documentMapper.update(null, new LambdaUpdateWrapper<Document>()
                .eq(Document::getUserId, userId)
                .eq(Document::getCategory, categoryName)
                .set(Document::getCategory, null));
        documentCategoryMapper.delete(new LambdaQueryWrapper<DocumentCategory>()
                .eq(DocumentCategory::getUserId, userId)
                .eq(DocumentCategory::getName, categoryName));
        return Result.success();
    }
    @DeleteMapping("/categories/{id}")
    @Operation(summary = "删除分类板块", description = "删除时会将该板块内文档自动设为未分类，文档本身不会丢失")
    public Result<Void> deleteCategory(@PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        DocumentCategory category = documentCategoryMapper.selectById(id);
        if (category == null || !userId.equals(category.getUserId())) {
            throw new BusinessException("分类板块不存在或无权操作");
        }
        documentMapper.update(null, new LambdaUpdateWrapper<Document>()
                .eq(Document::getUserId, userId)
                .eq(Document::getCategory, category.getName())
                .set(Document::getCategory, null));
        documentCategoryMapper.deleteById(id);
        return Result.success();
    }
    @GetMapping("/trash")
    @Operation(summary = "获取回收站", description = "获取当前用户软删除的文档")
    public Result<List<DocumentVO>> getTrash() {
        Long userId = requestUserContext.getRequiredUserId();
        return Result.success(documentService.getDeletedByUserId(userId));
    }

    @PostMapping("/{id}/restore")
    @Operation(summary = "恢复删除的文档", description = "将回收站文档恢复到云端文档库")
    public Result<DocumentVO> restoreDeleted(@PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        return Result.success(documentService.restoreDeleted(id, userId));
    }

    @DeleteMapping("/{id}/purge")
    @Operation(summary = "永久删除文档", description = "永久删除回收站文档及其正文，此操作不可恢复")
    public Result<Void> purge(@PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        documentService.purge(id, userId);
        return Result.success();
    }

    /**
     * 获取文档详情
     * @param id 文档ID
     * @return 文档VO
     * @param id 文档ID
     * @return 文档VO
     */
    @GetMapping("/{id}")
    @Operation(summary = "获取文档详情", description = "根据文档ID获取文档详细信息")
    public Result<DocumentVO> getById(@Parameter(description = "文档ID") @PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        DocumentVO document = documentService.getById(id, userId);
        governanceService.enrichDocument(document);
        return Result.success(document);
    }

    @GetMapping("/{id}/source-content")
    @Operation(summary = "读取原始上传正文", description = "只读解析原始上传文件，供校对等需要忠实原文的场景使用，不修改当前文档")
    public Result<String> getOriginalSourceContent(
            @Parameter(description = "文档ID") @PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        return Result.success(documentService.getOriginalSourceContent(id, userId));
    }

    /**
     * 获取文档MinIO存储位置
     * @param id 文档ID
     * @return 文档存储位置
     */
    @GetMapping("/{id}/storage")
    @Operation(summary = "获取文档存储位置", description = "根据文档ID获取其MinIO bucket/objectName，供AI文件操作使用")
    public Result<DocumentVO> getStorageLocation(@Parameter(description = "文档ID") @PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        DocumentVO document = documentService.getStorageLocation(id, userId);
        return Result.success(document);
    }

    /**
     * 获取用户文档列表
     * @param userId 用户ID
     * @return 文档VO列表
     */
    @GetMapping("/user/{userId}")
    @Operation(summary = "获取用户文档列表", description = "获取指定用户的所有活跃文档列表")
    public Result<List<DocumentVO>> getByUserId(@Parameter(description = "用户ID") @PathVariable Long userId) {
        Long currentUserId = requestUserContext.getRequiredUserId();
        if (!currentUserId.equals(userId)) {
            throw new com.javaee.common.exception.BusinessException("无权查看其他用户的文档");
        }
        List<DocumentVO> documents = documentService.getByUserId(currentUserId);
        return Result.success(documents);
    }

    /**
     * 搜索文档
     * @param keyword 关键词（可选）
     * @param category 分类（可选）
     * @return 文档VO列表
     */
    @GetMapping("/search")
    @Operation(summary = "搜索文档", description = "根据关键词搜索标题、内容、关键词，或按分类筛选文档")
    public Result<List<DocumentVO>> search(
            @Parameter(description = "关键词（搜索标题、内容、关键词）") @RequestParam(required = false) String keyword,
            @Parameter(description = "分类") @RequestParam(required = false) String category) {
        DocumentQueryDTO dto = new DocumentQueryDTO();
        dto.setKeyword(keyword);
        dto.setCategory(category);
        Long userId = requestUserContext.getRequiredUserId();
        List<DocumentVO> documents = documentService.search(dto, userId);
        return Result.success(documents);
    }

    /**
     * 获取文档版本列表
     * @param id 文档ID
     * @return 文档版本列表
     */
    @GetMapping("/{id}/versions")
    @Operation(summary = "获取文档版本列表", description = "获取文档的所有历史版本，按版本号降序排列")
    public Result<List<DocumentVersion>> getVersions(@Parameter(description = "文档ID") @PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        List<DocumentVersion> versions = documentService.getVersions(id, userId);
        return Result.success(versions);
    }

    /**
     * 恢复文档版本
     * @param id 文档ID
     * @param versionNumber 版本号
     * @return 恢复后的文档VO
     */
    @PostMapping("/{id}/restore/{versionNumber}")
    @Operation(summary = "恢复文档版本", description = "将文档恢复到指定版本，自动保存当前版本作为历史版本")
    public Result<DocumentVO> restoreVersion(
            @Parameter(description = "文档ID") @PathVariable String id,
            @Parameter(description = "版本号") @PathVariable Integer versionNumber) {
        Long userId = requestUserContext.getRequiredUserId();
        DocumentVO document = documentService.restoreVersion(id, versionNumber, userId);
        auditService.log("DOCUMENT_ROLLBACK", "document", id,
                Map.of("targetVersion", versionNumber, "newVersion", document.getVersion() == null ? 0 : document.getVersion()));
        return Result.success(document);
    }
}
