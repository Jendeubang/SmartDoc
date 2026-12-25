package com.javaee.aiservice.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.agent.ChatService;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Item 1: Conversational Multi-Turn Query Rewriter (coreference resolution before RAG retrieval).
 *
 * Transforms elliptical follow-up questions ("那试用期呢？", "如果跨年怎么算？") into self-contained
 * retrieval queries using the previous turn's topic while strictly honoring sensitivity routing:
 * - SENSITIVE/RESTRICTED (localOnly=true) NEVER invokes cloud LLM; uses local qwen2.5:3b with
 *   deterministic rule-based coreference fallback if local model times out.
 */
@Component
public class ConversationalQueryRewriter {
    private static final Logger log = LoggerFactory.getLogger(ConversationalQueryRewriter.class);

    private static final List<String> FOLLOW_UP_CUES = List.of(
            "那", "它", "他", "她", "这个", "那个", "这", "该", "上述", "上面", "刚才", "前面",
            "还有", "另外", "如果", "要是", "呢", "怎么办", "怎么算", "多少天", "标准呢", "流程呢",
            "it", "that", "this", "they", "those", "above", "also", "what about", "how about"
    );

    private final ChatService cloudChat;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public ConversationalQueryRewriter(@Autowired(required = false) ChatService cloudChat) {
        this.cloudChat = cloudChat;
    }

    public RewriteResult rewrite(String rawQuestion,
                                 List<Map<String, Object>> chronologicalHistory,
                                 boolean localOnly,
                                 Map<String, Object> routingConfig) {
        if (rawQuestion == null || rawQuestion.isBlank()) {
            return new RewriteResult("", false, "none");
        }
        String question = rawQuestion.trim();
        if (chronologicalHistory == null || chronologicalHistory.isEmpty()) {
            return new RewriteResult(question, false, "none");
        }
        String lastUserQuestion = findLastUserQuestion(chronologicalHistory);
        if (lastUserQuestion == null || lastUserQuestion.isBlank() || lastUserQuestion.equals(question)) {
            return new RewriteResult(question, false, "none");
        }
        if (!needsRewrite(question)) {
            return new RewriteResult(question, false, "standalone");
        }

        // Fast deterministic coreference merge (<1ms) to avoid an extra 4-8s blocking LLM call before RAG retrieval
        return new RewriteResult(ruleBasedMerge(lastUserQuestion, question), true,
                localOnly ? "local-rule-fast" : "rule-fast");
    }

    public static boolean needsRewrite(String question) {
        if (question == null) return false;
        String q = question.trim();
        if (q.length() > 36) return false;
        String lower = q.toLowerCase(Locale.ROOT);
        for (String cue : FOLLOW_UP_CUES) {
            if (lower.contains(cue)) return true;
        }
        return false;
    }

    static String ruleBasedMerge(String previousQuestion, String currentFollowUp) {
        String topic = previousQuestion
                .replaceAll("^(请问|麻烦问一下|帮我查一下|查一下|我想知道|想知道)", "")
                .replaceAll("(是什么|怎么休|怎么算|怎么办|有哪些|怎么操作|怎么申请|规定是什么|标准是什么)[?？。!！]*$", "")
                .replaceAll("[?？。!！]+$", "")
                .trim();
        if (topic.length() > 32) {
            topic = topic.substring(0, 32);
        }
        String cleanFollowUp = currentFollowUp
                .replaceAll("^(那么|那|请问|还有|另外|如果)", "")
                .trim();
        if (topic.isEmpty()) return currentFollowUp;
        return topic + " " + (cleanFollowUp.isEmpty() ? currentFollowUp : cleanFollowUp);
    }

    private String rewriteWithLocalModel(Map<String, Object> config, String prompt) {
        if (config == null) return null;
        try {
            String base = String.valueOf(config.getOrDefault("localChatBaseUrl", "")).replaceAll("/+$", "");
            if (base.isEmpty() || !HybridRoutingService.isLocalEndpoint(base)) {
                return null;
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
            payload.put("max_tokens", 80);
            payload.put("messages", List.of(
                    Map.of("role", "system", "content", "你是企业知识库检索问题改写器，只输出改写后的一句完整检索问题。"),
                    Map.of("role", "user", "content", prompt)));

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> resp = rest.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
            JsonNode root = json.readTree(resp.getBody());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            return sanitizeOutput(content);
        } catch (Exception e) {
            log.debug("本地多轮问题改写跳过（使用规则融合兜底）: {}", e.getMessage());
            return null;
        }
    }

    static String sanitizeOutput(String raw) {
        if (raw == null) return "";
        String firstLine = raw.trim().split("\\r?\\n")[0].trim();
        return firstLine
                .replaceAll("^(改写后的问题[:：]|改写[:：]|独立问题[:：])\\s*", "")
                .replaceAll("^[\"'“”‘’]+|[\"'“”‘’]+$", "")
                .trim();
    }

    private boolean isValidRewrite(String candidate, String original) {
        return candidate != null && candidate.length() >= 3 && candidate.length() <= 180
                && !candidate.equals(original);
    }

    private String findLastUserQuestion(List<Map<String, Object>> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, Object> row = history.get(i);
            if ("user".equals(String.valueOf(row.get("role")))) {
                Object c = row.get("content");
                if (c != null && !String.valueOf(c).isBlank()) {
                    return String.valueOf(c).trim();
                }
            }
        }
        return null;
    }

    private String formatCompactHistory(List<Map<String, Object>> history) {
        int start = Math.max(0, history.size() - 4);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < history.size(); i++) {
            Map<String, Object> row = history.get(i);
            String role = "user".equals(String.valueOf(row.get("role"))) ? "用户" : "助手";
            String c = row.get("content") == null ? "" : String.valueOf(row.get("content")).trim();
            if (c.length() > 160) c = c.substring(0, 160) + "...";
            sb.append(role).append("：").append(c).append("\n");
        }
        return sb.toString();
    }

    public record RewriteResult(String query, boolean rewritten, String mode) {}
}
