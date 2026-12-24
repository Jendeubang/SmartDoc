package com.javaee.aiservice.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.PermissionAwareRagService;
import com.javaee.aiservice.rag.Reranker;
import com.javaee.common.exception.BusinessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dedicated, deterministic knowledge-base question answering used by the
 * workbench. It is intentionally smaller than the generic Agent: validate KB,
 * run the routed retriever, answer with citations, persist conversation/trace.
 */
@Service
public class KbChatService {
    private final JdbcTemplate jdbc;
    private final PermissionAwareRagService rag;
    private final DocumentServiceClient documents;
    private final HybridRoutingService routing;
    private final ChatService chat;
    private final ObjectMapper json = new ObjectMapper();

    public KbChatService(JdbcTemplate jdbc, PermissionAwareRagService rag, DocumentServiceClient documents,
                         HybridRoutingService routing, ChatService chat) {
        this.jdbc = jdbc;
        this.rag = rag;
        this.documents = documents;
        this.routing = routing;
        this.chat = chat;
    }

    public List<Map<String, Object>> listConversations(Long userId) {
        return jdbc.query("""
                SELECT id, knowledge_base_id AS knowledgeBaseId, title, created_at AS createdAt,
                       updated_at AS updatedAt
                FROM kb_chat_conversation WHERE user_id=? AND status='active'
                ORDER BY updated_at DESC LIMIT 50
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("knowledgeBaseId", rs.getString("knowledgeBaseId"));
            row.put("title", rs.getString("title"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            row.put("updatedAt", rs.getTimestamp("updatedAt"));
            return row;
        }, userId);
    }

    public List<Map<String, Object>> messages(String conversationId, Long userId) {
        assertConversation(conversationId, userId);
        return jdbc.query("""
                SELECT id, role, content, sources_json AS sourcesJson, trace_id AS traceId, created_at AS createdAt
                FROM kb_chat_message WHERE conversation_id=? ORDER BY id
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id"));
            row.put("role", rs.getString("role"));
            row.put("content", rs.getString("content"));
            row.put("traceId", rs.getString("traceId"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            try {
                row.put("sources", rs.getString("sourcesJson") == null ? List.of()
                        : json.readValue(rs.getString("sourcesJson"), List.class));
            } catch (Exception ignored) { row.put("sources", List.of()); }
            return row;
        }, conversationId);
    }

    public Map<String, Object> createConversation(Long userId, Map<String, Object> body) {
        String kbId = text(body.get("knowledgeBaseId"));
        if (kbId == null) kbId = "default";
        documents.getKnowledgeBase(kbId);
        String id = UUID.randomUUID().toString();
        String title = text(body.get("title"));
        if (title == null) title = "新对话";
        if (title.length() > 100) title = title.substring(0, 100);
        jdbc.update("INSERT INTO kb_chat_conversation (id,user_id,knowledge_base_id,title) VALUES (?,?,?,?)",
                id, userId, kbId, title);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id); out.put("knowledgeBaseId", kbId); out.put("title", title);
        return out;
    }

    public void deleteConversation(String conversationId, Long userId) {
        assertConversation(conversationId, userId);
        jdbc.update("DELETE FROM kb_chat_message WHERE conversation_id=?", conversationId);
        jdbc.update("DELETE FROM kb_chat_conversation WHERE id=? AND user_id=?", conversationId, userId);
    }

