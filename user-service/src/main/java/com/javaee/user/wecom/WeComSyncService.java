package com.javaee.user.wecom;

import com.javaee.common.exception.BusinessException;
import com.javaee.user.service.AuthSessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Manages WeCom integration configuration, enterprise directory synchronization,
 * manual/auto user binding, and offboarding auto-disable with immediate session revocation.
 */
@Service
public class WeComSyncService {
    private static final Logger log = LoggerFactory.getLogger(WeComSyncService.class);

    private final JdbcTemplate jdbc;
    private final WeComClient client;
    private final AuthSessionService authSessions;
    private final PasswordEncoder passwordEncoder;

    public WeComSyncService(JdbcTemplate jdbc,
                            WeComClient client,
                            AuthSessionService authSessions,
                            PasswordEncoder passwordEncoder) {
        this.jdbc = jdbc;
        this.client = client;
        this.authSessions = authSessions;
        this.passwordEncoder = passwordEncoder;
    }

    public Map<String, Object> getPublicStatus() {
        Map<String, Object> raw = loadRawConfig();
        boolean enabled = asBool(raw.get("enabled"));
        String corpId = str(raw.get("corp_id"));
        String agentId = str(raw.get("agent_id"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("qrAvailable", enabled && !corpId.isEmpty() && !agentId.isEmpty());
        out.put("corpIdConfigured", !corpId.isEmpty());
        return out;
    }

    public Map<String, Object> getAdminConfig() {
        Map<String, Object> raw = loadRawConfig();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", asBool(raw.get("enabled")));
        out.put("corpId", str(raw.get("corp_id")));
        out.put("agentId", str(raw.get("agent_id")));
        out.put("corpSecretConfigured", !str(raw.get("corp_secret")).isEmpty());
        out.put("corpSecretMasked", maskSecret(str(raw.get("corp_secret"))));
        out.put("callbackTokenConfigured", !str(raw.get("callback_token")).isEmpty());
        out.put("encodingAesKeyConfigured", !str(raw.get("encoding_aes_key")).isEmpty());
        out.put("apiBaseUrl", strOr(raw.get("api_base_url"), "https://qyapi.weixin.qq.com"));
        out.put("defaultKbId", strOr(raw.get("default_kb_id"), "default"));
        out.put("oauthRedirectUri", str(raw.get("oauth_redirect_uri")));
        String webhook = str(raw.get("group_webhook_url"));
        out.put("groupWebhookConfigured", !webhook.isEmpty());
        out.put("groupWebhookUrlMasked", maskWebhookUrl(webhook));
        out.put("aibotEnabled", asBool(raw.get("aibot_enabled")));
        out.put("aibotId", str(raw.get("aibot_id")));
        String aibotSecret = str(raw.get("aibot_secret"));
        out.put("aibotSecretConfigured", !aibotSecret.isEmpty());
        out.put("aibotSecretMasked", maskSecret(aibotSecret));
        out.put("autoCreateUser", asBool(raw.get("auto_create_user")));
        out.put("autoSyncSpace", !raw.containsKey("auto_sync_space") || asBool(raw.get("auto_sync_space")));
        out.put("syncCronEnabled", asBool(raw.get("sync_cron_enabled")));
        out.put("updatedAt", raw.get("updated_at"));
        return out;
    }

    public Map<String, Object> loadRawConfig() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wecom_config WHERE id=1");
            if (!rows.isEmpty()) return rows.get(0);
        } catch (Exception ignored) { }
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("enabled", 0);
        defaults.put("api_base_url", "https://qyapi.weixin.qq.com");
        defaults.put("default_kb_id", "default");
        defaults.put("auto_create_user", 1);
        defaults.put("auto_sync_space", 1);
        defaults.put("sync_cron_enabled", 0);
        return defaults;
    }

