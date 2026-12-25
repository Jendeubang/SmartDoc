package com.javaee.user.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standard WeCom REST API client:
 * - Access token caching in Redis
 * - Department & member directory sync APIs
 * - Official PC QR SSO & Workbench snsapi_base OAuth code exchange
 */
@Component
public class WeComClient {
    private static final String OAUTH_BASE = "https://open.weixin.qq.com";
    private static final String QR_LOGIN_BASE = "https://login.work.weixin.qq.com";

    private final StringRedisTemplate redis;
    private final RestTemplate restTemplate;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public WeComClient(StringRedisTemplate redis) {
        this(redis, defaultRestTemplate());
    }

    WeComClient(StringRedisTemplate redis, RestTemplate restTemplate) {
        this.redis = redis;
        this.restTemplate = restTemplate;
    }

    private static RestTemplate defaultRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        return new RestTemplate(factory);
    }

    public String buildQrLoginUrl(String corpId, String agentId, String redirectUri, String state) {
        return QR_LOGIN_BASE + "/wwlogin/sso/login?login_type=CorpApp"
                + "&appid=" + enc(corpId)
                + "&agentid=" + enc(agentId)
                + "&redirect_uri=" + enc(redirectUri)
                + "&state=" + enc(state);
    }

    public String buildWorkbenchOAuthUrl(String corpId, String redirectUri, String state) {
        return OAUTH_BASE + "/connect/oauth2/authorize?corpid=" + enc(corpId)
                + "&redirect_uri=" + enc(redirectUri)
                + "&response_type=code&scope=snsapi_base"
                + "&state=" + enc(state)
                + "#wechat_redirect";
    }

    public String getAccessToken(String apiBaseUrl, String corpId, String corpSecret) {
        if (corpId == null || corpId.isBlank() || corpSecret == null || corpSecret.isBlank()) {
            throw new BusinessException("请先配置企业微信 CorpID 与 CorpSecret");
        }
        String cacheKey = "wecom:access_token:" + corpId + ":" + Integer.toHexString(corpSecret.hashCode());
        if (redis != null) {
            try {
                String cached = redis.opsForValue().get(cacheKey);
                if (cached != null && !cached.isBlank()) return cached;
            } catch (Exception ignored) { }
        }
        String base = normalizeBase(apiBaseUrl);
        String url = base + "/cgi-bin/gettoken?corpid=" + enc(corpId) + "&corpsecret=" + enc(corpSecret);
        JsonNode root = getJson(url);
        assertOk(root, "获取企业微信 access_token 失败");
        String token = root.path("access_token").asText("");
        if (token.isBlank()) throw new BusinessException("企业微信返回空 access_token");
        long expiresIn = Math.max(60, root.path("expires_in").asLong(7200) - 200);
        if (redis != null) {
            try {
                redis.opsForValue().set(cacheKey, token, Duration.ofSeconds(expiresIn));
            } catch (Exception ignored) { }
        }
        return token;
    }

    public String exchangeOAuthCode(String apiBaseUrl, String corpId, String corpSecret, String code) {
        String token = getAccessToken(apiBaseUrl, corpId, corpSecret);
        String url = normalizeBase(apiBaseUrl) + "/cgi-bin/auth/getuserinfo?access_token=" + enc(token) + "&code=" + enc(code);
        JsonNode root = getJson(url);
        assertOk(root, "企业微信授权码换取成员身份失败");
        String userId = root.path("userid").asText("");
        if (userId.isBlank()) {
            throw new BusinessException("非本企业微信成员，无法登录知识库");
        }
        return userId;
    }

    public List<WeComDept> listDepartments(String apiBaseUrl, String corpId, String corpSecret) {
        String token = getAccessToken(apiBaseUrl, corpId, corpSecret);
        String url = normalizeBase(apiBaseUrl) + "/cgi-bin/department/list?access_token=" + enc(token);
        JsonNode root = getJson(url);
        assertOk(root, "拉取企业微信部门列表失败");
        List<WeComDept> out = new ArrayList<>();
        JsonNode arr = root.path("department");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                out.add(new WeComDept(
                        n.path("id").asLong(),
                        n.path("name").asText("未命名部门"),
                        n.path("parentid").asLong(0),
                        n.path("order").asInt(0)
                ));
            }
        }
        return out;
    }

    public List<WeComMember> listDepartmentUsers(String apiBaseUrl, String corpId, String corpSecret, long rootDeptId) {
        String token = getAccessToken(apiBaseUrl, corpId, corpSecret);
        String url = normalizeBase(apiBaseUrl) + "/cgi-bin/user/list?access_token=" + enc(token)
                + "&department_id=" + rootDeptId + "&fetch_child=1";
        JsonNode root = getJson(url);
        assertOk(root, "拉取企业微信通讯录成员失败");
        List<WeComMember> out = new ArrayList<>();
        JsonNode arr = root.path("userlist");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                long primaryDept = 0L;
                List<Long> deptIds = new ArrayList<>();
                JsonNode depts = n.path("department");
                if (depts.isArray() && !depts.isEmpty()) {
                    for (JsonNode dNode : depts) {
                        long dId = dNode.asLong(0L);
                        if (dId > 0 && !deptIds.contains(dId)) {
                            deptIds.add(dId);
                        }
                    }
                    if (!deptIds.isEmpty()) {
                        primaryDept = deptIds.get(0);
                    }
                }
                int status = n.path("status").asInt(1);
                int enable = n.path("enable").asInt(1);
                out.add(new WeComMember(
                        n.path("userid").asText(""),
                        n.path("name").asText(""),
                        n.path("email").asText(""),
                        n.path("mobile").asText(""),
                        primaryDept,
                        deptIds,
                        enable == 0 ? 2 : status
                ));
            }
        }
        return out;
    }

    public WeComMember getUser(String apiBaseUrl, String corpId, String corpSecret, String wecomUserId) {
        String token = getAccessToken(apiBaseUrl, corpId, corpSecret);
        String url = normalizeBase(apiBaseUrl) + "/cgi-bin/user/get?access_token=" + enc(token)
                + "&userid=" + enc(wecomUserId);
        JsonNode n = getJson(url);
        assertOk(n, "拉取企业微信成员资料失败");
        long primaryDept = 0L;
        List<Long> deptIds = new ArrayList<>();
        JsonNode depts = n.path("department");
        if (depts.isArray() && !depts.isEmpty()) {
            for (JsonNode dNode : depts) {
                long dId = dNode.asLong(0L);
                if (dId > 0 && !deptIds.contains(dId)) deptIds.add(dId);
            }
            if (!deptIds.isEmpty()) primaryDept = deptIds.get(0);
        }
        String mail = n.path("email").asText("");
        if (mail.isBlank()) mail = n.path("biz_mail").asText("");
        return new WeComMember(
                n.path("userid").asText(wecomUserId),
                n.path("name").asText(""),
                mail,
                n.path("mobile").asText(""),
                primaryDept,
                deptIds,
                n.path("enable").asInt(1) == 0 ? 2 : n.path("status").asInt(1)
        );
    }

    private JsonNode getJson(String url) {
        try {
            String raw = restTemplate.getForObject(url, String.class);
            if (raw == null || raw.isBlank()) throw new BusinessException("企业微信接口返回空响应");
            return json.readTree(raw);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("调用企业微信接口失败: " + e.getMessage());
        }
    }

    private void assertOk(JsonNode root, String prefix) {
        int errcode = root.path("errcode").asInt(0);
        if (errcode != 0) {
            throw new BusinessException(prefix + " (errcode=" + errcode + ", errmsg=" + root.path("errmsg").asText() + ")");
        }
    }

    private String normalizeBase(String apiBaseUrl) {
        String base = (apiBaseUrl == null || apiBaseUrl.isBlank()) ? "https://qyapi.weixin.qq.com" : apiBaseUrl.trim();
        return base.replaceAll("/+$", "");
    }

    private String enc(String val) {
        return URLEncoder.encode(val == null ? "" : val, StandardCharsets.UTF_8);
    }

    public record WeComDept(long id, String name, long parentId, int sortOrder) {}

    public record WeComMember(String userId, String name, String email, String mobile,
                              long primaryDeptId, List<Long> deptIds, int status) {
        public WeComMember(String userId, String name, String email, String mobile, long primaryDeptId, int status) {
            this(userId, name, email, mobile, primaryDeptId,
                    primaryDeptId > 0 ? List.of(primaryDeptId) : List.of(), status);
        }

        public List<Long> effectiveDeptIds() {
            List<Long> merged = new ArrayList<>();
            if (deptIds != null) {
                for (Long id : deptIds) {
                    if (id != null && id > 0 && !merged.contains(id)) merged.add(id);
                }
            }
            if (primaryDeptId > 0 && !merged.contains(primaryDeptId)) {
                merged.add(0, primaryDeptId);
            }
            return merged;
        }

        public boolean isActive() {
            return status == 1 || status == 4;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("userId", userId);
            m.put("name", name);
            m.put("email", email);
            m.put("primaryDeptId", primaryDeptId);
            m.put("deptIds", effectiveDeptIds());
            m.put("status", status);
            return m;
        }
    }
}
