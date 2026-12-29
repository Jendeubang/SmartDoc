package com.javaee.documentservice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;

/**
 * 页面级可见权限矩阵 & 全局模块开关服务（对标 InfoHub pageacl）。
 * - globalDisabled: 全局关闭的模块，所有角色（含管理员）左侧菜单均隐藏；核心页面禁止全局关闭以防锁死。
 * - rolePages: 按角色（普通员工 / 内容协作者 / 部门或知识库管理员）独立配置可见菜单。
 */
@Service
public class PageAclService {
    private static final String POLICY_ID = "default";
    public static final String REDIS_POLICY_KEY = "smartdoc:page_acl:policy";
    public static final String REDIS_VERSION_KEY = "smartdoc:page_acl:version";
    public static final String REDIS_USER_PREFIX = "smartdoc:page_acl:user:";
    private static final Duration USER_CACHE_TTL = Duration.ofSeconds(60);
    private static final Set<String> CORE_PAGES = Set.of("workbench", "knowledge", "governance");

    public static final List<Map<String, Object>> PAGES = List.of(
            page("workbench", "AI 问答工作台", "知识问答、多轮会话与流式检索回复", "workspace", true),
            page("knowledge", "知识库", "浏览知识库、多级文件夹与独立部门/成员权限", "workspace", true),
            page("toolbox", "文档工具箱", "排版、清洗、对比、摘要、脱敏、格式转换与 OCR", "workspace", false),
            page("chatCapture", "群聊沉淀", "企微群聊自动归档、水聊清洗与图片/文件沉淀", "workspace", false),
            page("governance", "文档治理", "文档台账、批量审批、文件夹审批与页面权限", "governance", true),
            page("spaces", "组织架构", "企微通讯录部门树、成员同步与离职停权", "governance", false),
            page("feedback", "问答盲区与FAQ", "员工点踩反馈、检索盲区与 FAQ 闭环", "governance", false),
            page("wecom", "企业微信集成", "企微智能机器人长连接与应用接入配置", "governance", false),
            page("monitor", "系统监控", "数据洞察、问答 Trace 与调用耗时监控", "system", false),
            page("audit", "日志审计", "登录、授权、治理与越权拦截全链路审计", "system", false),
            page("routing", "混合部署路由", "云端/本地模型路由策略与敏感库本地锁", "system", false),
            page("openapi", "Open API 中台", "外部系统 API Key 与文档推送/问答接口", "system", false)
    );

    public static final Set<String> ALL_PAGE_KEYS = new LinkedHashSet<>();
    static {
        for (Map<String, Object> p : PAGES) {
            ALL_PAGE_KEYS.add(String.valueOf(p.get("key")));
        }
    }

    public static final List<Map<String, Object>> ROLES = List.of(
            role("member", "普通员工", "默认仅可见问答、知识库与常用工具箱"),
            role("editor", "内容协作者", "负责文档维护、群聊沉淀与基础治理"),
            role("dept_admin", "部门/知识库管理员", "拥有知识库负责权与问答盲区维护权限")
    );

    private static final Map<String, List<String>> DEFAULT_ROLE_PAGES = Map.of(
            "member", List.of("workbench", "knowledge", "toolbox"),
            "editor", List.of("workbench", "knowledge", "toolbox", "chatCapture", "governance"),
            "dept_admin", List.of("workbench", "knowledge", "toolbox", "chatCapture", "governance", "feedback")
    );

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired(required = false)
    private StringRedisTemplate redis;

    public PageAclService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void syncPolicyToRedisOnStartup() {
        pushPolicyToRedis(getPolicy());
    }