    public Map<String, Object> updateConfig(Map<String, Object> body, Long actorUserId) {
        Map<String, Object> cur = loadRawConfig();
        boolean enabled = body.containsKey("enabled") ? asBool(body.get("enabled")) : asBool(cur.get("enabled"));
        String corpId = body.containsKey("corpId") ? str(body.get("corpId")) : str(cur.get("corp_id"));
        String agentId = body.containsKey("agentId") ? str(body.get("agentId")) : str(cur.get("agent_id"));
        String corpSecret = keepOrReplace(body, "corpSecret", str(cur.get("corp_secret")));
        String callbackToken = keepOrReplace(body, "callbackToken", str(cur.get("callback_token")));
        String encodingAesKey = keepOrReplace(body, "encodingAesKey", str(cur.get("encoding_aes_key")));
        if (!encodingAesKey.isEmpty() && encodingAesKey.length() != 43) {
            throw new BusinessException("EncodingAESKey 必须为 43 位字符");
        }
        String apiBaseUrl = body.containsKey("apiBaseUrl")
                ? strOr(body.get("apiBaseUrl"), "https://qyapi.weixin.qq.com")
                : strOr(cur.get("api_base_url"), "https://qyapi.weixin.qq.com");
        String defaultKbId = body.containsKey("defaultKbId")
                ? strOr(body.get("defaultKbId"), "default")
                : strOr(cur.get("default_kb_id"), "default");
        String redirectUri = body.containsKey("oauthRedirectUri")
                ? str(body.get("oauthRedirectUri"))
                : str(cur.get("oauth_redirect_uri"));
        String groupWebhookUrl = asBool(body.get("clearGroupWebhook"))
                ? ""
                : keepOrReplace(body, "groupWebhookUrl", str(cur.get("group_webhook_url")));
        if (!groupWebhookUrl.isEmpty()
                && !groupWebhookUrl.startsWith("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=")) {
            throw new BusinessException("企微群机器人 Webhook 必须以 https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key= 开头");
        }
        boolean aibotEnabled = body.containsKey("aibotEnabled")
                ? asBool(body.get("aibotEnabled"))
                : asBool(cur.get("aibot_enabled"));
        String aibotId = body.containsKey("aibotId")
                ? str(body.get("aibotId"))
                : str(cur.get("aibot_id"));
        String aibotSecret = asBool(body.get("clearAibotSecret"))
                ? ""
                : keepOrReplace(body, "aibotSecret", str(cur.get("aibot_secret")));
        boolean autoCreate = body.containsKey("autoCreateUser")
                ? asBool(body.get("autoCreateUser"))
                : asBool(cur.get("auto_create_user"));
        boolean autoSyncSpace = body.containsKey("autoSyncSpace")
                ? asBool(body.get("autoSyncSpace"))
                : (!cur.containsKey("auto_sync_space") || asBool(cur.get("auto_sync_space")));
        boolean syncCron = body.containsKey("syncCronEnabled")
                ? asBool(body.get("syncCronEnabled"))
                : asBool(cur.get("sync_cron_enabled"));

        jdbc.update("""
                INSERT INTO wecom_config
                  (id, enabled, corp_id, agent_id, corp_secret, callback_token, encoding_aes_key,
                   api_base_url, default_kb_id, oauth_redirect_uri, group_webhook_url,
                   aibot_enabled, aibot_id, aibot_secret,
                   auto_create_user, auto_sync_space, sync_cron_enabled, updated_by)
                VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE enabled=VALUES(enabled), corp_id=VALUES(corp_id), agent_id=VALUES(agent_id),
                  corp_secret=VALUES(corp_secret), callback_token=VALUES(callback_token),
                  encoding_aes_key=VALUES(encoding_aes_key), api_base_url=VALUES(api_base_url),
                  default_kb_id=VALUES(default_kb_id), oauth_redirect_uri=VALUES(oauth_redirect_uri),
                  group_webhook_url=VALUES(group_webhook_url),
                  aibot_enabled=VALUES(aibot_enabled), aibot_id=VALUES(aibot_id), aibot_secret=VALUES(aibot_secret),
                  auto_create_user=VALUES(auto_create_user), auto_sync_space=VALUES(auto_sync_space),
                  sync_cron_enabled=VALUES(sync_cron_enabled),
                  updated_by=VALUES(updated_by), updated_at=NOW()
                """, enabled ? 1 : 0, nullIfBlank(corpId), nullIfBlank(agentId), nullIfBlank(corpSecret),
                nullIfBlank(callbackToken), nullIfBlank(encodingAesKey), apiBaseUrl, defaultKbId,
                nullIfBlank(redirectUri), nullIfBlank(groupWebhookUrl),
                aibotEnabled ? 1 : 0, nullIfBlank(aibotId), nullIfBlank(aibotSecret),
                autoCreate ? 1 : 0, autoSyncSpace ? 1 : 0, syncCron ? 1 : 0, actorUserId);
        return getAdminConfig();
    }

