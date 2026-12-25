package com.javaee.documentservice.service;

import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.dto.DocumentQueryDTO;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.entity.DocumentVersion;
import com.javaee.documentservice.vo.DocumentVO;

import java.util.List;

/**
 * 文档服务接口
 * 提供文档的创建、更新、删除、查询、版本控制等核心业务功能
 */
public interface DocumentService {

    /**
     * 创建文档
     * @param dto 创建文档请求参数
     * @param userId 创建用户ID
     * @return 文档VO
     */
    DocumentVO create(DocumentCreateDTO dto, Long userId);

    /**
     * 更新文档
     * @param id 文档ID
     * @param dto 更新文档请求参数
     * @param userId 更新用户ID
     * @return 更新后的文档VO
     */
    DocumentVO update(String id, DocumentUpdateDTO dto, Long userId);

    /** Re-read the original uploaded file and refresh extracted document text. */
    DocumentVO reparseSource(String id, Long userId);

    /**
     * 删除文档（软删除）
     * @param id 文档ID
     * @param userId 删除用户ID
     */
    void delete(String id, Long userId);

    /** 获取当前用户回收站中的文档。 */
    List<DocumentVO> getDeletedByUserId(Long userId);

    /** 从回收站恢复文档。 */
    DocumentVO restoreDeleted(String id, Long userId);

    /** 永久删除回收站文档及其正文。 */
    void purge(String id, Long userId);

    /**
     * 授权用户协作访问文档。
     */
    void grantAccess(String id, Long collaboratorUserId, String role, Long operatorUserId);

    void grantAccess(String id, Long collaboratorUserId, String role, Integer expiresHours, Long operatorUserId);

    /**
     * 根据ID获取文档详情
     * @param id 文档ID
     * @return 文档VO
     */
    DocumentVO getById(String id, Long userId);

    /**
     * 读取原始上传文件中的文本，不修改当前文档和版本记录。
     * 主要用于校对等必须忠实检查原文件的场景。
     */
    String getOriginalSourceContent(String id, Long userId);

    /**
     * 获取文档在MinIO中的存储位置。
     */
    DocumentVO getStorageLocation(String id, Long userId);

    /**
     * 获取用户的文档列表
     * @param userId 用户ID
     * @return 文档VO列表
     */
    List<DocumentVO> getByUserId(Long userId);

    /**
     * 搜索文档
     * @param dto 查询参数（支持关键词、分类）
     * @return 文档VO列表
     */
    List<DocumentVO> search(DocumentQueryDTO dto, Long userId);

    /**
     * 获取文档的所有版本
     * @param documentId 文档ID
     * @return 文档版本列表
     */
    List<DocumentVersion> getVersions(String documentId, Long userId);

    /**
     * 恢复文档到指定版本
     * @param documentId 文档ID
     * @param versionNumber 版本号
     * @param userId 操作用户ID
     * @return 恢复后的文档VO
     */
    DocumentVO restoreVersion(String documentId, Integer versionNumber, Long userId);

    /**
     * 基于知识库维度检查 SHA-256 指纹或同名文档重复。
     */
    java.util.Map<String, Object> checkDuplicate(String knowledgeBaseId, String contentHash, String title, Long userId);
}
