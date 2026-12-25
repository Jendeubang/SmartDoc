package com.javaee.user.vo;

import lombok.Data;

/**
 * @description: 登录响应VO
 */
@Data
public class LoginVO {
    /**
     * 访问令牌
     */
    private String accessToken;

    /**
     * 刷新令牌
     */
    private String refreshToken;

    /**
     * 用户信息
     */
    private UserVO user;

    /**
     * 是否使用弱口令（如 123456），仅用于前端提示修改密码
     */
    private Boolean weakPassword;
}