    @Scheduled(cron = "${wecom.sync.cron:0 */30 * * * ?}")
    public void scheduledSync() {
        Map<String, Object> cfg = loadRawConfig();
        if (!asBool(cfg.get("enabled")) || !asBool(cfg.get("sync_cron_enabled"))) {
            return;
        }
        try {
            syncFromWeCom("scheduled");
        } catch (Exception e) {
            log.warn("企业微信定时通讯录同步失败: {}", e.getMessage());
        }
    }

    public Map<String, Object> syncFromWeCom(String syncType) {
        Map<String, Object> cfg = loadRawConfig();
        String apiBase = strOr(cfg.get("api_base_url"), "https://qyapi.weixin.qq.com");
        String corpId = str(cfg.get("corp_id"));
        String corpSecret = str(cfg.get("corp_secret"));
        if (corpId.isEmpty() || corpSecret.isEmpty()) {
            throw new BusinessException("请先在企业微信配置中填写 CorpID 与 CorpSecret");
        }
        try {
            List<WeComClient.WeComDept> depts = client.listDepartments(apiBase, corpId, corpSecret);
            List<WeComClient.WeComMember> members = fetchAllVisibleDepartmentMembers(apiBase, corpId, corpSecret, depts);
            return applyDirectorySnapshot(depts, members, syncType, asBool(cfg.get("auto_create_user")));
        } catch (Exception e) {
            recordSyncLog(syncType, "failed", 0, 0, 0, 0, e.getMessage());
            throw e instanceof BusinessException be ? be : new BusinessException("企微通讯录同步失败: " + e.getMessage());
        }
    }

    /**
     * When a self-built app's visible scope contains multiple sibling departments (e.g. dept 2 & dept 3
     * without root dept 1), fetch members from EVERY top-level visible department and deduplicate by userId.
     */
    List<WeComClient.WeComMember> fetchAllVisibleDepartmentMembers(String apiBase, String corpId,
                                                                   String corpSecret,
                                                                   List<WeComClient.WeComDept> depts) {
        if (depts == null || depts.isEmpty()) {
            return client.listDepartmentUsers(apiBase, corpId, corpSecret, 1L);
        }
        Set<Long> allDeptIds = new HashSet<>();
        for (WeComClient.WeComDept d : depts) {
            allDeptIds.add(d.id());
        }
        List<Long> topLevelDeptIds = depts.stream()
                .filter(d -> !allDeptIds.contains(d.parentId()))
                .map(WeComClient.WeComDept::id)
                .distinct()
                .toList();
        if (topLevelDeptIds.isEmpty()) {
            topLevelDeptIds = List.of(depts.stream().mapToLong(WeComClient.WeComDept::id).min().orElse(1L));
        }
        Map<String, WeComClient.WeComMember> deduped = new LinkedHashMap<>();
        for (Long deptId : topLevelDeptIds) {
            List<WeComClient.WeComMember> batch = client.listDepartmentUsers(apiBase, corpId, corpSecret, deptId);
            for (WeComClient.WeComMember m : batch) {
                if (m.userId() != null && !m.userId().isBlank()) {
                    deduped.merge(m.userId(), m, (existing, incoming) -> {
                        List<Long> combined = new ArrayList<>(existing.effectiveDeptIds());
                        for (Long d : incoming.effectiveDeptIds()) {
                            if (!combined.contains(d)) combined.add(d);
                        }
                        long primary = existing.primaryDeptId() > 0 ? existing.primaryDeptId() : incoming.primaryDeptId();
                        return new WeComClient.WeComMember(
                                existing.userId(),
                                existing.name().isBlank() ? incoming.name() : existing.name(),
                                existing.email().isBlank() ? incoming.email() : existing.email(),
                                existing.mobile().isBlank() ? incoming.mobile() : existing.mobile(),
                                primary,
                                combined,
                                existing.status()
                        );
                    });
                }
            }
        }
        return new ArrayList<>(deduped.values());
    }

