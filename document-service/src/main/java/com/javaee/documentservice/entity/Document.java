package com.javaee.documentservice.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档实体类
 */
@Data
@TableName("document")
public class Document {

    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    private String title;

    private String content;

    private String summary;

    private String keywords;

    private String fileId;

    private Long userId;

    private String knowledgeBaseId;

    private String organizationId;

    private String departmentId;

    private String folderId;

    private String enterpriseAccessLevel;

    private String bucketName;

    private String objectName;

    private String status;

    private String parseStatus;

    private Integer version;

    private String category;

    private String tags;

    private String createdBy;

    private String contentHash;

    private String sourceUrl;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
