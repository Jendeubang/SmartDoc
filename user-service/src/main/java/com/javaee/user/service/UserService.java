package com.javaee.user.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.javaee.user.dto.LoginDTO;
import com.javaee.user.dto.RegisterDTO;
import com.javaee.user.dto.UserProfileUpdateDTO;
import com.javaee.user.entity.User;
import com.javaee.user.vo.LoginVO;
import com.javaee.user.vo.UserDirectoryVO;
import com.javaee.user.vo.UserVO;
import com.javaee.user.vo.RefreshTokenVO;

import java.util.List;
import java.util.Map;

/**
 * @description: 用户服务
 */
public interface UserService extends IService<User> {
    /**
     * 获取当前注册策略（是否已初始化首个管理员、是否仅限邀请链接注册）
     */
    Map<String, Object> getRegistrationPolicy();

    /**
     * 用户登录
     * @param loginDTO 登录信息
     * @return 登录结果
     */
    LoginVO login(LoginDTO loginDTO);

    /**
     * 用户注册
     * @param registerDTO 注册信息
     * @return 用户信息
     */
    UserVO register(RegisterDTO registerDTO);

    /**
     * 根据用户名查询用户
     * @param username 用户名
     * @return 用户信息
     */
    User getUserByUsername(String username);

    /**
     * 根据ID查询用户
     * @param id 用户ID
     * @return 用户信息
     */
    UserVO getUserById(Long id);

    /**
     * 刷新令牌
     * @param refreshToken 刷新令牌
     * @return 新的访问令牌
     */
    RefreshTokenVO refreshToken(String refreshToken);

    void logout(String accessToken, String refreshToken);

    void forceLogout(Long operatorId, Long targetUserId);

    List<Map<String, Object>> listAdminAccounts(Long operatorId);

    Map<String, Object> updateAccountStatus(Long operatorId, Long targetUserId, int status);

    String requestPasswordReset(String account);

    void resetPassword(String token, String newPassword);

    UserVO updateProfile(Long userId, UserProfileUpdateDTO dto);

    List<UserDirectoryVO> searchDirectory(String keyword);
}
