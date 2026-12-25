package com.javaee.aiservice.preset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Item 13: 非涉密库可选联网搜索服务（硬安全隔离：涉密/机密知识库永远零外发、强锁禁联网）。
 */
@Service
public class SafeWebSearchService {
    private static final Logger log = LoggerFactory.getLogger(SafeWebSearchService.class);

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public record WebSnippet(String title, String url, String snippet) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", title);
            m.put("url", url);
            m.put("snippet", snippet);
            return m;
        }
    }

    public record WebSearchResult(boolean used, boolean blocked, String blockReason,
                                  List<WebSnippet> snippets, String formattedBlock) {
        public static WebSearchResult disabled() {
            return new WebSearchResult(false, false, null, List.of(), "");
        }

        public static WebSearchResult blocked(String reason) {
            return new WebSearchResult(false, true, reason, List.of(), "");
        }
    }

    /**
     * 安全门禁：当 localOnly == true（SENSITIVE / RESTRICTED 知识库）时无条件拦截，绝不产生任何外网请求。
     */
    public WebSearchResult searchIfAllowed(String query, boolean requested, boolean localOnly) {
        if (!requested || query == null || query.isBlank()) {
            return WebSearchResult.disabled();
        }
        if (localOnly) {
            log.info("涉密知识库已强制拦截联网搜索请求");
            return WebSearchResult.blocked("安全策略强锁：涉密/机密知识库已强制禁止联网搜索，防止敏感问题出域");
        }
        List<WebSnippet> snippets = executePublicSearch(query.trim());
        if (snippets.isEmpty()) {
            return new WebSearchResult(false, false, null, List.of(), "");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < snippets.size(); i++) {
            WebSnippet s = snippets.get(i);
            sb.append("[Web-").append(i + 1).append("] ").append(s.title()).append("\n")
                    .append(s.snippet()).append("\n");
            if (s.url() != null && !s.url().isBlank()) {
                sb.append("来源：").append(s.url()).append("\n");
            }
            sb.append('\n');
        }
        return new WebSearchResult(true, false, null, snippets, sb.toString().trim());
    }

    protected List<WebSnippet> executePublicSearch(String query) {
        List<WebSnippet> out = new ArrayList<>();
        // 1) Try Chinese Wikipedia OpenSearch / Search API (reliable, zero API key)
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            String url = "https://zh.wikipedia.org/w/api.php?action=query&list=search&format=json&utf8=1&srlimit=3&srsearch=" + encoded;
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(4))
                    .header("User-Agent", "SmartDocEnterpriseKB/1.0")
                    .GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                out.addAll(parseWikipediaSearchJson(resp.body()));
            }
        } catch (Exception e) {
            log.debug("Wikipedia 联网搜索降级跳过: {}", e.getMessage());
        }
        if (!out.isEmpty()) return out;

        // 2) Fallback: DuckDuckGo Instant Answer API
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            String url = "https://api.duckduckgo.com/?q=" + encoded + "&format=json&no_html=1&skip_disambig=1";
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(4))
                    .header("User-Agent", "SmartDocEnterpriseKB/1.0")
                    .GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                out.addAll(parseDuckDuckGoJson(resp.body()));
            }
        } catch (Exception e) {
            log.debug("DuckDuckGo 联网搜索降级跳过: {}", e.getMessage());
        }
        return out;
    }

    List<WebSnippet> parseWikipediaSearchJson(String rawJson) {
        List<WebSnippet> out = new ArrayList<>();
        try {
            JsonNode items = json.readTree(rawJson).path("query").path("search");
            if (items.isArray()) {
                for (JsonNode n : items) {
                    String title = n.path("title").asText("").trim();
                    String snippet = n.path("snippet").asText("").replaceAll("<[^>]+>", "").trim();
                    if (!title.isBlank() && !snippet.isBlank()) {
                        String pageUrl = "https://zh.wikipedia.org/wiki/" + URLEncoder.encode(title, StandardCharsets.UTF_8);
                        out.add(new WebSnippet(title, pageUrl, snippet));
                    }
                    if (out.size() >= 3) break;
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    List<WebSnippet> parseDuckDuckGoJson(String rawJson) {
        List<WebSnippet> out = new ArrayList<>();
        try {
            JsonNode root = json.readTree(rawJson);
            String abs = root.path("AbstractText").asText("").trim();
            if (!abs.isBlank()) {
                out.add(new WebSnippet(
                        root.path("Heading").asText("公网摘要"),
                        root.path("AbstractURL").asText(""),
                        abs));
            }
            JsonNode related = root.path("RelatedTopics");
            if (related.isArray()) {
                for (JsonNode r : related) {
                    String text = r.path("Text").asText("").trim();
                    String firstUrl = r.path("FirstURL").asText("").trim();
                    if (!text.isBlank()) {
                        out.add(new WebSnippet("公网参考", firstUrl, text));
                    }
                    if (out.size() >= 3) break;
                }
            }
        } catch (Exception ignored) { }
        return out;
    }
}
