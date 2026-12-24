package com.javaee.documentservice.service.impl;

import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.client.FileServiceClient;
import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.dto.DocumentQueryDTO;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.entity.DocumentVersion;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.mapper.DocumentVersionMapper;
import com.javaee.documentservice.service.DocumentAccessService;
import com.javaee.documentservice.service.DocumentContentService;
import com.javaee.documentservice.service.DocumentGovernanceService;
import com.javaee.documentservice.service.DocumentService;
import com.javaee.documentservice.util.DocumentParserUtil;
import com.javaee.documentservice.vo.DocumentVO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 文档服务实现类
 * 实现文档的CRUD操作和版本控制功能
 * 文档内容存储到MinIO，MySQL只存储元数据和引用
 */
@Service
public class DocumentServiceImpl implements DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentServiceImpl.class);

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private DocumentVersionMapper documentVersionMapper;

    @Autowired
    private DocumentContentService documentContentService;

    @Autowired
    private DocumentAccessService documentAccessService;

    @Autowired
    private DocumentGovernanceService governanceService;

    @Autowired
    private FileServiceClient fileServiceClient;

    @Autowired
    private ObjectMapper objectMapper;

    /**
     * 创建文档
     * 创建新文档并保存初始版本
     * 通过fileId从file-service获取文件内容，使用Apache POI解析
     * @param dto 创建文档请求参数
     * @param userId 创建用户ID
     * @return 文档VO
     */
    @Override
    @Transactional
    public DocumentVO create(DocumentCreateDTO dto, Long userId) {
        // Uploading the same filename into the same knowledge base replaces the
        // current document instead of creating a second document and a second RAG source.
        // The stable document id lets KnowledgeIndexAgent remove old segments on re-index.
        Document existing = findLatestActiveDocumentWithSameName(dto, userId);
        if (existing != null) {
            return overwriteUploadedDocument(existing, dto, userId);
        }
        Document document = new Document();
        document.setTitle(dto.getTitle());
        document.setFileId(dto.getFileId());
        document.setCategory(dto.getCategory());
        document.setTags(convertListToJson(dto.getTags()));
        document.setUserId(userId);
        document.setKnowledgeBaseId(dto.getKnowledgeBaseId());
        document.setOrganizationId(dto.getOrganizationId());
        document.setDepartmentId(dto.getDepartmentId());
        document.setFolderId(dto.getFolderId());
        document.setBucketName(documentContentService.getBucketName(userId));
        document.setStatus("active");
        document.setParseStatus(dto.getFileId() == null || dto.getFileId().isBlank() ? "ready" : "parsing");
        document.setVersion(1);
        document.setCreatedBy(String.valueOf(userId));
        document.setCreateTime(LocalDateTime.now());
        document.setUpdateTime(LocalDateTime.now());

        documentMapper.insert(document);
        // 使用 fileId 作为对象名（file-service 已用 fileId 存储了提取的文本内容）
        String fileId = document.getFileId();
        String objectName = (fileId != null && !fileId.isEmpty())
                ? documentContentService.getObjectName(fileId)
                : documentContentService.getObjectName(document.getId());
        document.setObjectName(objectName);
        documentMapper.updateById(document);
        documentAccessService.grantOwnerAccess(document.getId(), document.getBucketName(), userId);

        // 通过fileId从file-service获取文件内容并解析
        String content = dto.getContent() == null ? "" : dto.getContent();
        String fileName = "";
        if (dto.getFileId() != null && !dto.getFileId().isEmpty()) {
            try {
                // 获取文件名
                ResponseEntity<String> fileNameResponse = fileServiceClient.getFileName(dto.getFileId());
                fileName = fileNameResponse.getBody() != null ? fileNameResponse.getBody() : "unknown";
                
                // 下载文件内容
                ResponseEntity<byte[]> fileResponse = fileServiceClient.downloadFile(dto.getFileId());
                byte[] fileContent = fileResponse.getBody();
                
                if (fileContent != null && fileContent.length > 0) {
                    // 使用Apache POI解析文档
                    content = DocumentParserUtil.parseDocument(fileContent, fileName);
                    log.info("文档解析成功: fileId={}, fileName={}, contentLength={}", 
                            dto.getFileId(), fileName, content.length());
                }
            } catch (Exception e) {
                log.warn("文件已上传，但文档内容解析失败，将仅创建文档元数据: fileId={}, error={}",
                        dto.getFileId(), e.getMessage(), e);
            }
        }

        // 将解析后的内容存储到MinIO
        if (content != null && !content.isEmpty()) {
            try {
                documentContentService.saveContent(document.getId(), storageBucketName(document), content);

                // 设置文档摘要和关键词
                document.setSummary(DocumentParserUtil.getSummary(content, 200));
                documentMapper.updateById(document);
            } catch (Exception e) {
                log.warn("文档内容保存失败，将保留文档元数据: documentId={}, error={}",
                        document.getId(), e.getMessage(), e);
                content = "";
            }
        }

        document.setParseStatus(dto.getFileId() != null && !dto.getFileId().isBlank() && content.isBlank()
                ? "failed" : "ready");
        documentMapper.updateById(document);
        saveVersion(document, "初始版本", content);

        DocumentVO vo = convertToVO(document);
        vo.setContent(content);
        return vo;
    }

    private Document findLatestActiveDocumentWithSameName(DocumentCreateDTO dto, Long userId) {
        if (dto.getTitle() == null || dto.getTitle().isBlank()) return null;
        return documentMapper.selectByUserId(userId).stream()
                .filter(document -> "active".equalsIgnoreCase(document.getStatus()))
                .filter(document -> dto.getTitle().trim().equals(document.getTitle()))
                .filter(document -> Objects.equals(blankToNull(dto.getKnowledgeBaseId()),
                        blankToNull(document.getKnowledgeBaseId())))
                .filter(document -> !governanceService.isContentLocked(document.getId()))
                .filter(document -> Objects.equals(blankToNull(dto.getOrganizationId()), blankToNull(document.getOrganizationId())))
                .filter(document -> Objects.equals(blankToNull(dto.getDepartmentId()), blankToNull(document.getDepartmentId())))
                .filter(document -> Objects.equals(blankToNull(dto.getFolderId()), blankToNull(document.getFolderId())))
                .max(Comparator.comparing(Document::getUpdateTime,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .orElse(null);
    }

    private DocumentVO overwriteUploadedDocument(Document document, DocumentCreateDTO dto, Long userId) {
        documentAccessService.assertCanWrite(document, userId);
        if (dto.getFileId() == null || dto.getFileId().isBlank()) {
            throw new BusinessException("覆盖上传缺少文件标识");
        }
        document.setFileId(dto.getFileId());
        if (dto.getCategory() != null) document.setCategory(dto.getCategory());
        document.setParseStatus("parsing");
        document.setStatus("active");
        document.setUpdateTime(LocalDateTime.now());
        documentMapper.updateById(document);
        DocumentVO updated = reparseSource(document.getId(), userId);
        return updated;
    }

    /**
     * 更新文档
     * 更新文档内容前先保存当前版本作为历史版本
     * @param id 文档ID
     * @param dto 更新文档请求参数
     * @param userId 更新用户ID
     * @return 更新后的文档VO
     */
    @Override
    @Transactional
    public DocumentVO update(String id, DocumentUpdateDTO dto, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }

        // 获取当前内容用于保存版本
        documentAccessService.assertCanWrite(document, userId);
        if (dto.getContent() != null && governanceService.isContentLocked(id)) {
            throw new BusinessException("已发布或审核中的文档正文只读，请上传新版本并重新审核");
        }
        String currentContent = documentContentService.getContent(id, storageBucketName(document));

        saveVersion(document, dto.getChangeLog(), currentContent);

        if (dto.getTitle() != null && !dto.getTitle().isBlank()) {
            document.setTitle(dto.getTitle());
        }
        if (dto.getCategory() != null) {
            document.setCategory(dto.getCategory());
        }
        if (dto.getOrganizationId() != null || dto.getDepartmentId() != null || dto.getFolderId() != null) {
            String targetOrganization = dto.getOrganizationId() == null ? document.getOrganizationId() : blankToNull(dto.getOrganizationId());
            String targetDepartment = dto.getDepartmentId() == null ? document.getDepartmentId() : blankToNull(dto.getDepartmentId());
            String targetFolder = dto.getFolderId() == null ? document.getFolderId() : blankToNull(dto.getFolderId());
            if (targetOrganization == null) { targetDepartment = null; targetFolder = null; }
            document.setOrganizationId(targetOrganization);
            document.setDepartmentId(targetDepartment);
            document.setFolderId(targetFolder);
        }
        if (dto.getTags() != null) {
            document.setTags(convertListToJson(dto.getTags()));
        }
        document.setVersion(document.getVersion() + 1);
        document.setUpdateTime(LocalDateTime.now());

        documentMapper.updateById(document);

        // 更新MinIO中的文档内容（使用数据库中的 objectName，兼容 fileId 映射）
        if (dto.getContent() != null) {
            String contentKey = document.getObjectName();
            if (contentKey != null && !contentKey.isBlank()) {
                documentContentService.saveContentByKey(contentKey, storageBucketName(document), dto.getContent());
            } else {
                documentContentService.updateContent(id, storageBucketName(document), dto.getContent());
            }
            
            // 更新摘要
            document.setSummary(DocumentParserUtil.getSummary(dto.getContent(), 200));
            documentMapper.updateById(document);
        }

        DocumentVO vo = convertToVO(document);
        vo.setContent(dto.getContent());
        return vo;
    }

    @Override
    @Transactional
    public DocumentVO reparseSource(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("Document does not exist");
        }
        documentAccessService.assertCanWrite(document, userId);
        if (governanceService.isContentLocked(id)) {
            throw new BusinessException("已发布或审核中的文档正文只读，请上传新版本并重新审核");
        }
        document.setParseStatus("parsing");
        documentMapper.updateById(document);
        if (document.getFileId() == null || document.getFileId().isBlank()) {
            document.setParseStatus("failed");
            documentMapper.updateById(document);
            throw new BusinessException("This document has no original upload to reparse");
        }

        try {
            String previousContent = documentContentService.getContentByKey(storageObjectName(document), storageBucketName(document));
            saveVersion(document, "Reparse original upload", previousContent);
            String fileName = fileServiceClient.getFileName(document.getFileId()).getBody();
            byte[] bytes = fileServiceClient.downloadFile(document.getFileId()).getBody();
            String content = DocumentParserUtil.parseDocument(bytes, fileName == null ? document.getTitle() : fileName);
            if (content == null || content.isBlank()) {
                throw new BusinessException("No readable text was found in the original upload");
            }
            documentContentService.saveContentByKey(storageObjectName(document), storageBucketName(document), content);
            document.setSummary(DocumentParserUtil.getSummary(content, 200));
            document.setParseStatus("ready");
            document.setVersion(document.getVersion() + 1);
            document.setUpdateTime(LocalDateTime.now());
            documentMapper.updateById(document);
            DocumentVO vo = convertToVO(document);
            vo.setContent(content);
            return vo;
        } catch (BusinessException exception) {
            document.setParseStatus("failed");
            documentMapper.updateById(document);
            throw exception;
        } catch (Exception exception) {
            document.setParseStatus("failed");
            documentMapper.updateById(document);
            log.error("Failed to reparse document source: id={}", id, exception);
            throw new BusinessException("Reparse original upload failed: " + exception.getMessage());
        }
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
    /**
     * 删除文档（软删除）
     * 将文档状态标记为已删除，不物理删除
     * @param id 文档ID
     * @param userId 删除用户ID
     */
    @Override
    @Transactional
    public void delete(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        if (!documentAccessService.isOwner(document, userId)) {
            throw new BusinessException("只有文档创建者可以删除文档");
        }

        document.setStatus("deleted");
        document.setUpdateTime(LocalDateTime.now());
        documentMapper.updateById(document);

        // 回收站保留正文和原始文件，只有永久删除才清理存储。
    }

    @Override
    public List<DocumentVO> getDeletedByUserId(Long userId) {
        return documentMapper.selectDeletedByUserId(userId).stream()
                .map(this::convertToVOWithoutContent)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public DocumentVO restoreDeleted(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null || !"deleted".equals(document.getStatus())) {
            throw new BusinessException("回收站中不存在该文档");
        }
        if (!documentAccessService.isOwner(document, userId)) {
            throw new BusinessException("只有文档所有者可以恢复文档");
        }
        document.setStatus("active");
        document.setUpdateTime(LocalDateTime.now());
        documentMapper.updateById(document);
        return convertToVOWithoutContent(document);
    }

    @Override
    @Transactional
    public void purge(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null || !"deleted".equals(document.getStatus())) {
            throw new BusinessException("请先将文档移入回收站");
        }
        if (!documentAccessService.isOwner(document, userId)) {
            throw new BusinessException("只有文档所有者可以永久删除文档");
        }
        try {
            String storageId = document.getFileId() == null || document.getFileId().isBlank()
                    ? document.getId() : document.getFileId();
            documentContentService.deleteContent(storageId, storageBucketName(document));
        } catch (Exception e) {
            log.warn("永久删除时清理正文失败: documentId={}, error={}", id, e.getMessage());
        }
        documentMapper.deleteById(id);
    }

    @Override
    @Transactional
    public void grantAccess(String id, Long collaboratorUserId, String role, Long operatorUserId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        if (!documentAccessService.isOwner(document, operatorUserId)) {
            throw new BusinessException("只有文档创建者可以授权协作者");
        }
        documentAccessService.grantAccess(id, storageBucketName(document), collaboratorUserId, role);
    }
    @Override
    @Transactional
    public void grantAccess(String id, Long collaboratorUserId, String role, Integer expiresHours, Long operatorUserId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        if (!documentAccessService.isOwner(document, operatorUserId)) {
            throw new BusinessException("只有文档创建者可以授权协作者");
        }
        documentAccessService.grantAccess(id, storageBucketName(document), collaboratorUserId, role, expiresHours);
    }

    /**
     * 根据ID获取文档详情
     * 从MySQL获取元数据，从MinIO获取内容
     * @param id 文档ID
     * @return 文档VO
     */
    @Override
    public DocumentVO getById(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        documentAccessService.assertCanRead(document, userId);
        DocumentVO vo = convertToVO(document);
        
        // 从MinIO获取文档内容，使用数据库中的 objectName（兼容 fileId 映射）
        String objectName = document.getObjectName();
        if (objectName != null && !objectName.isBlank()) {
            String content = documentContentService.getContentByKey(objectName, storageBucketName(document));
            vo.setContent(content);
        }
        // 如果 objectName 方式无法获取，尝试用 documentId 获取（旧数据兼容）
        if (vo.getContent() == null) {
            String fallbackContent = documentContentService.getContent(id, storageBucketName(document));
            if (fallbackContent == null && document.getContent() != null) {
                fallbackContent = document.getContent();
            }
            vo.setContent(fallbackContent);
        }
        return vo;
    }

    @Override
    public String getOriginalSourceContent(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        documentAccessService.assertCanRead(document, userId);

        if (document.getFileId() != null && !document.getFileId().isBlank()) {
            try {
                ResponseEntity<String> fileNameResponse = fileServiceClient.getFileName(document.getFileId());
                ResponseEntity<byte[]> fileResponse = fileServiceClient.downloadFile(document.getFileId());
                byte[] bytes = fileResponse.getBody();
                String fileName = fileNameResponse.getBody();
                String content = DocumentParserUtil.parseDocument(bytes,
                        fileName == null || fileName.isBlank() ? document.getTitle() : fileName);
                if (content != null && !content.isBlank()) {
                    return content;
                }
            } catch (Exception exception) {
                log.warn("读取原始上传正文失败，回退到当前文档正文: documentId={}, fileId={}, error={}",
                        id, document.getFileId(), exception.getMessage());
            }
        }

        DocumentVO current = getById(id, userId);
        return current.getContent() == null ? "" : current.getContent();
    }

    @Override
    public DocumentVO getStorageLocation(String id, Long userId) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        documentAccessService.assertCanWrite(document, userId);
        return convertToVOWithoutContent(document);
    }

    /**
     * 获取用户的文档列表
     * @param userId 用户ID
     * @return 文档VO列表（不包含内容，如需内容需单独调用getById）
     */
    @Override
    public List<DocumentVO> getByUserId(Long userId) {
        List<Document> documents = documentMapper.selectAccessibleByUserId(userId);
        return documents.stream().map(this::convertToVOWithoutContent).collect(Collectors.toList());
    }

    /**
     * 搜索文档
     * 支持按关键词搜索（标题、分类）或按分类搜索
     * @param dto 查询参数
     * @return 文档VO列表（不包含内容，如需内容需单独调用getById）
     */
    @Override
    public List<DocumentVO> search(DocumentQueryDTO dto, Long userId) {
        List<Document> documents = documentMapper.searchAccessible(userId, dto.getKeyword(), dto.getCategory());
        return documents.stream().map(this::convertToVOWithoutContent).collect(Collectors.toList());
    }

    /**
     * 获取文档的所有版本
     * @param documentId 文档ID
     * @return 文档版本列表（按版本号降序）
     */
    @Override
    public List<DocumentVersion> getVersions(String documentId, Long userId) {
        Document document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        documentAccessService.assertCanRead(document, userId);
        return documentVersionMapper.selectByDocumentId(documentId);
    }

    /**
     * 恢复文档到指定版本
     * 先保存当前版本作为历史版本，再恢复到指定版本的内容
     * @param documentId 文档ID
     * @param versionNumber 版本号
     * @param userId 操作用户ID
     * @return 恢复后的文档VO
     */
    @Override
    @Transactional
    public DocumentVO restoreVersion(String documentId, Integer versionNumber, Long userId) {
        Document document = documentMapper.selectById(documentId);
        if (document == null) {
            throw new BusinessException("文档不存在");
        }
        documentAccessService.assertCanWrite(document, userId);
        if (governanceService.isContentLocked(documentId)) {
            throw new BusinessException("已发布或审核中的文档正文只读，请上传新版本并重新审核");
        }

        DocumentVersion version = documentVersionMapper.selectByDocumentIdAndVersion(documentId, versionNumber);
        if (version == null) {
            throw new BusinessException("版本不存在");
        }

        // 获取当前内容用于保存版本
        String currentContent = documentContentService.getContent(documentId, storageBucketName(document));
        saveVersion(document, "恢复到版本" + versionNumber, currentContent);

        document.setTitle(version.getTitle());
        document.setSummary(version.getSummary());
        document.setKeywords(version.getKeywords());
        document.setVersion(document.getVersion() + 1);
        document.setUpdateTime(LocalDateTime.now());

        documentMapper.updateById(document);

        // 恢复MinIO中的文档内容
        documentContentService.updateContent(documentId, storageBucketName(document), version.getContent());

        DocumentVO vo = convertToVO(document);
        // 从MinIO获取恢复后的内容
        vo.setContent(version.getContent());
        return vo;
    }

    /**
     * 保存文档版本
     * @param document 当前文档
     * @param changeLog 变更日志
     * @param content 文档内容（从MinIO获取）
     */
    private void saveVersion(Document document, String changeLog, String content) {
        DocumentVersion version = new DocumentVersion();
        version.setDocumentId(document.getId());
        version.setOrganizationId(document.getOrganizationId());
        version.setVersionNumber(document.getVersion());
        version.setTitle(document.getTitle());
        version.setContent(content);
        version.setSummary(document.getSummary());
        version.setKeywords(document.getKeywords());
        version.setChangeLog(changeLog);
        version.setCreatedBy(document.getCreatedBy());
        version.setCreateTime(LocalDateTime.now());

        documentVersionMapper.insert(version);
    }

    /**
     * 将Document实体转换为DocumentVO（包含内容）
     * @param document 文档实体
     * @return 文档VO
     */
    private DocumentVO convertToVO(Document document) {
        DocumentVO vo = new DocumentVO();
        vo.setId(document.getId());
        vo.setTitle(document.getTitle());
        vo.setSummary(document.getSummary());
        vo.setKeywords(convertJsonToList(document.getKeywords()));
        vo.setFileId(document.getFileId());
        vo.setUserId(document.getUserId());
        vo.setKnowledgeBaseId(document.getKnowledgeBaseId());
        vo.setOrganizationId(document.getOrganizationId());
        vo.setDepartmentId(document.getDepartmentId());
        vo.setFolderId(document.getFolderId());
        vo.setEnterpriseAccessLevel(document.getEnterpriseAccessLevel());
        vo.setBucketName(storageBucketName(document));
        vo.setObjectName(storageObjectName(document));
        vo.setCategory(document.getCategory());
        vo.setTags(convertJsonToList(document.getTags()));
        vo.setVersion(document.getVersion());
        vo.setStatus(document.getStatus());
        vo.setParseStatus(document.getParseStatus());
        vo.setCreatedBy(document.getCreatedBy());
        vo.setCreateTime(document.getCreateTime());
        vo.setUpdateTime(document.getUpdateTime());
        return vo;
    }

    /**
     * 将Document实体转换为DocumentVO（不包含内容，用于列表查询）
     * @param document 文档实体
     * @return 文档VO
     */
    private DocumentVO convertToVOWithoutContent(Document document) {
        return convertToVO(document);
    }

    private String storageBucketName(Document document) {
        if (document.getBucketName() != null && !document.getBucketName().isBlank()) {
            return document.getBucketName();
        }
        return documentContentService.getBucketName(document.getUserId());
    }

    private String storageObjectName(Document document) {
        if (document.getObjectName() != null && !document.getObjectName().isBlank()) {
            return document.getObjectName();
        }
        return documentContentService.getObjectName(document.getId());
    }

    /**
     * 将List转换为JSON字符串
     * @param list 字符串列表
     * @return JSON字符串
     */
    private String convertListToJson(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }

    /**
     * 将JSON字符串转换为List
     * @param json JSON字符串
     * @return 字符串列表
     */
    private List<String> convertJsonToList(String json) {
        if (json == null || json.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return Arrays.asList(objectMapper.readValue(json, String[].class));
        } catch (JsonProcessingException e) {
            return Collections.emptyList();
        }
    }
}
