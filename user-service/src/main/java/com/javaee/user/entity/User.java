package com.javaee.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * @description: 用户实体类
 */
@Data
@TableName("user")
public class User {
    // 用户ID
    @TableId(type = IdType.AUTO)
    private Long id;

    // 用户名
    private String username;

    // 密码
    private String password;

    // 邮箱
    private String email;

    // 手机号
    private String phone;

    // 角色
    private String nickname;

    private String signature;

    private String avatarFileId;

    private String role;

    // 所属部门 ID（支持企业部门级知识库权限隔离）
    private String deptId;

    // 企业微信成员 UserID（支持企微扫码免登、通讯录同步与离职联动停权）
    private String wecomUserId;

    // 企业微信成员状态（1=已激活, 2=已禁用, 4=未激活, 5=退出企业）
    private Integer wecomStatus;

    // 状态（0:禁用, 1:启用）
    private Integer status;

    // 创建时间
    private LocalDateTime createTime;

    // 更新时间
    private LocalDateTime updateTime;
}
