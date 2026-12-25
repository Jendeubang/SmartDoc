package com.javaee.documentservice.vo;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 文档VO
 */
@Data
public class DocumentVO {

    private String id;

    private String title;

    private String content;

    private String summary;

    private List<String> keywords;

    private String fileId;

    private Long userId;

    private String knowledgeBaseId;

    /** Governance fields are enriched for document detail/list consumers such as RAG. */
    private String lifecycleStatus;

    private Boolean retrievable;

    private Boolean reviewRequired;

    private String sensitivityLevel;

    private String docNo;

    private String docVersion;

    private Long governanceOwnerUserId;

    private String organizationId;

    private String departmentId;

    private String folderId;

    private String enterpriseAccessLevel;

    private String bucketName;

    private String objectName;

    private String category;

    private List<String> tags;

    private Integer version;

    private String status;

    private String parseStatus;

    private String createdBy;

    private String contentHash;

    private String sourceUrl;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