    public Map<String, Object> getPolicy() {
        List<String> globalDisabled = new ArrayList<>();
        Map<String, List<String>> rolePages = defaultRolePagesCopy();

        try {
            List<String> rows = jdbc.query(
                    "SELECT policy_json FROM sys_page_acl_policy WHERE id=?",
                    (rs, n) -> rs.getString("policy_json"), POLICY_ID);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) {
                Map<String, Object> parsed = mapper.readValue(rows.get(0), Map.class);
                globalDisabled = sanitizeGlobalDisabled(parsed.get("globalDisabled"));
                if (parsed.get("rolePages") instanceof Map<?, ?> rm) {
                    for (String roleKey : DEFAULT_ROLE_PAGES.keySet()) {
                        if (rm.containsKey(roleKey)) {
                            rolePages.put(roleKey, sanitizePageList(rm.get(roleKey), true));
                        }
                    }
                }
            }
        } catch (Exception ignored) { }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pages", PAGES);
        out.put("roles", ROLES);
        out.put("globalDisabled", globalDisabled);
        out.put("rolePages", rolePages);
        return out;
    }

    public Map<String, Object> savePolicy(Map<String, Object> body, Long actorUserId) {
        if (body == null) throw new BusinessException("策略内容不能为空");
        List<String> globalDisabled = sanitizeGlobalDisabled(body.get("globalDisabled"));
        Map<String, List<String>> rolePages = defaultRolePagesCopy();
        if (body.get("rolePages") instanceof Map<?, ?> rm) {
            for (String roleKey : DEFAULT_ROLE_PAGES.keySet()) {
                if (rm.containsKey(roleKey)) {
                    rolePages.put(roleKey, sanitizePageList(rm.get(roleKey), true));
                }
            }
        }
        Map<String, Object> toStore = new LinkedHashMap<>();
        toStore.put("globalDisabled", globalDisabled);
        toStore.put("rolePages", rolePages);
        try {
            String json = mapper.writeValueAsString(toStore);
            jdbc.update("""
                    INSERT INTO sys_page_acl_policy (id, policy_json, updated_by, updated_at)
                    VALUES (?, ?, ?, NOW())
                    ON DUPLICATE KEY UPDATE policy_json=VALUES(policy_json), updated_by=VALUES(updated_by), updated_at=NOW()
                    """, POLICY_ID, json, actorUserId);
        } catch (Exception e) {
            throw new BusinessException("保存页面权限策略失败: " + e.getMessage());
        }
        Map<String, Object> saved = getPolicy();
        bumpVersionAndPushPolicy(saved);
        return saved;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getMyAccess(Long userId, boolean admin) {
        Map<String, Object> policy = getPolicy();
        List<String> globalDisabled = (List<String>) policy.get("globalDisabled");
        Map<String, List<String>> rolePages = (Map<String, List<String>>) policy.get("rolePages");

        String effectiveRole = admin ? "admin" : resolveEffectiveRole(userId);
        Set<String> disabledSet = new HashSet<>(globalDisabled);
        List<String> allowed = new ArrayList<>();
        if (admin) {
            for (String key : ALL_PAGE_KEYS) {
                if (!disabledSet.contains(key)) allowed.add(key);
            }
        } else {
            List<String> configured = rolePages.getOrDefault(effectiveRole, DEFAULT_ROLE_PAGES.get("member"));
            for (String key : ALL_PAGE_KEYS) {
                if ((configured.contains(key) || "workbench".equals(key)) && !disabledSet.contains(key)) {
                    allowed.add(key);
                }
            }
        }
        if (!allowed.contains("workbench")) allowed.add(0, "workbench");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", effectiveRole);
        out.put("isAdmin", admin);
        out.put("allowedPages", allowed);
        out.put("globalDisabled", globalDisabled);
        cacheUserAllowedPages(userId, allowed);
        return out;
    }

    private void bumpVersionAndPushPolicy(Map<String, Object> policy) {
        if (redis == null) return;
        try {
            redis.opsForValue().increment(REDIS_VERSION_KEY);
        } catch (Exception ignored) { }
        pushPolicyToRedis(policy);
    }

    private void pushPolicyToRedis(Map<String, Object> policy) {
        if (redis == null || policy == null) return;
        try {
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("globalDisabled", policy.getOrDefault("globalDisabled", List.of()));
            compact.put("rolePages", policy.getOrDefault("rolePages", Map.of()));
            redis.opsForValue().set(REDIS_POLICY_KEY, mapper.writeValueAsString(compact));
        } catch (Exception ignored) { }
    }

    private void cacheUserAllowedPages(Long userId, List<String> allowed) {
        if (redis == null || userId == null || allowed == null) return;
        try {
            String ver = redis.opsForValue().get(REDIS_VERSION_KEY);
            if (ver == null || ver.isBlank()) ver = "0";
            redis.opsForValue().set(
                    REDIS_USER_PREFIX + ver + ":" + userId,
                    mapper.writeValueAsString(allowed),
                    USER_CACHE_TTL);
        } catch (Exception ignored) { }
    }

    private String resolveEffectiveRole(Long userId) {
        if (userId == null) return "member";
        String uidToken = String.valueOf(userId);
        try {
            Integer deptAdminCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM knowledge_base
                    WHERE deleted=0 AND (owner_user_id=? OR JSON_CONTAINS(COALESCE(NULLIF(manager_user_ids_json,''),'[]'), ?))
                    """, Integer.class, userId, uidToken);
            if (deptAdminCount != null && deptAdminCount > 0) return "dept_admin";
        } catch (Exception ignored) { }

        try {
            Integer editorKbCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM knowledge_base
                    WHERE deleted=0 AND (
                      JSON_CONTAINS(COALESCE(NULLIF(reviewer_user_ids_json,''),'[]'), ?)
                      OR JSON_CONTAINS(COALESCE(NULLIF(editor_user_ids_json,''),'[]'), ?)
                    )
                    """, Integer.class, uidToken, uidToken);
            if (editorKbCount != null && editorKbCount > 0) return "editor";
        } catch (Exception ignored) { }

        try {
            Integer permEditorCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM kb_permission
                    WHERE subject_type='USER' AND subject_id=? AND role='editor'
                    """, Integer.class, uidToken);
            if (permEditorCount != null && permEditorCount > 0) return "editor";
        } catch (Exception ignored) { }

        return "member";
    }

    private List<String> sanitizeGlobalDisabled(Object raw) {
        List<String> list = sanitizePageList(raw, false);
        // 核心页面不允许全局关闭，避免管理员将自己锁死在系统外
        list.removeIf(CORE_PAGES::contains);
        return list;
    }

    private List<String> sanitizePageList(Object raw, boolean ensureWorkbench) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item == null) continue;
                String key = String.valueOf(item).trim();
                if (ALL_PAGE_KEYS.contains(key) && !out.contains(key)) {
                    out.add(key);
                }
            }
        }
        if (ensureWorkbench && !out.contains("workbench")) {
            out.add(0, "workbench");
        }
        return out;
    }

    private Map<String, List<String>> defaultRolePagesCopy() {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : DEFAULT_ROLE_PAGES.entrySet()) {
            copy.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return copy;
    }

    private static Map<String, Object> page(String key, String label, String desc, String group, boolean core) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("desc", desc);
        m.put("group", group);
        m.put("core", core);
        return m;
    }

    private static Map<String, Object> role(String key, String label, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("desc", desc);
        return m;
    }
}
