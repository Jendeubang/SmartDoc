package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网页 URL 一键抓取入库服务（带严格 SSRF 私有网段/回环地址防护与 HTML 正文提取）。
 */
@Service
public class WebUrlIngestService {

    private static final int MAX_BYTES = 2 * 1024 * 1024; // 2 MB
    private static final int MAX_REDIRECTS = 3;
    private static final Pattern TITLE_PATTERN = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern STRIP_BLOCKS = Pattern.compile(
            "<!--.*?-->|<script\\b[^>]*>.*?</script>|<style\\b[^>]*>.*?</style>|<noscript\\b[^>]*>.*?</noscript>|<svg\\b[^>]*>.*?</svg>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BLOCK_TAGS = Pattern.compile(
            "</?(?:p|div|section|article|main|header|footer|aside|li|ul|ol|h[1-6]|tr|td|th|br|hr|blockquote|pre)\\b[^>]*>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern CHARSET_PATTERN = Pattern.compile("charset\\s*=\\s*[\"']?([A-Za-z0-9_\\-]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?[0-9a-fA-F]+);");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public record ExtractedPage(String url, String title, String content) {}

    public ExtractedPage fetchAndExtract(String rawUrl) {
        URI uri = validatePublicUrl(rawUrl);
        FetchedBody body = fetchWithSafeRedirects(uri, 0);
        return extractWebPage(body.html(), body.finalUrl());
    }

    public URI validatePublicUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessException("请提供需要抓取的网页 URL");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new BusinessException("URL 格式不合法: " + e.getMessage());
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BusinessException("仅允许抓取 http:// 或 https:// 公网网页");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BusinessException("URL 缺少有效主机名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(lowerHost)
                || lowerHost.endsWith(".localhost")
                || lowerHost.endsWith(".local")
                || lowerHost.endsWith(".internal")
                || "0.0.0.0".equals(lowerHost)
                || "::1".equals(lowerHost)) {
            throw new BusinessException("安全策略禁止抓取本地或内网地址: " + host);
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (Exception e) {
            throw new BusinessException("无法解析目标域名: " + host);
        }
        validateHostAddresses(host, addresses);
        return uri;
    }

    void validateHostAddresses(String host, InetAddress[] addresses) {
        if (addresses == null || addresses.length == 0) {
            throw new BusinessException("目标域名未解析到有效地址: " + host);
        }
        for (InetAddress addr : addresses) {
            if (isDisallowedAddress(addr)) {
                throw new BusinessException("安全策略（SSRF 防护）禁止抓取内网/回环/保留地址: " + host);
            }
        }
    }

    static boolean isDisallowedAddress(InetAddress addr) {
        if (addr == null) return true;
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (addr instanceof Inet4Address && raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10 (CGNAT), 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16
            if (b0 == 0 || b0 == 10 || b0 == 127) return true;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
            if (b0 == 169 && b1 == 254) return true;
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            if (b0 == 192 && b1 == 168) return true;
            if (b0 >= 224) return true;
        }
        if (addr instanceof Inet6Address && raw.length == 16) {
            int first = raw[0] & 0xFF;
            // fc00::/7 Unique Local Address
            if ((first & 0xFE) == 0xFC) return true;
        }
        return false;
    }

    public ExtractedPage extractWebPage(String html, String url) {
        String safeHtml = html == null ? "" : html;
        String title = "";
        Matcher titleMatcher = TITLE_PATTERN.matcher(safeHtml);
        if (titleMatcher.find()) {
            title = decodeHtmlEntities(ANY_TAG.matcher(titleMatcher.group(1)).replaceAll("")).replaceAll("\\s+", " ").trim();
        }
        if (title.isBlank()) {
            try {
                URI u = URI.create(url);
                title = u.getHost() != null ? u.getHost() : "网页文档";
            } catch (Exception ignored) {
                title = "网页文档";
            }
        }
        if (title.length() > 120) {
            title = title.substring(0, 120);
        }

        String cleaned = STRIP_BLOCKS.matcher(safeHtml).replaceAll(" ");
        cleaned = BLOCK_TAGS.matcher(cleaned).replaceAll("\n");
        cleaned = ANY_TAG.matcher(cleaned).replaceAll(" ");
        cleaned = decodeHtmlEntities(cleaned);
        // Normalize spaces within each line and collapse excess blank lines
        StringBuilder sb = new StringBuilder();
        sb.append("来源网页: ").append(url).append('\n');
        sb.append("抓取时间: ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n\n");
        int blankStreak = 0;
        for (String line : cleaned.split("\\r?\\n")) {
            String trimmed = line.replace('\u00A0', ' ').replaceAll("[ \\t]+", " ").trim();
            if (trimmed.isEmpty()) {
                blankStreak++;
                if (blankStreak <= 1 && sb.length() > 0) {
                    sb.append('\n');
                }
            } else {
                blankStreak = 0;
                sb.append(trimmed).append('\n');
            }
        }
        String text = sb.toString().trim();
        if (text.length() < 20) {
            throw new BusinessException("未能从目标网页提取出有效正文文本（可能为纯前端渲染或反爬页面）");
        }
        return new ExtractedPage(url, title, text);
    }

    private record FetchedBody(String finalUrl, String html) {}

    private FetchedBody fetchWithSafeRedirects(URI uri, int depth) {
        if (depth > MAX_REDIRECTS) {
            throw new BusinessException("网页重定向次数过多，已中止抓取");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(12))
                    .header("User-Agent", "Mozilla/5.0 (compatible; SmartDocBot/1.0)")
                    .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                String loc = response.headers().firstValue("Location").orElse("");
                try (InputStream ignored = response.body()) { /* close stream */ }
                if (loc.isBlank()) {
                    throw new BusinessException("网页返回重定向但缺少 Location 头");
                }
                URI next = uri.resolve(loc);
                validatePublicUrl(next.toString());
                return fetchWithSafeRedirects(next, depth + 1);
            }
            if (status < 200 || status >= 300) {
                try (InputStream ignored = response.body()) { /* close stream */ }
                throw new BusinessException("网页抓取失败，HTTP 状态码: " + status);
            }
            byte[] bytes;
            try (InputStream in = response.body(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_BYTES) {
                        out.write(buf, 0, n - (total - MAX_BYTES));
                        break;
                    }
                    out.write(buf, 0, n);
                }
                bytes = out.toByteArray();
            }
            Charset charset = detectCharset(response.headers().firstValue("Content-Type").orElse(""));
            return new FetchedBody(uri.toString(), new String(bytes, charset));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("网页抓取请求失败: " + e.getMessage());
        }
    }

    private Charset detectCharset(String contentType) {
        if (contentType != null) {
            Matcher m = CHARSET_PATTERN.matcher(contentType);
            if (m.find()) {
                try {
                    return Charset.forName(m.group(1).trim());
                } catch (Exception ignored) {
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    static String decodeHtmlEntities(String input) {
        if (input == null || input.isEmpty()) return "";
        String s = input
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”");
        Matcher m = NUMERIC_ENTITY.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String code = m.group(1);
            try {
                int cp = code.startsWith("x") || code.startsWith("X")
                        ? Integer.parseInt(code.substring(1), 16)
                        : Integer.parseInt(code, 10);
                m.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception ignored) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
