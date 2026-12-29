package com.javaee.aiservice.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.service.HybridRoutingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * P2 Zero-Extra-Model Local Query Keyword Expander.
 *
 * Bridges colloquial enterprise queries ("年假怎么休", "报销标准") to formal document terms
 * ("带薪年休假 休假制度 审批流程", "费用报销 差旅补贴 发票") without deploying an extra
 * embedding model:
 * - Layer 1 (<1ms): Curated enterprise Chinese synonym dictionary
 * - Layer 2 (optional, cached, strictly local Ollama qwen2.5:3b): extracts 3-5 domain keywords
 *   with a short timeout and zero cloud fallback.
 */
@Component
public class LocalQueryExpander {
    private static final Logger log = LoggerFactory.getLogger(LocalQueryExpander.class);
    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_CACHE_ENTRIES = 256;

    private static final Map<String, List<String>> ENTERPRISE_SYNONYMS = Map.ofEntries(
            Map.entry("年假", List.of("带薪年休假", "休假", "假期", "请假", "工龄")),
            Map.entry("请假", List.of("休假", "年假", "病假", "事假", "考勤", "审批")),
            Map.entry("报销", List.of("费用报销", "差旅", "发票", "补贴", "财务", "标准")),
            Map.entry("差旅", List.of("出差", "住宿标准", "交通补贴", "报销")),
            Map.entry("离职", List.of("退职", "交接", "停权", "解除劳动合同", "审批")),
            Map.entry("入职", List.of("新员工", "试用期", "转正", "报道", "培训")),
            Map.entry("薪资", List.of("工资", "薪酬", "绩效", "奖金", "发薪日")),
            Map.entry("工资", List.of("薪资", "薪酬", "绩效", "个税")),
            Map.entry("加班", List.of("调休", "加班费", "考勤", "审批")),
            Map.entry("审批", List.of("审核", "流程", "签批", "节点")),
            Map.entry("权限", List.of("授权", "角色", "空间", "访问控制", "隔离")),
            Map.entry("涉密", List.of("机密", "敏感", "本地模型", "数据不出域")),
            Map.entry("企微", List.of("企业微信", "通讯录", "扫码登录", "机器人")),
            Map.entry("文档", List.of("文件", "制度", "规范", "资料")),
            Map.entry("微服务", List.of("分布式", "服务拆分", "Spring Cloud")),
            Map.entry("部署", List.of("发布", "上线", "Docker", "容器")),
            Map.entry("配置", List.of("设置", "参数", "环境变量")),
            Map.entry("检索", List.of("查询", "搜索", "召回", "RAG")),
            Map.entry("分段", List.of("分块", "切片", "父子分段")),
            Map.entry("spring", List.of("Spring AI", "ChatModel", "Spring Boot"))
    );

    private final HybridRoutingService routing;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private GlossaryStoreService glossaryStore;

    @Autowired
    public LocalQueryExpander(@Autowired(required = false) HybridRoutingService routing) {
        this.routing = routing;
    }

    static Map<String, List<String>> builtinSynonyms() {
        return ENTERPRISE_SYNONYMS;
    }

    public void clearCache() {
        cache.clear();
    }

    void setGlossaryStore(GlossaryStoreService glossaryStore) {
        this.glossaryStore = glossaryStore;
        clearCache();
    }

    public ExpansionResult expand(String rawQuery, boolean allowLocalLlm) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return new ExpansionResult("", List.of(), "none");
        }
        String query = rawQuery.trim();
        String cacheKey = (allowLocalLlm ? "llm:" : "dict:") + query.toLowerCase(Locale.ROOT);
        long glossaryVer = glossaryStore == null ? 0L : glossaryStore.currentVersion();
        CacheEntry cached = cache.get(cacheKey);
        if (cached != null
                && cached.glossaryVersion == glossaryVer
                && (System.currentTimeMillis() - cached.createdAt) < CACHE_TTL_MS) {
            return cached.result;
        }

        Set<String> keywords = new LinkedHashSet<>();
        String lower = query.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<String>> entry : ENTERPRISE_SYNONYMS.entrySet()) {
            if (lower.contains(entry.getKey())) {
                keywords.addAll(entry.getValue());
            }
        }
        String mode = keywords.isEmpty() ? "none" : "dictionary";
        if (glossaryStore != null) {
            Map<String, List<String>> custom = glossaryStore.getCustomSynonyms();
            boolean customMatched = false;
            for (Map.Entry<String, List<String>> entry : custom.entrySet()) {
                if (lower.contains(entry.getKey())) {
                    keywords.addAll(entry.getValue());
                    customMatched = true;
                }
            }
            if (customMatched) {
                mode = "glossary";
            }
        }
        // Keep query expansion <1ms via dictionary to avoid burning 3-5s on an extra blocking LLM roundtrip before retrieval.

        List<String> keywordList = keywords.stream().limit(8).toList();
        String expandedQuery = keywordList.isEmpty()
                ? query
                : query + " " + String.join(" ", keywordList);
        ExpansionResult result = new ExpansionResult(expandedQuery, keywordList, mode);

        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.clear();
        }
        cache.put(cacheKey, new CacheEntry(result, System.currentTimeMillis(), glossaryVer));
        return result;
    }

    private List<String> extractWithLocalModel(String query) {
        try {
            Map<String, Object> config = routing.getConfig();
            String base = String.valueOf(config.getOrDefault("localChatBaseUrl", "")).replaceAll("/+$", "");
            if (base.isEmpty() || !HybridRoutingService.isLocalEndpoint(base)) {
                return Collections.emptyList();
            }
            String model = String.valueOf(config.getOrDefault("localChatModel", "qwen2.5:3b"));
            String endpoint = base.endsWith("/v1") ? base + "/chat/completions" : base + "/v1/chat/completions";

            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofSeconds(2));
            factory.setReadTimeout(Duration.ofSeconds(4));
            RestTemplate rest = new RestTemplate(factory);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("stream", false);
            payload.put("temperature", 0.0);
            payload.put("max_tokens", 48);
            payload.put("messages", List.of(
                    Map.of("role", "system", "content", "你是企业知识库检索词提取器。只输出3到5个空格分隔的中文或英文规范检索关键词/同义词，不要输出序号、标点或任何解释。"),
                    Map.of("role", "user", "content", "问题：" + query)));

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> resp = rest.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
            JsonNode root = json.readTree(resp.getBody());
            String text = root.path("choices").path(0).path("message").path("content").asText("");
            return parseKeywords(text, query);
        } catch (Exception e) {
            log.debug("本地 qwen Query 扩展跳过（自动回退词典扩展）: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    static List<String> parseKeywords(String rawOutput, String originalQuery) {
        if (rawOutput == null || rawOutput.isBlank()) return Collections.emptyList();
        String cleaned = rawOutput
                .replaceAll("[\\r\\n]+", " ")
                .replaceAll("[,，、;；。:：\"'`()（）\\[\\]【】\\d+\\.]+", " ")
                .trim();
        String origLower = originalQuery == null ? "" : originalQuery.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String token : cleaned.split("\\s+")) {
            String t = token.trim();
            if (t.length() < 2 || t.length() > 16) continue;
            if (origLower.contains(t.toLowerCase(Locale.ROOT))) continue;
            if (!out.contains(t)) out.add(t);
            if (out.size() >= 5) break;
        }
        return out;
    }

    public record ExpansionResult(String expandedQuery, List<String> keywords, String mode) {}
    private record CacheEntry(ExpansionResult result, long createdAt, long glossaryVersion) {}
}