    /**
     * Core deterministic directory reconciliation + offboarding auto-disable engine.
     * Used by both live WeCom API sync and admin simulation / regression tests.
     */
    @Transactional
    public Map<String, Object> applyDirectorySnapshot(List<WeComClient.WeComDept> depts,
                                                      List<WeComClient.WeComMember> members,
                                                      String syncType,
                                                      boolean autoCreateUsers) {
        Map<String, Object> cfg = loadRawConfig();
        boolean autoSyncSpace = !cfg.containsKey("auto_sync_space") || asBool(cfg.get("auto_sync_space"));
        Long primaryAdminId = findPrimaryAdminId();

        Map<Long, String> wecomDeptToLocalId = new HashMap<>();
        for (WeComClient.WeComDept d : depts) {
            String localId = "wecom-dept-" + d.id();
            wecomDeptToLocalId.put(d.id(), localId);
        }
        int syncedSpaces = 0;
        for (WeComClient.WeComDept d : depts) {
            String localId = wecomDeptToLocalId.get(d.id());
            String parentLocalId = d.parentId() > 0 ? wecomDeptToLocalId.get(d.parentId()) : null;
            jdbc.update("""
                    INSERT INTO sys_department (id, name, parent_id, wecom_dept_id, sort_order, status)
                    VALUES (?, ?, ?, ?, ?, 1)
                    ON DUPLICATE KEY UPDATE name=VALUES(name), parent_id=VALUES(parent_id),
                      sort_order=VALUES(sort_order), status=1, updated_at=NOW()
                    """, localId, d.name(), parentLocalId, d.id(), d.sortOrder());
            if (autoSyncSpace && upsertWeComDepartmentSpace(d, primaryAdminId)) {
                syncedSpaces++;
            }
        }

        int createdUsers = 0;
        int disabledUsers = 0;
        int revokedSpaceMemberships = 0;
        Set<String> activeWeComIds = new HashSet<>();

        for (WeComClient.WeComMember m : members) {
            if (m.userId() == null || m.userId().isBlank()) continue;
            String deptLocalId = m.primaryDeptId() > 0 ? wecomDeptToLocalId.get(m.primaryDeptId()) : null;
            Long localUserId = findLocalUserId(m);

            if (m.isActive()) {
                activeWeComIds.add(m.userId());
                if (localUserId == null && autoCreateUsers) {
                    String username = uniqueUsername(m.userId());
                    String randomPwd = passwordEncoder.encode("Wc#" + UUID.randomUUID().toString().replace("-", "").substring(0, 14));
                    String email = (m.email() == null || m.email().isBlank()) ? (username + "@wecom.local") : m.email();
                    jdbc.update("""
                            INSERT INTO `user` (username, password, email, phone, nickname, role, dept_id, wecom_user_id, wecom_status, status, create_time, update_time)
                            VALUES (?, ?, ?, ?, ?, 'user', ?, ?, ?, 1, NOW(), NOW())
                            """, username, randomPwd, email, nullIfBlank(m.mobile()),
                            (m.name() == null || m.name().isBlank()) ? m.userId() : m.name(),
                            deptLocalId, m.userId(), m.status());
                    createdUsers++;
                    localUserId = findLocalUserId(m);
                } else if (localUserId != null) {
                    jdbc.update("""
                            UPDATE `user` SET wecom_user_id=?, dept_id=COALESCE(?, dept_id),
                              nickname=COALESCE(NULLIF(?, ''), nickname), wecom_status=?, status=1, update_time=NOW()
                            WHERE id=?
                            """, m.userId(), deptLocalId, m.name(), m.status(), localUserId);
                }
                if (autoSyncSpace && localUserId != null) {
                    syncActiveUserDepartmentSpaces(localUserId, m.effectiveDeptIds());
                }
            } else if (localUserId != null) {
                // Explicitly disabled/departed in WeCom -> disable locally, revoke spaces & JWT sessions immediately.
                revokedSpaceMemberships += disableAndRevokeUser(localUserId, m.status());
                disabledUsers++;
            }
        }

        // Offboarding detection: any previously bound WeCom user missing from active snapshot is disabled & revoked.
        List<Map<String, Object>> boundUsers = jdbc.queryForList(
                "SELECT id, wecom_user_id FROM `user` WHERE wecom_user_id IS NOT NULL AND wecom_user_id <> '' AND status = 1");
        for (Map<String, Object> row : boundUsers) {
            String boundWeComId = String.valueOf(row.get("wecom_user_id"));
            if (!activeWeComIds.contains(boundWeComId)) {
                Long localId = ((Number) row.get("id")).longValue();
                revokedSpaceMemberships += disableAndRevokeUser(localId, 5);
                disabledUsers++;
            }
        }

        String summary = String.format("同步完成：部门 %d 个，映射空间 %d 个，成员 %d 人，新建 %d 人，离职/停权 %d 人（回收空间权限 %d 条）",
                depts.size(), syncedSpaces, members.size(), createdUsers, disabledUsers, revokedSpaceMemberships);
        recordSyncLog(syncType, "success", depts.size(), members.size(), createdUsers, disabledUsers, summary);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.put("deptCount", depts.size());
        result.put("syncedSpaces", syncedSpaces);
        result.put("userCount", members.size());
        result.put("createdUsers", createdUsers);
        result.put("disabledUsers", disabledUsers);
        result.put("revokedSpaceMemberships", revokedSpaceMemberships);
        result.put("message", summary);
        return result;
    }

