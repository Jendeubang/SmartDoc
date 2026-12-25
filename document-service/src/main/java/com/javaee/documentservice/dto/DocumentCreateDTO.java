package com.javaee.documentservice.dto;

import lombok.Data;

import java.util.List;

/**
 * 文档创建DTO
 * 采用文件ID模式，通过fileId从file-service获取文件内容
 */
@Data
public class DocumentCreateDTO {

    private String title;

    private String fileId;

    private String content;

    private String knowledgeBaseId;

    private String organizationId;

    private String departmentId;

    private String folderId;

    private String category;

    private List<String> tags;

    private String contentHash;

    private String sourceUrl;

    private Boolean overwrite;
}
