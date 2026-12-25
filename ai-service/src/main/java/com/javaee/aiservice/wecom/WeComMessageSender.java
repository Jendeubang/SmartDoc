package com.javaee.aiservice.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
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
 * Sends WeCom application Markdown/Text messages with automatic chunk splitting (<= 2000 chars)
 * and Redis access_token caching. Falls back cleanly to dry-run logging when CorpID is unconfigured.
 */
@Component
public class WeComMessageSender {
    private static final Logger log = LoggerFactory.getLogger(WeComMessageSender.class);
    private static final int MAX_CHUNK_CHARS = 1800;

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final RestTemplate restTemplate;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public WeComMessageSender(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this(jdbc, redis, defaultRestTemplate());
    }

    WeComMessageSender(JdbcTemplate jdbc, StringRedisTemplate redis, RestTemplate restTemplate) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.restTemplate = restTemplate;
    }

    private static RestTemplate defaultRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        return new RestTemplate(factory);
    }

    public static final String OFFICIAL_WEBHOOK_PREFIX = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=";

    public boolean sendMarkdown(List<String> toWeComUsers, String markdownContent) {
        if (markdownContent == null || markdownContent.isBlank()) {
            return false;
        }
        Map<String, Object> cfg = loadWeComConfig();
        boolean appDelivered = sendViaSelfBuiltApp(cfg, toWeComUsers, markdownContent);
        if (appDelivered) {
            return true;
        }
        // Fallback to Group Robot Webhook (zero-domain, zero-ICP real-device WeCom push!)
        String webhookUrl = str(cfg.get("group_webhook_url"));
        if (!webhookUrl.isEmpty()) {
            WebhookResult wh = sendGroupWebhookMarkdown(webhookUrl, markdownContent);
            return wh.delivered();
        }
        return false;
    }

    public WebhookResult sendGroupWebhookMarkdown(String webhookUrlOverride, String markdownContent) {
        if (markdownContent == null || markdownContent.isBlank()) {
            return new WebhookResult(false, -1, "推送内容不能为空");
        }
        String url = webhookUrlOverride == null ? "" : webhookUrlOverride.trim();
        if (url.isEmpty() || url.contains("****")) {
            url = str(loadWeComConfig().get("group_webhook_url"));
        }
        if (url.isEmpty()) {
            return new WebhookResult(false, -1, "尚未配置企微群机器人 Webhook 地址");
        }
        if (!url.startsWith(OFFICIAL_WEBHOOK_PREFIX)) {
            return new WebhookResult(false, -1, "Webhook 地址必须以 " + OFFICIAL_WEBHOOK_PREFIX + " 开头");
        }
        int lastErrCode = 0;
        String lastErrMsg = "ok";
        boolean allOk = true;
        for (String chunk : splitChunks(markdownContent, MAX_CHUNK_CHARS)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("msgtype", "markdown");
            payload.put("markdown", Map.of("content", chunk));
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                ResponseEntity<String> resp = restTemplate.postForEntity(url, new HttpEntity<>(payload, headers), String.class);
                JsonNode node = json.readTree(resp.getBody() == null ? "{}" : resp.getBody());
                lastErrCode = node.path("errcode").asInt(0);
                lastErrMsg = node.path("errmsg").asText("ok");
                if (lastErrCode != 0) {
                    log.warn("[WeComWebhook] 群机器人推送失败: errcode={}, errmsg={}", lastErrCode, lastErrMsg);
                    allOk = false;
                }
            } catch (Exception e) {
                log.warn("[WeComWebhook] 群机器人推送异常: {}", e.getMessage());
                return new WebhookResult(false, -1, "网络请求异常: " + e.getMessage());
            }
        }
        return new WebhookResult(allOk, lastErrCode, lastErrMsg);
    }

    private boolean sendViaSelfBuiltApp(Map<String, Object> cfg, List<String> toWeComUsers, String markdownContent) {
        if (toWeComUsers == null || toWeComUsers.isEmpty()) {
            return false;
        }
        if (!asBool(cfg.get("enabled"))) {
            log.info("[WeComSender] 企微自建应用未启用，跳过应用推送: users={}", toWeComUsers);
            return false;
        }
        String corpId = str(cfg.get("corp_id"));
        String secret = str(cfg.get("corp_secret"));
        String agentId = str(cfg.get("agent_id"));
        String apiBase = strOr(cfg.get("api_base_url"), "https://qyapi.weixin.qq.com").replaceAll("/+$", "");
        if (corpId.isEmpty() || secret.isEmpty() || agentId.isEmpty()) {
            log.info("[WeComSender] 企微自建应用凭证不完整: users={}", toWeComUsers);
            return false;
        }
        String accessToken = getAccessToken(apiBase, corpId, secret);
        if (accessToken == null) return false;

        String touser = String.join("|", toWeComUsers.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        if (touser.isEmpty()) return false;

        boolean allOk = true;
        for (String chunk : splitChunks(markdownContent, MAX_CHUNK_CHARS)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("touser", touser);
            payload.put("msgtype", "markdown");
            payload.put("agentid", parseAgentId(agentId));
            payload.put("markdown", Map.of("content", chunk));
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                String url = apiBase + "/cgi-bin/message/send?access_token=" + URLEncoder.encode(accessToken, StandardCharsets.UTF_8);
                ResponseEntity<String> resp = restTemplate.postForEntity(url, new HttpEntity<>(payload, headers), String.class);
                JsonNode node = json.readTree(resp.getBody() == null ? "{}" : resp.getBody());
                if (node.path("errcode").asInt(0) != 0) {
                    log.warn("[WeComSender] 推送失败: errcode={}, errmsg={}", node.path("errcode").asInt(), node.path("errmsg").asText());
                    allOk = false;
                }
            } catch (Exception e) {
                log.warn("[WeComSender] 推送异常: {}", e.getMessage());
                allOk = false;
            }
        }
        return allOk;
    }

    public record WebhookResult(boolean delivered, int errcode, String errmsg) {}

    public record DownloadedMedia(byte[] bytes, String fileName, String contentType) {}

    /**
     * 拉取企业微信临时素材（用于回调收到用户转发的文件或图片后自动下载入库）。
     * 官方接口：GET /cgi-bin/media/get?access_token=ACCESS_TOKEN&media_id=MEDIA_ID
     */
    public DownloadedMedia downloadMedia(String mediaId, String fallbackName) {
        if (mediaId == null || mediaId.isBlank()) {
            throw new IllegalArgumentException("企微 MediaId 不能为空");
        }
        Map<String, Object> cfg = loadWeComConfig();
        String corpId = str(cfg.get("corp_id"));
        String secret = str(cfg.get("corp_secret"));
        String apiBase = strOr(cfg.get("api_base_url"), "https://qyapi.weixin.qq.com").replaceAll("/+$", "");
        if (corpId.isEmpty() || secret.isEmpty()) {
            throw new IllegalStateException("企业微信 CorpID 或 Secret 未配置，无法拉取媒体文件");
        }
        String accessToken = getAccessToken(apiBase, corpId, secret);
        if (accessToken == null) {
            throw new IllegalStateException("获取企业微信 access_token 失败，请检查凭证与可信 IP");
        }
        String url = apiBase + "/cgi-bin/media/get?access_token="
                + URLEncoder.encode(accessToken, StandardCharsets.UTF_8)
                + "&media_id=" + URLEncoder.encode(mediaId.trim(), StandardCharsets.UTF_8);
        ResponseEntity<byte[]> resp = restTemplate.getForEntity(url, byte[].class);
        byte[] body = resp.getBody();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("企业微信返回空文件内容");
        }
        MediaType mt = resp.getHeaders().getContentType();
        String contentType = mt == null ? "application/octet-stream" : mt.toString();
        // 企微出错时返回 JSON 而非二进制
        if (contentType.contains("json") || (body.length < 1024 && body[0] == '{')) {
            try {
                JsonNode err = json.readTree(new String(body, StandardCharsets.UTF_8));
                if (err.has("errcode") && err.path("errcode").asInt(0) != 0) {
                    throw new IllegalStateException("拉取企微文件失败 (errcode=" + err.path("errcode").asInt()
                            + ", " + err.path("errmsg").asText() + ")");
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception ignored) { }
        }
        String fileName = extractFileNameFromDisposition(resp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
        if (fileName == null || fileName.isBlank()) {
            fileName = (fallbackName != null && !fallbackName.isBlank())
                    ? fallbackName.trim()
                    : ("wecom-media-" + mediaId.substring(0, Math.min(8, mediaId.length())) + guessExtension(contentType));
        }
        return new DownloadedMedia(body, fileName, contentType);
    }

    private String extractFileNameFromDisposition(String header) {
        if (header == null || header.isBlank()) return null;
        java.util.regex.Matcher mUtf8 = java.util.regex.Pattern.compile("filename\\*=UTF-8''([^;\\r\\n]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(header);
        if (mUtf8.find()) {
            try {
                return java.net.URLDecoder.decode(mUtf8.group(1).trim(), StandardCharsets.UTF_8);
            } catch (Exception ignored) { }
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("filename=\"?([^\";\\r\\n]+)\"?", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(header);
        if (m.find()) {
            String raw = m.group(1).trim();
            // 企微有时按 ISO-8859-1 发送 UTF-8 文件名
            if (raw.chars().allMatch(c -> c < 256)) {
                String decoded = new String(raw.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
                if (!decoded.contains("\uFFFD")) return decoded;
            }
            return raw;
        }
        return null;
    }

    private String guessExtension(String contentType) {
        String ct = contentType == null ? "" : contentType.toLowerCase();
        if (ct.contains("jpeg") || ct.contains("jpg")) return ".jpg";
        if (ct.contains("png")) return ".png";
        if (ct.contains("webp")) return ".webp";
        if (ct.contains("gif")) return ".gif";
        if (ct.contains("pdf")) return ".pdf";
        if (ct.contains("wordprocessingml")) return ".docx";
        if (ct.contains("text/plain")) return ".txt";
        return ".bin";
    }

    public static List<String> splitChunks(String content, int maxChars) {
        if (content == null || content.length() <= maxChars) {
            return content == null ? List.of() : List.of(content);
        }
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < content.length()) {
            int end = Math.min(content.length(), start + maxChars);
            if (end < content.length()) {
                int nl = content.lastIndexOf('\n', end);
                if (nl > start + maxChars / 2) end = nl;
            }
            chunks.add(content.substring(start, end).trim());
            start = end;
        }
        return chunks;
    }

    public Map<String, Object> loadWeComConfig() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wecom_config WHERE id=1");
            if (!rows.isEmpty()) return rows.get(0);
        } catch (Exception ignored) { }
        return Map.of();
    }

    private String getAccessToken(String apiBase, String corpId, String secret) {
        String cacheKey = "wecom:access_token:" + corpId + ":" + Integer.toHexString(secret.hashCode());
        if (redis != null) {
            try {
                String cached = redis.opsForValue().get(cacheKey);
                if (cached != null && !cached.isBlank()) return cached;
            } catch (Exception ignored) { }
        }
        try {
            String url = apiBase + "/cgi-bin/gettoken?corpid=" + URLEncoder.encode(corpId, StandardCharsets.UTF_8)
                    + "&corpsecret=" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
            String raw = restTemplate.getForObject(url, String.class);
            JsonNode node = json.readTree(raw == null ? "{}" : raw);
            if (node.path("errcode").asInt(0) != 0) {
                log.warn("[WeComSender] gettoken 失败: {}", node.path("errmsg").asText());
                return null;
            }
            String token = node.path("access_token").asText("");
            if (token.isBlank()) return null;
            long ttl = Math.max(60, node.path("expires_in").asLong(7200) - 200);
            if (redis != null) {
                try { redis.opsForValue().set(cacheKey, token, Duration.ofSeconds(ttl)); } catch (Exception ignored) { }
            }
            return token;
        } catch (Exception e) {
            log.warn("[WeComSender] 获取 access_token 异常: {}", e.getMessage());
            return null;
        }
    }

    private Object parseAgentId(String agentId) {
        try { return Long.parseLong(agentId); } catch (Exception e) { return agentId; }
    }

    private boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }
}