    /**
     * Offboarding / disable instant dual revocation:
     * 1) Marks local account disabled
     * 2) Deletes ALL kb_space_member rows and rejects pending kb_space_join_request rows
     * 3) Revokes all active JWT/refresh sessions immediately
     */
    public int disableAndRevokeUser(Long userId, int wecomStatus) {
        jdbc.update("UPDATE `user` SET status=0, wecom_status=?, update_time=NOW() WHERE id=?", wecomStatus, userId);
        int removedSpaces = 0;
        try {
            removedSpaces = jdbc.update("DELETE FROM kb_space_member WHERE user_id=?", userId);
            jdbc.update("""
                    UPDATE kb_space_join_request
                    SET status='rejected', review_message='企微离职/停用自动撤回', reviewed_at=NOW(), updated_at=NOW()
                    WHERE user_id=? AND status='pending'
                    """, userId);
        } catch (Exception e) {
            log.warn("离职回收空间权限跳过: userId={}, error={}", userId, e.getMessage());
        }
        if (authSessions != null) {
            try {
                authSessions.revokeAll(userId);
            } catch (Exception e) {
                log.warn("离职停权吊销会话失败: userId={}, error={}", userId, e.getMessage());
            }
        }
        return removedSpaces;
    }

    /**
     * Ensures an active WeCom SSO user is enrolled in their mapped department space (and primary space if present).
     */
    public void ensureUserSpaceMembership(Long userId, String deptId, String role) {
        if (userId == null) return;
        String memberRole = "ADMIN".equalsIgnoreCase(role) ? "admin" : "viewer";
        try {
            if (deptId != null && deptId.startsWith("wecom-dept-")) {
                String suffix = deptId.substring("wecom-dept-".length());
                String deptSpaceId = "space-wecom-" + suffix;
                Integer exists = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM kb_space WHERE id=? AND deleted_at IS NULL", Integer.class, deptSpaceId);
                if (exists != null && exists > 0) {
                    jdbc.update("""
                            INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                            VALUES (?, ?, ?, ?)
                            """, "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                            deptSpaceId, userId, memberRole);
                }
            }
            Integer defaultExists = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_space WHERE id='space-default' AND deleted_at IS NULL", Integer.class);
            if (defaultExists != null && defaultExists > 0) {
                jdbc.update("""
                        INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                        VALUES (?, 'space-default', ?, ?)
                        """, "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        userId, memberRole);
            }
        } catch (Exception e) {
            log.debug("企微登录同步默认空间归属跳过: userId={}, error={}", userId, e.getMessage());
        }
    }

    private boolean upsertWeComDepartmentSpace(WeComClient.WeComDept dept, Long ownerUserId) {
        try {
            String spaceId = "space-wecom-" + dept.id();
            String spaceName = dept.name().endsWith("空间") ? dept.name() : (dept.name() + "空间");
            String inviteCode = ("WC" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)).toUpperCase();
            jdbc.update("""
                    INSERT INTO kb_space
                      (id, name, description, owner_user_id, wecom_dept_id, invite_code, invite_code_expires_at,
                       invite_code_validity_days, default_member_role, require_approval, member_limit, is_primary)
                    VALUES (?, ?, '由企业微信通讯录自动同步映射的部门知识空间', ?, ?, ?, DATE_ADD(NOW(), INTERVAL 30 DAY),
                            30, 'viewer', 0, 0, 0)
                    ON DUPLICATE KEY UPDATE
                      name=VALUES(name), wecom_dept_id=VALUES(wecom_dept_id), deleted_at=NULL, updated_at=NOW()
                    """, spaceId, spaceName, ownerUserId, dept.id(), inviteCode);
            if (ownerUserId != null) {
                jdbc.update("""
                        INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                        VALUES (?, ?, ?, 'admin')
                        """, "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        spaceId, ownerUserId);
            }
            return true;
        } catch (Exception e) {
            log.warn("映射企微部门空间失败: dept={}, error={}", dept.name(), e.getMessage());
            return false;
        }
    }

    private void syncActiveUserDepartmentSpaces(Long userId, List<Long> deptIds) {
        try {
            List<String> targetSpaceIds = new ArrayList<>();
            if (deptIds != null) {
                for (Long deptId : deptIds) {
                    if (deptId != null && deptId > 0) {
                        String sid = "space-wecom-" + deptId;
                        if (!targetSpaceIds.contains(sid)) targetSpaceIds.add(sid);
                    }
                }
            }
            if (!targetSpaceIds.isEmpty()) {
                // Remove ONLY stale WeCom department space memberships no longer in user's multi-dept list
                String placeholders = String.join(",", java.util.Collections.nCopies(targetSpaceIds.size(), "?"));
                Object[] params = new Object[1 + targetSpaceIds.size()];
                params[0] = userId;
                for (int i = 0; i < targetSpaceIds.size(); i++) {
                    params[i + 1] = targetSpaceIds.get(i);
                }
                jdbc.update("DELETE FROM kb_space_member WHERE user_id=? AND space_id LIKE 'space-wecom-%' AND space_id NOT IN (" + placeholders + ")", params);
                for (String targetSpaceId : targetSpaceIds) {
                    jdbc.update("""
                            INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                            VALUES (?, ?, ?, 'viewer')
                            """, "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                            targetSpaceId, userId);
                }
            }
            Integer defaultExists = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_space WHERE id='space-default' AND deleted_at IS NULL", Integer.class);
            if (defaultExists != null && defaultExists > 0) {
                jdbc.update("""
                        INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                        VALUES (?, 'space-default', ?, 'viewer')
                        """, "spm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16), userId);
            }
        } catch (Exception e) {
            log.warn("同步用户企微多部门空间成员失败: userId={}, error={}", userId, e.getMessage());
        }
    }

    private Long findPrimaryAdminId() {
        try {
            List<Long> admins = jdbc.query(
                    "SELECT id FROM `user` WHERE LOWER(role)='admin' AND status=1 ORDER BY id ASC LIMIT 1",
                    (rs, n) -> rs.getLong("id"));
            return admins.isEmpty() ? null : admins.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    public void bindUserWeComId(Long userId, String wecomUserId) {
        String clean = wecomUserId == null ? "" : wecomUserId.trim();
        int updated = jdbc.update("UPDATE `user` SET wecom_user_id=?, update_time=NOW() WHERE id=?",
                clean.isEmpty() ? null : clean, userId);
        if (updated == 0) throw new BusinessException("用户不存在");
    }

    public List<Map<String, Object>> listSyncLogs(int limit) {
        int safe = Math.max(1, Math.min(limit, 100));
        return jdbc.query("""
                SELECT id, sync_type AS syncType, status, dept_count AS deptCount, user_count AS userCount,
                       created_users AS createdUsers, disabled_users AS disabledUsers, message, created_at AS createdAt
                FROM wecom_sync_log ORDER BY id DESC LIMIT ?
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            row.put("syncType", rs.getString("syncType"));
            row.put("status", rs.getString("status"));
            row.put("deptCount", rs.getInt("deptCount"));
            row.put("userCount", rs.getInt("userCount"));
            row.put("createdUsers", rs.getInt("createdUsers"));
            row.put("disabledUsers", rs.getInt("disabledUsers"));
            row.put("message", rs.getString("message"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            return row;
        }, safe);
    }

    /**
     * Item 10: 企微控制台连通性一键自检（检测基础配置、实时 AccessToken/可信IP、回调加解密、群机器人 Webhook、部门空间映射）。
     */
    public Map<String, Object> runDiagnostics() {
        long start = System.currentTimeMillis();
        Map<String, Object> cfg = loadRawConfig();
        boolean enabled = asBool(cfg.get("enabled"));
        String corpId = str(cfg.get("corp_id"));
        String agentId = str(cfg.get("agent_id"));
        String corpSecret = str(cfg.get("corp_secret"));
        String apiBase = strOr(cfg.get("api_base_url"), "https://qyapi.weixin.qq.com");
        String callbackToken = str(cfg.get("callback_token"));
        String aesKey = str(cfg.get("encoding_aes_key"));
        boolean aibotEnabled = asBool(cfg.get("aibot_enabled"));
        String aibotId = str(cfg.get("aibot_id"));
        String aibotSecret = str(cfg.get("aibot_secret"));

        List<Map<String, Object>> checks = new ArrayList<>();
        boolean hasError = false;
        boolean hasWarn = false;

        // 1. 基础凭证配置
        if (enabled && !corpId.isEmpty() && !agentId.isEmpty() && !corpSecret.isEmpty()) {
            checks.add(diagItem("config", "企微应用基础凭证", "ok",
                    "已启用 · CorpID=" + corpId + " · AgentID=" + agentId));
        } else if (!corpId.isEmpty() || !corpSecret.isEmpty()) {
            hasWarn = true;
            checks.add(diagItem("config", "企微应用基础凭证", "warn",
                    !enabled ? "凭证已填写但总开关尚未开启" : "CorpID / AgentID / Secret 配置不完整"));
        } else {
            hasWarn = true;
            checks.add(diagItem("config", "企微应用基础凭证", "warn", "尚未配置企微自建应用凭证（可先使用群机器人或沙箱联调）"));
        }

        // 2. 实时 AccessToken 与企业可信 IP 检测
        if (!corpId.isEmpty() && !corpSecret.isEmpty()) {
            try {
                String token = client.getAccessToken(apiBase, corpId, corpSecret);
                checks.add(diagItem("access_token", "AccessToken 与可信 IP 连通性", "ok",
                        "接口连通正常（Token=" + maskSecret(token) + "）"));
            } catch (Exception e) {
                hasError = true;
                String msg = e.getMessage() == null ? "调用企微 gettoken 失败" : e.getMessage();
                if (msg.contains("60020")) {
                    msg += "（请将本机出口公网 IP 加入企微应用「企业可信IP」白名单）";
                }
                checks.add(diagItem("access_token", "AccessToken 与可信 IP 连通性", "error", msg));
            }
        } else {
            checks.add(diagItem("access_token", "AccessToken 与可信 IP 连通性", "warn", "未配置 CorpID / Secret，跳过实时拉取"));
        }

        // 3. 接收消息回调加解密
        if (!callbackToken.isEmpty() && aesKey.length() == 43) {
            checks.add(diagItem("callback_crypto", "机器人回调加解密（AES-256-CBC）", "ok",
                    "Token 与 43 位 EncodingAESKey 均已配置，可响应 /api/ai/wecom/callback"));
        } else {
            hasWarn = true;
            checks.add(diagItem("callback_crypto", "机器人回调加解密（AES-256-CBC）", "warn",
                    "未配置公网回调 Token/AESKey（无域名时可使用下方仿真台与群机器人 Webhook）"));
        }

        // 4. 智能机器人长连接通道（免域名 / 免可信 IP）
        if (aibotEnabled && !aibotId.isEmpty() && !aibotSecret.isEmpty()) {
            checks.add(diagItem("aibot_ws", "智能机器人长连接通道", "ok",
                    "已启用免域名 WebSocket 长连接 · BotID=" + aibotId));
        } else if (!aibotId.isEmpty()) {
            hasWarn = true;
            checks.add(diagItem("aibot_ws", "智能机器人长连接通道", "warn",
                    !aibotEnabled ? "已填写 Bot ID 但长连接开关未开启" : "请补全智能机器人 Secret 并点击建立长连接"));
        } else {
            hasWarn = true;
            checks.add(diagItem("aibot_ws", "智能机器人长连接通道", "warn",
                    "未配置智能机器人 Bot ID / Secret"));
        }

        // 5. 组织部门与成员权限联动计数
        int deptCount = countSafe("SELECT COUNT(*) FROM sys_department WHERE wecom_dept_id IS NOT NULL AND status=1");
        int boundUsers = countSafe("SELECT COUNT(*) FROM `user` WHERE wecom_user_id IS NOT NULL AND wecom_user_id <> '' AND status=1");
        if (deptCount > 0 || boundUsers > 0) {
            checks.add(diagItem("dept_space", "通讯录与部门权限联动状态", "ok",
                    String.format("已同步企微部门 %d 个 · 在职绑定成员 %d 人", deptCount, boundUsers)));
        } else {
            hasWarn = true;
            checks.add(diagItem("dept_space", "通讯录与部门权限联动状态", "warn",
                    "尚未同步企微部门或绑定成员，可点击「立即同步通讯录」"));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("overall", hasError ? "error" : (hasWarn ? "degraded" : "healthy"));
        out.put("latencyMs", System.currentTimeMillis() - start);
        out.put("checkedAt", java.time.LocalDateTime.now().toString());
        out.put("checks", checks);
        return out;
    }

    private Map<String, Object> diagItem(String key, String label, String status, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("status", status);
        m.put("detail", detail);
        return m;
    }

    private int countSafe(String sql) {
        try {
            Integer c = jdbc.queryForObject(sql, Integer.class);
            return c == null ? 0 : c;
        } catch (Exception e) {
            return 0;
        }
    }

    public Map<String, Object> syncSingleUserProfile(Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, nickname, email, wecom_user_id FROM `user` WHERE id=? LIMIT 1", userId);
        if (rows.isEmpty()) throw new BusinessException("用户不存在");
        Map<String, Object> u = rows.get(0);
        String wecomUserId = str(u.get("wecom_user_id"));
        if (wecomUserId.isEmpty()) {
            throw new BusinessException("当前账号尚未绑定企业微信成员，请联系管理员在企业微信集成中同步或绑定");
        }
        Map<String, Object> cfg = loadRawConfig();
        String corpId = str(cfg.get("corp_id"));
        String corpSecret = str(cfg.get("corp_secret"));
        String apiBaseUrl = strOr(cfg.get("api_base_url"), "https://qyapi.weixin.qq.com");
        if (corpId.isEmpty() || corpSecret.isEmpty()) {
            throw new BusinessException("企业微信应用凭证未配置，暂时无法从企微拉取资料");
        }
        WeComClient.WeComMember member = client.getUser(apiBaseUrl, corpId, corpSecret, wecomUserId);
        String newNickname = strOr(member.name(), str(u.get("nickname")));
        String newEmail = strOr(member.email(), str(u.get("email")));
        jdbc.update("UPDATE `user` SET nickname=?, email=?, update_time=NOW() WHERE id=?",
                nullIfBlank(newNickname), nullIfBlank(newEmail), userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("synced", true);
        out.put("wecomUserId", wecomUserId);
        out.put("nickname", newNickname);
        out.put("email", newEmail);
        out.put("message", "已从企业微信同步最新姓名与邮箱");
        return out;
    }

    private Long findLocalUserId(WeComClient.WeComMember m) {
        List<Long> byWeCom = jdbc.query("SELECT id FROM `user` WHERE wecom_user_id=? LIMIT 1",
                (rs, n) -> rs.getLong("id"), m.userId());
        if (!byWeCom.isEmpty()) return byWeCom.get(0);
        if (m.email() != null && !m.email().isBlank()) {
            List<Long> byEmail = jdbc.query("SELECT id FROM `user` WHERE email=? LIMIT 1",
                    (rs, n) -> rs.getLong("id"), m.email());
            if (!byEmail.isEmpty()) return byEmail.get(0);
        }
        return null;
    }

    private String uniqueUsername(String wecomUserId) {
        String base = "wc_" + wecomUserId.replaceAll("[^A-Za-z0-9_]", "_");
        if (base.length() > 40) base = base.substring(0, 40);
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM `user` WHERE username=?", Integer.class, base);
        if (exists == null || exists == 0) return base;
        return base + "_" + UUID.randomUUID().toString().substring(0, 4);
    }

    private void recordSyncLog(String type, String status, int depts, int users, int created, int disabled, String msg) {
        try {
            jdbc.update("""
                    INSERT INTO wecom_sync_log (sync_type, status, dept_count, user_count, created_users, disabled_users, message)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, type, status, depts, users, created, disabled,
                    msg == null ? null : msg.substring(0, Math.min(1000, msg.length())));
        } catch (Exception ignored) { }
    }

    private String keepOrReplace(Map<String, Object> body, String key, String existing) {
        if (!body.containsKey(key)) return existing;
        String val = str(body.get(key));
        if (val.isEmpty() || val.contains("****")) return existing;
        return val;
    }

    private String maskSecret(String secret) {
        if (secret == null || secret.isEmpty()) return "";
        if (secret.length() <= 8) return "****";
        return secret.substring(0, 4) + "****" + secret.substring(secret.length() - 4);
    }

    private String maskWebhookUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        int idx = url.indexOf("key=");
        if (idx < 0) return maskSecret(url);
        String prefix = url.substring(0, idx + 4);
        String key = url.substring(idx + 4);
        return prefix + maskSecret(key);
    }

    private boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }
    private String nullIfBlank(String s) { return (s == null || s.isBlank()) ? null : s; }
}
