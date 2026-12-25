package com.javaee.user.vo;

import lombok.Data;
import java.time.LocalDateTime;

/**
 * @description: 用户响应VO
 */
@Data
public class UserVO {
    /**
     * 用户ID
     */
    private Long id;

    /**
     * 用户名
     */
    private String username;

    /**
     * 邮箱
     */
    private String email;

    /**
     * 手机号
     */
    private String phone;

    /**
     * 角色
     */
    private String nickname;

    private String signature;

    private String avatarFileId;

    private String wecomUserId;

    private String deptId;

    private String role;

    /**
     * 状态（0:禁用, 1:启用）
     */
    private Integer status;

    /**
     * 创建时间
     */
    private LocalDateTime createTime;

    /**
     * 邀请注册加入的空间 ID（可选）
     */
    private String joinedSpaceId;

    /**
     * 邀请注册加入的空间名称（可选）
     */
    private String joinedSpaceName;

    /**
     * 是否待管理员审批（空间开启 require_approval 时为 true，账号 status=0）
     */
    private Boolean pendingApproval;
}
