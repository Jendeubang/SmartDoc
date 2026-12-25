package com.javaee.user.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.javaee.common.constant.ErrorCodeEnum;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.utils.JwtUtils;
import com.javaee.common.utils.ValidateUtils;
import com.javaee.user.dto.LoginDTO;
import com.javaee.user.dto.RegisterDTO;
import com.javaee.user.dto.UserProfileUpdateDTO;
import com.javaee.user.entity.User;
import com.javaee.user.mapper.UserMapper;
import com.javaee.user.service.AuthSessionService;
import com.javaee.user.service.PasswordResetMailService;
import com.javaee.user.service.UserService;
import com.javaee.user.vo.LoginVO;
import com.javaee.user.vo.RefreshTokenVO;
import com.javaee.user.vo.UserDirectoryVO;
import com.javaee.user.vo.UserVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements UserService {
    private static final String INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final UserMapper userMapper;
    private final BCryptPasswordEncoder passwordEncoder;
    private final AuthSessionService sessions;
    private final StringRedisTemplate redis;
    private final PasswordResetMailService passwordResetMailService;
    private final SecureRandom secureRandom = new SecureRandom();

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Value("${security.password-reset.expose-token:false}")
    private boolean exposeResetToken;

    @Value("${smartdoc.auth.invite-only-register:true}")
    private boolean inviteOnlyRegister = true;

    public UserServiceImpl(UserMapper userMapper, BCryptPasswordEncoder passwordEncoder,
                           AuthSessionService sessions, StringRedisTemplate redis,
                           PasswordResetMailService passwordResetMailService) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.sessions = sessions;
        this.redis = redis;
        this.passwordResetMailService = passwordResetMailService;
    }

    @Override
    public Map<String, Object> getRegistrationPolicy() {
        int userCount = countAllUsers();
        boolean initialized = userCount > 0;
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("initialized", initialized);
        policy.put("firstUserBecomesAdmin", !initialized);
        policy.put("inviteOnly", initialized && inviteOnlyRegister);
        return policy;
    }

    @Override
    public LoginVO login(LoginDTO dto) {
        ValidateUtils.notEmpty(dto.getUsername(), "用户名不能为空");
        ValidateUtils.notEmpty(dto.getPassword(), "密码不能为空");
        String account = dto.getUsername().trim();
        String identity = account.toLowerCase();
        String failureKey = "auth:login-fail:" + identity;
        if (redis.hasKey("auth:login-lock:" + identity)) {
            throw new BusinessException("登录失败次数过多，请 15 分钟后重试");
        }
        User user = userMapper.selectByUsername(account);
        if (user == null || !passwordEncoder.matches(dto.getPassword(), user.getPassword())) {
            recordLoginFailure(identity, failureKey);
            throw new BusinessException("用户名或密码错误");
        }
        if (user.getStatus() == null || user.getStatus() == 0) {
            if (hasPendingJoinRequest(user.getId())) {
                throw new BusinessException("您的加入申请正在等待管理员审批，审批通过后即可登录");
            }
            throw new BusinessException(ErrorCodeEnum.PERMISSION_ERROR);
        }
        redis.delete(failureKey);
        LoginVO result = sessions.createSession(user);
        UserVO vo = new UserVO();
        BeanUtils.copyProperties(user, vo);
        result.setUser(vo);
        result.setWeakPassword(!isStrongPassword(dto.getPassword()));
        return result;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public UserVO register(RegisterDTO dto) {
        ValidateUtils.notEmpty(dto.getUsername(), "用户名不能为空");
        assertStrongPassword(dto.getPassword());
        ValidateUtils.email(dto.getEmail(), "邮箱格式不正确");
        ValidateUtils.phone(dto.getPhone(), "手机号格式不正确");
        if (userMapper.selectByUsername(dto.getUsername()) != null) throw new BusinessException(ErrorCodeEnum.USER_EXISTED);
        if (userMapper.selectByEmail(dto.getEmail()) != null) throw new BusinessException("邮箱已被注册");
        if (userMapper.selectByPhone(dto.getPhone()) != null) throw new BusinessException("手机号已被注册");

        // Isolated unit tests without JdbcTemplate keep direct USER registration behavior.
        if (jdbcTemplate == null) {
            User user = buildNewUser(dto, "USER", 1);
            save(user);
            UserVO vo = new UserVO();
            BeanUtils.copyProperties(user, vo);
            return vo;
        }

        int existingUsers = countAllUsers();
        if (existingUsers == 0) {
            // First creator on a fresh database automatically becomes Enterprise ADMIN
            // and initializes the primary enterprise space.
            User admin = buildNewUser(dto, "ADMIN", 1);
            save(admin);
            String spaceName = dto.getSpaceName() != null && !dto.getSpaceName().trim().isEmpty()
                    ? dto.getSpaceName().trim() : "企业默认空间";
            if (spaceName.length() > 128) {
                throw new BusinessException("企业空间名称不能超过 128 个字符");
            }
            initializePrimaryEnterpriseSpace(admin.getId(), spaceName);
            UserVO vo = new UserVO();
            BeanUtils.copyProperties(admin, vo);
            vo.setJoinedSpaceId("space-default");
            vo.setJoinedSpaceName(spaceName);
            vo.setPendingApproval(false);
            log.info("首位创建者 {} 已初始化为企业系统管理员并创建主空间 {}", admin.getUsername(), spaceName);
            return vo;
        }

        String rawInvite = dto.getInviteCode() == null ? "" : dto.getInviteCode().trim().toUpperCase(Locale.ROOT);
        if (inviteOnlyRegister && rawInvite.isEmpty()) {
            throw new BusinessException("当前已关闭公开注册，请通过管理员分享的邀请链接注册");
        }

        if (rawInvite.isEmpty()) {
            User user = buildNewUser(dto, "USER", 1);
            save(user);
            UserVO vo = new UserVO();
            BeanUtils.copyProperties(user, vo);
            return vo;
        }

        Map<String, Object> space = loadValidInviteSpace(rawInvite);
        String spaceId = String.valueOf(space.get("id"));
        String spaceName = String.valueOf(space.get("name"));
        boolean requireApproval = asBool(space.get("require_approval"));
        String defaultRole = normalizeMemberRole(space.get("default_member_role"));

        User user = buildNewUser(dto, "USER", requireApproval ? 0 : 1);
        save(user);

        if (requireApproval) {
            String reqId = "spj-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            String joinMsg = dto.getJoinMessage() == null ? null : dto.getJoinMessage().trim();
            if (joinMsg != null && joinMsg.length() > 500) {
                joinMsg = joinMsg.substring(0, 500);
            }
            jdbcTemplate.update("""
                    INSERT INTO kb_space_join_request
                      (id, space_id, user_id, status, requested_role, message)
                    VALUES (?, ?, ?, 'pending', ?, ?)
                    """, reqId, spaceId, user.getId(), defaultRole, joinMsg);
        } else {
            String memberId = "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbcTemplate.update("""
                    INSERT INTO kb_space_member (id, space_id, user_id, role)
                    VALUES (?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE role=VALUES(role), updated_at=NOW()
                    """, memberId, spaceId, user.getId(), defaultRole);
        }

        UserVO vo = new UserVO();
        BeanUtils.copyProperties(user, vo);
        vo.setJoinedSpaceId(spaceId);
        vo.setJoinedSpaceName(spaceName);
        vo.setPendingApproval(requireApproval);
        return vo;
    }

    private User buildNewUser(RegisterDTO dto, String role, int status) {
        User user = new User();
        user.setUsername(dto.getUsername().trim());
        user.setPassword(passwordEncoder.encode(dto.getPassword()));
        user.setEmail(dto.getEmail());
        user.setPhone(dto.getPhone());
        user.setRole(role);
        user.setStatus(status);
        user.setCreateTime(LocalDateTime.now());
        user.setUpdateTime(LocalDateTime.now());
        return user;
    }

    private int countAllUsers() {
        if (jdbcTemplate == null) return 0;
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `user`", Integer.class);
        return count == null ? 0 : count;
    }

    private boolean hasPendingJoinRequest(Long userId) {
        if (jdbcTemplate == null || userId == null) return false;
        try {
            Integer c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_space_join_request WHERE user_id=? AND status='pending'",
                    Integer.class, userId);
            return c != null && c > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void initializePrimaryEnterpriseSpace(Long adminUserId, String spaceName) {
        String inviteCode = generateInviteCode();
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(30);
        jdbcTemplate.update("""
                INSERT INTO kb_space
                  (id, name, description, owner_user_id, invite_code, invite_code_expires_at,
                   invite_code_validity_days, default_member_role, require_approval, member_limit, is_primary)
                VALUES ('space-default', ?, '由首位管理员创建的企业主知识空间，成员通过管理员邀请链接加入', ?, ?, ?, 30, 'viewer', 0, 0, 1)
                ON DUPLICATE KEY UPDATE
                  name = VALUES(name),
                  owner_user_id = COALESCE(owner_user_id, VALUES(owner_user_id)),
                  invite_code = COALESCE(invite_code, VALUES(invite_code)),
                  updated_at = NOW()
                """, spaceName, adminUserId, inviteCode, Timestamp.valueOf(expiresAt));
        String memberId = "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbcTemplate.update("""
                INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                VALUES (?, 'space-default', ?, 'admin')
                """, memberId, adminUserId);
        jdbcTemplate.update("""
                INSERT IGNORE INTO kb_space_share (id, knowledge_base_id, space_id, shared_by_user_id, permission)
                VALUES ('sps-default', 'default', 'space-default', ?, 'editor')
                """, adminUserId);
    }

    private Map<String, Object> loadValidInviteSpace(String inviteCode) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT id, name, invite_code_expires_at, default_member_role, require_approval, member_limit,
                       (SELECT COUNT(*) FROM kb_space_member m WHERE m.space_id = kb_space.id) AS member_count
                FROM kb_space
                WHERE UPPER(invite_code)=? AND deleted_at IS NULL
                LIMIT 1
                """, inviteCode);
        if (rows.isEmpty()) {
            throw new BusinessException("邀请链接无效或已失效，请联系管理员重新生成");
        }
        Map<String, Object> row = rows.get(0);
        Object rawExp = row.get("invite_code_expires_at");
        LocalDateTime expiresAt = null;
        if (rawExp instanceof Timestamp ts) {
            expiresAt = ts.toLocalDateTime();
        } else if (rawExp instanceof LocalDateTime ldt) {
            expiresAt = ldt;
        }
        if (expiresAt != null && expiresAt.isBefore(LocalDateTime.now())) {
            throw new BusinessException("该邀请链接已过期，请联系管理员重新生成");
        }
        int limit = row.get("member_limit") instanceof Number n ? n.intValue() : 0;
        int current = row.get("member_count") instanceof Number n ? n.intValue() : 0;
        if (limit > 0 && current >= limit) {
            throw new BusinessException("该空间成员人数已达上限");
        }
        return row;
    }

    private String generateInviteCode() {
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            sb.append(INVITE_ALPHABET.charAt(secureRandom.nextInt(INVITE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String normalizeMemberRole(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return "editor".equals(s) ? "editor" : "viewer";
    }

    private boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }

    @Override
    public User getUserByUsername(String username) {
        ValidateUtils.notEmpty(username, "用户名不能为空");
        return userMapper.selectByUsername(username);
    }

    @Override
    public UserVO getUserById(Long id) {
        ValidateUtils.notNull(id, "用户 ID 不能为空");
        User user = getById(id);
        if (user == null) throw new BusinessException(ErrorCodeEnum.USER_NOT_FOUND);
        UserVO vo = new UserVO(); BeanUtils.copyProperties(user, vo); return vo;
    }

    @Override
    public UserVO updateProfile(Long userId, UserProfileUpdateDTO dto) {
        User user = getById(userId);
        if (user == null) throw new BusinessException(ErrorCodeEnum.USER_NOT_FOUND);
        if (dto == null) dto = new UserProfileUpdateDTO();

        if (dto.getUsername() != null) {
            String newUsername = dto.getUsername().trim();
            if (!newUsername.isEmpty() && !newUsername.equals(user.getUsername())) {
                if (!newUsername.matches("^[A-Za-z0-9_\\-\\.\\u4e00-\\u9fa5]{2,64}$")) {
                    throw new BusinessException("用户名须为 2~64 位字母、数字、下划线或中文字符");
                }
                long dup = lambdaQuery().eq(User::getUsername, newUsername).ne(User::getId, userId).count();
                if (dup > 0) throw new BusinessException("该用户名已被其他账号占用");
                user.setUsername(newUsername);
            }
        }
        if (dto.getNickname() != null) {
            String nickname = dto.getNickname().trim();
            if (nickname.length() > 64) throw new BusinessException("显示昵称不能超过 64 个字符");
            user.setNickname(nickname.isEmpty() ? null : nickname);
        }
        if (dto.getEmail() != null) {
            String email = dto.getEmail().trim();
            if (!email.isEmpty()) {
                if (!email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$") || email.length() > 128) {
                    throw new BusinessException("邮箱格式不正确");
                }
                long dupEmail = lambdaQuery().eq(User::getEmail, email).ne(User::getId, userId).count();
                if (dupEmail > 0) throw new BusinessException("该邮箱已被其他账号绑定");
                user.setEmail(email);
            } else {
                user.setEmail(null);
            }
        }

        String signature = dto.getSignature() == null ? null : dto.getSignature().trim();
        String avatar = dto.getAvatarFileId() == null ? null : dto.getAvatarFileId().trim();
        if (signature != null && signature.length() > 160) throw new BusinessException("个性签名不能超过 160 个字符");
        if (avatar != null && avatar.length() > 128) throw new BusinessException("头像文件标识不合法");
        if (dto.getSignature() != null) {
            user.setSignature(signature == null || signature.isBlank() ? null : signature);
        }
        if (dto.getAvatarFileId() != null) {
            user.setAvatarFileId(avatar == null || avatar.isBlank() ? null : avatar);
        }
        user.setUpdateTime(LocalDateTime.now());
        updateById(user);
        UserVO vo = new UserVO(); BeanUtils.copyProperties(user, vo); return vo;
    }

    @Override
    public List<UserDirectoryVO> searchDirectory(String keyword) {
        return userMapper.searchDirectory(keyword == null ? "" : keyword);
    }

    @Override
    public RefreshTokenVO refreshToken(String refreshToken) {
        ValidateUtils.notEmpty(refreshToken, "刷新令牌不能为空");
        try {
            if (!JwtUtils.validateRefreshToken(refreshToken)) throw new BusinessException(ErrorCodeEnum.TOKEN_ERROR);
            User user = getById(JwtUtils.getUserId(refreshToken));
            if (user == null || user.getStatus() == 0) throw new BusinessException(ErrorCodeEnum.USER_NOT_FOUND);
            return sessions.rotate(user, refreshToken);
        } catch (BusinessException e) { throw e; }
        catch (Exception e) { throw new BusinessException(ErrorCodeEnum.TOKEN_ERROR); }
    }

    @Override
    public void logout(String accessToken, String refreshToken) { sessions.logout(accessToken, refreshToken); }

    @Override
    public void forceLogout(Long operatorId, Long targetUserId) {
        assertAdminOperator(operatorId);
        sessions.revokeAll(targetUserId);
    }

    @Override
    public List<Map<String, Object>> listAdminAccounts(Long operatorId) {
        assertAdminOperator(operatorId);
        List<User> all = list();
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (User u : all) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", u.getId());
            row.put("username", u.getUsername());
            row.put("nickname", u.getNickname());
            row.put("email", u.getEmail());
            row.put("role", u.getRole());
            row.put("status", u.getStatus());
            row.put("deptId", u.getDeptId());
            row.put("wecomUserId", u.getWecomUserId());
            row.put("activeSessions", sessions.activeSessionCount(u.getId()));
            row.put("createTime", u.getCreateTime());
            out.add(row);
        }
        return out;
    }

    @Override
    public Map<String, Object> updateAccountStatus(Long operatorId, Long targetUserId, int status) {
        assertAdminOperator(operatorId);
        if (status != 0 && status != 1) {
            throw new BusinessException("账号状态仅支持 0（停用）或 1（启用）");
        }
        if (status == 0 && operatorId.equals(targetUserId)) {
            throw new BusinessException("不能停用当前正在操作的管理员账号");
        }
        User target = getById(targetUserId);
        if (target == null) {
            throw new BusinessException(ErrorCodeEnum.USER_NOT_FOUND);
        }
        target.setStatus(status);
        target.setUpdateTime(LocalDateTime.now());
        updateById(target);
        if (status == 0) {
            sessions.revokeAll(targetUserId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", target.getId());
        out.put("username", target.getUsername());
        out.put("status", status);
        out.put("sessionsRevoked", status == 0);
        return out;
    }

    private void assertAdminOperator(Long operatorId) {
        User operator = getById(operatorId);
        if (operator == null || !"ADMIN".equalsIgnoreCase(operator.getRole())) {
            throw new BusinessException("仅平台管理员可执行此操作");
        }
    }

    @Override
    public String requestPasswordReset(String account) {
        ValidateUtils.notEmpty(account, "账号或邮箱不能为空");
        User user = userMapper.selectByAccount(account.trim());
        if (user == null) return null;
        byte[] random = new byte[32]; secureRandom.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        redis.opsForValue().set("auth:password-reset:" + JwtUtils.sha256(token), String.valueOf(user.getId()), Duration.ofMinutes(15));
        passwordResetMailService.send(user.getEmail(), token);
        log.info("Password reset requested for userId={}", user.getId());
        return exposeResetToken ? token : null;
    }

    @Override
    public void resetPassword(String token, String newPassword) {
        ValidateUtils.notEmpty(token, "重置令牌不能为空");
        assertStrongPassword(newPassword);
        String userId = redis.opsForValue().getAndDelete("auth:password-reset:" + JwtUtils.sha256(token));
        if (userId == null) throw new BusinessException("重置链接无效或已过期");
        User user = getById(Long.valueOf(userId));
        if (user == null) throw new BusinessException(ErrorCodeEnum.USER_NOT_FOUND);
        user.setPassword(passwordEncoder.encode(newPassword));
        user.setUpdateTime(LocalDateTime.now());
        updateById(user);
        sessions.revokeAll(user.getId());
    }

    private void recordLoginFailure(String identity, String failureKey) {
        Long failures = redis.opsForValue().increment(failureKey);
        redis.expire(failureKey, Duration.ofMinutes(15));
        if (failures != null && failures >= 5) {
            redis.opsForValue().set("auth:login-lock:" + identity, "locked", Duration.ofMinutes(15));
            redis.delete(failureKey);
        }
    }

    public static boolean isStrongPassword(String password) {
        if (password == null || password.isEmpty()) return false;
        return password.length() >= 10 && password.length() <= 72
                && password.matches(".*[A-Z].*")
                && password.matches(".*[a-z].*")
                && password.matches(".*\\d.*")
                && password.matches(".*[^A-Za-z0-9].*");
    }

    private void assertStrongPassword(String password) {
        ValidateUtils.notEmpty(password, "密码不能为空");
        if (!isStrongPassword(password)) {
            throw new BusinessException("密码需为 10-72 位，并包含大写字母、小写字母、数字和特殊字符");
        }
    }
}
