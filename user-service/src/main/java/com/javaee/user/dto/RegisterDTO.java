package com.javaee.user.dto;

import lombok.Data;

/**
 * @description: 注册请求DTO
 */
@Data
public class RegisterDTO {
    // 用户名
    private String username;

    // 密码
    private String password;

    // 邮箱
    private String email;

    // 手机号
    private String phone;

    // 邀请码（首个管理员之后的新用户注册必填，对应管理员生成的邀请链接 ?invite=<code>）
    private String inviteCode;

    // 企业主空间名称（仅首次初始化首位系统管理员时生效，可为空）
    private String spaceName;

    // 申请加入说明（空间开启审批模式时提交给管理员）
    private String joinMessage;
}