    public Map<String, Object> ask(Map<String, Object> body, Long userId) {
        String question = text(body.get("question"));
        if (question == null) throw new BusinessException("请输入问题");
        if (question.length() > 8000) throw new BusinessException("问题不能超过8000个字符");
        String conversationId = text(body.get("conversationId"));
        String kbId = text(body.get("knowledgeBaseId"));
        if (conversationId != null) {
            Map<String, Object> conv = conversation(conversationId, userId);
            if (kbId == null) kbId = text(conv.get("knowledge_base_id"));
        }
        if (kbId == null) kbId = "default";
        Map<String, Object> kb = documents.getKnowledgeBase(kbId);
        String sensitivity = routing.normalizeLevel(kb.get("sensitivityLevel") == null ? "INTERNAL" : String.valueOf(kb.get("sensitivityLevel")));
        Map<String, Object> config = routing.getConfig();
        boolean localOnly = routing.requiresLocal(sensitivity, config);
        String provider = localOnly ? "local" : "cloud";
        String model = localOnly ? String.valueOf(config.getOrDefault("localChatModel", "qwen2.5:3b")) : "deepseek-chat";
        String traceId = UUID.randomUUID().toString();
        long started = System.currentTimeMillis();
        if (conversationId == null) {
            String title = question.length() > 48 ? question.substring(0, 48) : question;
            conversationId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO kb_chat_conversation (id,user_id,knowledge_base_id,title) VALUES (?,?,?,?)",
                    conversationId, userId, kbId, title);
        } else {
            assertConversation(conversationId, userId);
            jdbc.update("UPDATE kb_chat_conversation SET knowledge_base_id=?, updated_at=NOW() WHERE id=?", kbId, conversationId);
        }
        long promptTokens = 0;
        try {
            List<Map<String, Object>> hits = localOnly
                    ? rag.localHybridSearch(question, 4, kbId)
                    : rag.hybridSearchWithRerank(question, 4, kbId, Reranker.RerankStrategy.HYBRID,
                            DocumentSegmenter.StrategyType.CHAPTER);
            List<Map<String, Object>> sources = new ArrayList<>();
            StringBuilder context = new StringBuilder();
            int index = 1;
            for (Map<String, Object> hit : hits) {
                String documentId = hit.get("documentId") == null ? String.valueOf(hit.get("id")) : String.valueOf(hit.get("documentId"));
                String snippet = text(hit.get("content"));
                if (snippet == null) continue;
                if (snippet.length() > 1500) snippet = snippet.substring(0, 1500);
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("index", index);
                source.put("documentId", documentId);
                source.put("segmentId", hit.get("id"));
                source.put("title", titleOfDocument(documentId));
                source.put("snippet", snippet.length() > 420 ? snippet.substring(0, 420) : snippet);
                source.put("score", hit.getOrDefault("finalScore", hit.getOrDefault("similarity", 0)));
                sources.add(source);
                context.append("[").append(index).append("] 《").append(source.get("title")).append("》\n")
                        .append(snippet).append("\n\n");
                index++;
            }
            String answer;
            if (context.length() == 0) {
                answer = "在所选知识库中没有检索到可回答该问题的内容。请尝试调整问题，或确认相关文档已发布且处于有效期内。";
            } else {
                String promptText = """
                        你是企业知识库助手。请严格依据下面的【知识库片段】回答，不要使用片段外的知识或编造。
                        如果片段不足以回答，请明确说明。引用事实时用 [1]、[2] 标注来源编号。

                        【知识库片段】
                        %s
                        【用户问题】
                        %s
                        """.formatted(context.toString(), question);
                promptTokens = Math.max(1, promptText.length() / 4);
                answer = localOnly ? callLocalModel(config, promptText) : chat.callChatApi(promptText);
            }
            jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                    conversationId, "user", question, null, traceId);
            jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                    conversationId, "assistant", answer, json.writeValueAsString(sources), traceId);
            jdbc.update("UPDATE kb_chat_conversation SET updated_at=NOW() WHERE id=?", conversationId);
            long duration = System.currentTimeMillis() - started;
            long completionTokens = Math.max(1, answer.length() / 4);
            trace(traceId, userId, conversationId, kbId, question, answer, "success", duration,
                    promptTokens, completionTokens, provider, sensitivity, model, null, null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("conversationId", conversationId);
            out.put("traceId", traceId);
            out.put("answer", answer);
            out.put("sources", sources);
            out.put("provider", provider);
            out.put("sensitivityLevel", sensitivity);
            out.put("model", model);
            out.put("promptTokens", promptTokens);
            out.put("completionTokens", completionTokens);
            return out;
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - started;
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            trace(traceId, userId, conversationId, kbId, question, null, "failed", duration,
                    promptTokens, 0, provider, sensitivity, model, "answer", message);
            if (e instanceof BusinessException business) throw business;
            if (localOnly) throw new BusinessException("本地推理服务暂不可用，已阻止回退到云端模型：" + message);
            throw new BusinessException("知识库问答失败：" + message);
        }
    }

    private String callLocalModel(Map<String, Object> config, String prompt) {
        String base = String.valueOf(config.get("localChatBaseUrl")).replaceAll("/+$", "");
        String endpoint = base.endsWith("/v1") ? base + "/chat/completions" : base + "/v1/chat/completions";
        String model = String.valueOf(config.get("localChatModel"));
        try {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofSeconds(5));
            factory.setReadTimeout(Duration.ofSeconds(120));
            RestTemplate rest = new RestTemplate(factory);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("stream", false);
            payload.put("temperature", 0.2);
            payload.put("messages", List.of(
                    Map.of("role", "system", "content", "你是严谨的企业知识库助手，只根据给定资料回答。"),
                    Map.of("role", "user", "content", prompt)));
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> response = rest.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
            JsonNode root = json.readTree(response.getBody());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (!content.isTextual() || content.asText().isBlank()) {
                throw new IllegalStateException("本地模型返回空回答");
            }
            return content.asText();
        } catch (Exception e) {
            throw new BusinessException("本地模型服务暂不可用（" + model + "），已阻止回退到云端模型");
        }
    }

    private String titleOfDocument(String documentId) {
        try {
            Object title = documents.getDocument(documentId).get("title");
            return title == null ? "文档" : String.valueOf(title);
        } catch (Exception e) {
            return "文档";
        }
    }

    private void trace(String traceId, Long userId, String conversationId, String kbId, String question,
                       String answer, String status, long duration, long promptTokens, long completionTokens,
                       String provider, String sensitivity, String model, String errorStage, String errorMessage) {
        try {
            jdbc.update("""
                    INSERT INTO ai_rag_trace
                      (trace_id,user_id,conversation_id,knowledge_base_id,question,answer,status,duration_ms,
                       prompt_tokens,completion_tokens,cost_cny,route_provider,sensitivity_level,model_name,
                       error_stage,error_message)
                    VALUES (?,?,?,?,?,?,?,?,?,?,0,?,?,?,?,?)
                    """, traceId, userId, conversationId, kbId, question, answer, status, duration,
                    promptTokens, completionTokens, provider, sensitivity, model, errorStage,
                    errorMessage == null ? null : errorMessage.substring(0, Math.min(1000, errorMessage.length())));
        } catch (Exception ignored) { }
    }

    private Map<String, Object> conversation(String id, Long userId) {
        try {
            return jdbc.queryForObject("SELECT * FROM kb_chat_conversation WHERE id=? AND user_id=? AND status='active'",
                    (rs, n) -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", rs.getString("id"));
                        row.put("knowledge_base_id", rs.getString("knowledge_base_id"));
                        return row;
                    }, id, userId);
        } catch (Exception e) {
            throw new BusinessException("对话不存在或无权访问");
        }
    }

    private void assertConversation(String id, Long userId) {
        conversation(id, userId);
    }

    private String text(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
