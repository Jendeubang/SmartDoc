package com.javaee.aiservice.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.faq.FaqLibraryService;
import com.javaee.aiservice.graph.GraphRagService;
import com.javaee.aiservice.preset.AgentPresetService;
import com.javaee.aiservice.preset.SafeWebSearchService;
import com.javaee.aiservice.rag.ConversationalQueryRewriter;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.PermissionAwareRagService;
import com.javaee.aiservice.rag.Reranker;
import com.javaee.common.config.security.TenantContext;
import com.javaee.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Deterministic enterprise knowledge-base Q&A service with:
 * - KB sensitivity & hybrid routing enforcement (zero cloud fallback for SENSITIVE/RESTRICTED)
 * - Guard 1 reindex lock check after sensitivity upgrade
 * - Multi-turn conversation history window
 * - SSE streaming support (native Ollama streaming + chunked cloud streaming)
 * - Accurate token & cost tracking in ai_rag_trace
 */
@Service
public class KbChatService {
    private static final int MAX_HISTORY_MESSAGES = 12;
    private static final int MAX_HISTORY_ITEM_CHARS = 1000;
    private static final BigDecimal CLOUD_PROMPT_PRICE_PER_1M = new BigDecimal("2.0");
    private static final BigDecimal CLOUD_COMPLETION_PRICE_PER_1M = new BigDecimal("3.0");
    private static final Pattern INLINE_CITATION_PATTERN = Pattern.compile("\\[\\d{1,2}\\]");

    private final JdbcTemplate jdbc;
    private final PermissionAwareRagService rag;
    private final DocumentServiceClient documents;
    private final HybridRoutingService routing;
    private final ChatService chat;

    @Autowired(required = false)
    private ConversationalQueryRewriter queryRewriter;

    @Autowired(required = false)
    private FaqLibraryService faqLibrary;

    @Autowired(required = false)
    private GraphRagService graphRagService;

    @Autowired(required = false)
    private AgentPresetService agentPresetService;

    @Autowired(required = false)
    private SafeWebSearchService safeWebSearchService;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.javaee.aiservice.feedback.QaFeedbackService qaFeedbackService;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient streamingHttp = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "kb-chat-stream");
        t.setDaemon(true);
        return t;
    });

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
                SELECT c.id, c.knowledge_base_id AS knowledgeBaseId, c.title, c.created_at AS createdAt,
                       c.updated_at AS updatedAt
                FROM kb_chat_conversation c
                WHERE c.user_id=? AND c.status='active'
                  AND EXISTS (SELECT 1 FROM kb_chat_message m WHERE m.conversation_id = c.id)
                ORDER BY c.updated_at DESC LIMIT 50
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
        return askWithStream(body, userId, null);
    }

    /**
     * Supports both blocking Q&A (onCumulativeText == null) and real-time token streaming
     * (e.g. Enterprise WeChat AI Bot long-connection streaming updates).
     */
    public Map<String, Object> askWithStream(Map<String, Object> body, Long userId, Consumer<String> onCumulativeText) {
        PreparedAsk prepared = prepareAsk(body, userId);
        try {
            String smallTalk = trySmallTalkReply(prepared.question);
            if (smallTalk != null) {
                return finalizeSmallTalkReply(prepared, smallTalk);
            }
            FaqLibraryService.FaqMatch faqHit = checkFaqDirectHit(prepared);
            if (faqHit != null) {
                return finalizeFaqDirectHit(prepared, faqHit);
            }
            RetrievalOutcome retrieval = retrieveAndBuildPrompt(prepared);
            String answer;
            long promptTokens = retrieval.estimatedPromptTokens;
            long completionTokens;
            if (retrieval.contextEmpty) {
                answer = noHitMessage();
                completionTokens = Math.max(1, answer.length() / 4);
                recordBlindspotQuietly(prepared, body);
            } else if (prepared.localOnly) {
                ModelReply reply;
                if (onCumulativeText != null) {
                    StringBuilder cumulative = new StringBuilder();
                    reply = streamLocalModel(prepared.config, retrieval.promptText, prepared.temperature, retrieval.historyRows, delta -> {
                        cumulative.append(delta);
                        onCumulativeText.accept(cumulative.toString());
                    });
                } else {
                    reply = callLocalModel(prepared.config, retrieval.promptText, prepared.temperature, retrieval.historyRows);
                }
                answer = reply.content;
                if (reply.promptTokens > 0) promptTokens = reply.promptTokens;
                completionTokens = reply.completionTokens > 0 ? reply.completionTokens : Math.max(1, answer.length() / 4);
            } else {
                answer = chat.callChatApi(retrieval.promptText);
                completionTokens = Math.max(1, answer.length() / 4);
            }
            if (!retrieval.contextEmpty && isNoHitAnswer(answer)) {
                recordBlindspotQuietly(prepared, body);
            }
            return finalizeSuccess(prepared, retrieval, answer, promptTokens, completionTokens);
        } catch (Exception e) {
            recordFailure(prepared, e);
            if (e instanceof BusinessException business) throw business;
            if (prepared.localOnly) throw new BusinessException("本地推理服务暂不可用，已阻止回退到云端模型：" + safeMessage(e));
            throw new BusinessException("知识库问答失败：" + safeMessage(e));
        }
    }

    /**
     * Streaming SSE endpoint so users see progressive tokens instead of waiting 15-30s on local Ollama.
     */
    public SseEmitter askStream(Map<String, Object> body, Long userId) {
        SseEmitter emitter = new SseEmitter(180_000L);
        PreparedAsk prepared;
        try {
            prepared = prepareAsk(body, userId);
        } catch (Exception e) {
            sendEventQuietly(emitter, "error", Map.of("message", safeMessage(e)));
            emitter.complete();
            return emitter;
        }
        SecurityContext capturedSecurity = SecurityContextHolder.getContext();
        String capturedTenant = TenantContext.get();
        String capturedRole = resolveCurrentRole(capturedSecurity);
        streamExecutor.submit(() -> {
            if (capturedSecurity != null) {
                SecurityContextHolder.setContext(capturedSecurity);
            }
            if (capturedTenant != null && !capturedTenant.isBlank()) {
                TenantContext.set(capturedTenant);
            }
            try {
                documents.runAsUser(userId, capturedRole, () -> {
                    try {
                        String smallTalk = trySmallTalkReply(prepared.question);
                        if (smallTalk != null) {
                            Map<String, Object> result = finalizeSmallTalkReply(prepared, smallTalk);
                            sendEventQuietly(emitter, "meta", result);
                            emitChunked(emitter, smallTalk);
                            sendEventQuietly(emitter, "done", result);
                            emitter.complete();
                            return null;
                        }
                        FaqLibraryService.FaqMatch faqHit = checkFaqDirectHit(prepared);
                        if (faqHit != null) {
                            Map<String, Object> result = finalizeFaqDirectHit(prepared, faqHit);
                            sendEventQuietly(emitter, "meta", result);
                            emitChunked(emitter, faqHit.answer());
                            sendEventQuietly(emitter, "done", result);
                            emitter.complete();
                            return null;
                        }
                        RetrievalOutcome retrieval = retrieveAndBuildPrompt(prepared);
                        Map<String, Object> meta = new LinkedHashMap<>();
                        meta.put("conversationId", prepared.conversationId);
                        meta.put("traceId", prepared.traceId);
                        meta.put("provider", prepared.provider);
                        meta.put("sensitivityLevel", prepared.sensitivity);
                        meta.put("model", prepared.model);
                        meta.put("spaceId", prepared.spaceId);
                        meta.put("spaceName", prepared.spaceName);
                        meta.put("targetKbIds", prepared.targetKbIds);
                        meta.put("mentionDocumentIds", prepared.mentionDocumentIds);
                        meta.put("expandedKeywords", retrieval.expandedKeywords);
                        meta.put("queryExpansionMode", retrieval.queryExpansionMode);
                        meta.put("parentChildApplied", retrieval.parentChildApplied);
                        if (retrieval.rewrittenQuery != null) {
                            meta.put("rewrittenQuery", retrieval.rewrittenQuery);
                            meta.put("queryRewriteMode", retrieval.queryRewriteMode);
                        }
                        if (retrieval.graphTriples != null && !retrieval.graphTriples.isEmpty()) {
                            meta.put("graphTriples", retrieval.graphTriples);
                        }
                        if (prepared.presetName != null) meta.put("presetName", prepared.presetName);
                        meta.put("webSearchUsed", retrieval.webSearchUsed);
                        meta.put("webSearchBlocked", retrieval.webSearchBlocked);
                        if (retrieval.webSearchBlockReason != null) meta.put("webSearchBlockReason", retrieval.webSearchBlockReason);
                        meta.put("sources", retrieval.sources);
                        sendEventQuietly(emitter, "meta", meta);

                        String answer;
                        long promptTokens = retrieval.estimatedPromptTokens;
                        long completionTokens;
                        if (retrieval.contextEmpty) {
                            answer = noHitMessage();
                            sendEventQuietly(emitter, "delta", Map.of("text", answer));
                            completionTokens = Math.max(1, answer.length() / 4);
                            recordBlindspotQuietly(prepared, body);
                        } else if (prepared.localOnly) {
                            ModelReply reply = streamLocalModel(prepared.config, retrieval.promptText, prepared.temperature, retrieval.historyRows,
                                    delta -> sendEventQuietly(emitter, "delta", Map.of("text", delta)));
                            answer = reply.content;
                            if (reply.promptTokens > 0) promptTokens = reply.promptTokens;
                            completionTokens = reply.completionTokens > 0 ? reply.completionTokens : Math.max(1, answer.length() / 4);
                        } else {
                            answer = chat.callChatApi(retrieval.promptText);
                            emitChunked(emitter, answer);
                            completionTokens = Math.max(1, answer.length() / 4);
                        }
                        if (!retrieval.contextEmpty && isNoHitAnswer(answer)) {
                            recordBlindspotQuietly(prepared, body);
                        }
                        Map<String, Object> result = finalizeSuccess(prepared, retrieval, answer, promptTokens, completionTokens);
                        sendEventQuietly(emitter, "done", result);
                        emitter.complete();
                    } catch (Exception e) {
                        recordFailure(prepared, e);
                        String msg = (e instanceof BusinessException) ? e.getMessage()
                                : (prepared.localOnly ? "本地推理服务暂不可用，已阻止回退到云端模型：" + safeMessage(e)
                                : "知识库问答失败：" + safeMessage(e));
                        sendEventQuietly(emitter, "error", Map.of("message", msg, "traceId", prepared.traceId));
                        emitter.complete();
                    }
                    return null;
                });
            } finally {
                TenantContext.clear();
                SecurityContextHolder.clearContext();
            }
        });
        return emitter;
    }

    private String resolveCurrentRole(SecurityContext security) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            String roleHeader = attrs.getRequest().getHeader("X-Role");
            if (roleHeader != null && !roleHeader.isBlank()) {
                return roleHeader.trim();
            }
        }
        if (security != null) {
            Authentication auth = security.getAuthentication();
            if (auth != null && auth.getAuthorities() != null) {
                boolean isAdmin = auth.getAuthorities().stream()
                        .anyMatch(a -> "ROLE_ADMIN".equalsIgnoreCase(a.getAuthority())
                                || "admin".equalsIgnoreCase(a.getAuthority()));
                if (isAdmin) return "admin";
            }
        }
        return "user";
    }

    /**
     * Direct programmatic entry for trusted channels (e.g. WeCom Bot) that already resolved the active local user.
     */
    public Map<String, Object> askWithLocalUser(String question, String kbId, Long userId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", question);
        body.put("knowledgeBaseId", kbId == null || kbId.isBlank() ? resolveFirstActiveKbId() : kbId);
        return ask(body, userId);
    }

    private PreparedAsk prepareAsk(Map<String, Object> body, Long userId) {
        String question = text(body.get("question"));
        if (question == null) throw new BusinessException("请输入问题");
        if (question.length() > 8000) throw new BusinessException("问题不能超过8000个字符");
        String conversationId = text(body.get("conversationId"));
        String kbId = text(body.get("knowledgeBaseId"));
        String spaceId = text(body.get("spaceId"));
        String spaceName = resolveSpaceName(spaceId);
        List<String> requestedKbIds = extractStringList(body.get("knowledgeBaseIds"));
        List<String> mentionDocumentIds = extractStringList(body.get("mentionDocumentIds"));
        String chatMode = "general".equalsIgnoreCase(text(body.get("chatMode"))) ? "general" : "kb";
        String presetId = text(body.get("presetId"));
        boolean webSearchRequested = Boolean.TRUE.equals(body.get("webSearchEnabled"))
                || "true".equalsIgnoreCase(String.valueOf(body.get("webSearchEnabled")));
        String presetName = null;
        String presetSystemPrompt = null;
        double temperature = 0.2;
        if (presetId != null && agentPresetService != null) {
            try {
                Map<String, Object> preset = agentPresetService.getPreset(presetId);
                if (preset != null) {
                    presetName = text(preset.get("name"));
                    presetSystemPrompt = text(preset.get("systemPrompt"));
                    if (preset.get("temperature") instanceof Number n) temperature = n.doubleValue();
                    if (!body.containsKey("webSearchEnabled") && Boolean.TRUE.equals(preset.get("webSearchEnabled"))) {
                        webSearchRequested = true;
                    }
                }
            } catch (Exception ignored) { }
        }

        if (conversationId != null) {
            Map<String, Object> conv = conversation(conversationId, userId);
            if (kbId == null && requestedKbIds.isEmpty()) kbId = text(conv.get("knowledge_base_id"));
        }

        List<String> targetKbIds = resolveTargetKnowledgeBases(kbId, requestedKbIds, spaceId, userId);
        if (targetKbIds.isEmpty()) {
            String fallback = resolveFirstActiveKbId();
            targetKbIds = fallback.isBlank() ? List.of() : List.of(fallback);
        }
        String primaryKbId = targetKbIds.size() == 1 ? targetKbIds.get(0) : "__ALL__";

        // Fail-closed: compute HIGHEST sensitivity across all target KBs so ANY sensitive KB locks local-only!
        String highestSensitivity = "PUBLIC";
        boolean anyReindexRequired = false;
        for (String id : targetKbIds) {
            Map<String, Object> kb = documents.getKnowledgeBase(id);
            String level = routing.normalizeLevel(kb.get("sensitivityLevel") == null
                    ? "RESTRICTED" : String.valueOf(kb.get("sensitivityLevel")));
            highestSensitivity = maxSensitivity(highestSensitivity, level);
            if (Boolean.TRUE.equals(kb.get("reindexRequired"))) {
                anyReindexRequired = true;
            }
        }
        String sensitivity = highestSensitivity;
        Map<String, Object> config = routing.getConfig();
        boolean localOnly = routing.requiresLocal(sensitivity, config);

        // Guard 1 enforcement: block Q&A if any sensitive target KB has not finished local reindexing.
        if (localOnly && anyReindexRequired) {
            throw new BusinessException("所选知识库包含密级已变更为涉密的库，请先清理云端旧索引并完成本地重建索引后再提问");
        }

        String provider = localOnly ? "local" : "cloud";
        String model = localOnly ? String.valueOf(config.getOrDefault("localChatModel", "qwen2.5:3b")) : "deepseek-chat";
        String traceId = UUID.randomUUID().toString();
        long started = System.currentTimeMillis();
        boolean existingConv = conversationId != null;
        if (conversationId == null) {
            String title = question.length() > 48 ? question.substring(0, 48) : question;
            conversationId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO kb_chat_conversation (id,user_id,knowledge_base_id,title) VALUES (?,?,?,?)",
                    conversationId, userId, primaryKbId, title);
        } else {
            assertConversation(conversationId, userId);
            jdbc.update("UPDATE kb_chat_conversation SET knowledge_base_id=?, updated_at=NOW() WHERE id=?", primaryKbId, conversationId);
        }
        return new PreparedAsk(userId, conversationId, existingConv, primaryKbId, targetKbIds, mentionDocumentIds,
                spaceId, spaceName, chatMode, presetId, presetName, presetSystemPrompt, temperature, webSearchRequested,
                question, sensitivity, config, localOnly, provider, model, traceId, started);
    }

    static String maxSensitivity(String a, String b) {
        return sensitivityRank(b) > sensitivityRank(a) ? b : a;
    }

    private static int sensitivityRank(String level) {
        if (level == null) return 4;
        return switch (level.toUpperCase()) {
            case "PUBLIC" -> 1;
            case "INTERNAL" -> 2;
            case "SENSITIVE" -> 3;
            default -> 4;
        };
    }

    private List<String> resolveTargetKnowledgeBases(String kbId, List<String> requestedKbIds,
                                                     String spaceId, Long userId) {
        if (requestedKbIds != null && !requestedKbIds.isEmpty()) {
            return requestedKbIds.stream().filter(s -> s != null && !s.isBlank() && !"__ALL__".equals(s)).distinct().toList();
        }
        if (kbId != null && !"__ALL__".equals(kbId)) {
            return List.of(kbId);
        }
        // 联合检索：按企微部门与个人授权动态解析当前用户有权访问的全部知识库（无需空间挂载）
        try {
            List<String> roleRows = jdbc.query(
                    "SELECT role, dept_id FROM `user` WHERE id=? AND status=1",
                    (rs, n) -> (rs.getString("role") == null ? "" : rs.getString("role")) + "|" + (rs.getString("dept_id") == null ? "" : rs.getString("dept_id")),
                    userId);
            if (roleRows.isEmpty()) return List.of();
            String[] parts = roleRows.get(0).split("\\|", -1);
            boolean isAdmin = "admin".equalsIgnoreCase(parts[0]);
            String deptId = parts.length > 1 && !parts[1].isBlank() ? parts[1] : null;
            if (isAdmin) {
                return jdbc.query("SELECT id FROM knowledge_base WHERE deleted = 0 ORDER BY updated_at DESC LIMIT 30",
                        (rs, n) -> rs.getString("id"));
            }
            return jdbc.query("""
                    SELECT DISTINCT k.id FROM knowledge_base k
                    LEFT JOIN kb_permission kp ON kp.knowledge_base_id = k.id
                    LEFT JOIN sys_department sd ON sd.id = ? AND sd.status = 1
                    WHERE k.deleted = 0
                      AND (k.owner_user_id = ?
                           OR k.visibility = 'ORGANIZATION'
                           OR (kp.subject_type = 'USER' AND kp.subject_id = ?)
                           OR (? IS NOT NULL AND kp.subject_type = 'DEPT' AND kp.subject_id = ?)
                           OR (sd.parent_id IS NOT NULL AND kp.subject_type = 'DEPT' AND kp.subject_id = sd.parent_id))
                    LIMIT 30
                    """, (rs, n) -> rs.getString("id"), deptId, userId, String.valueOf(userId), deptId, deptId);
        } catch (Exception e) {
            String fallback = resolveFirstActiveKbId();
            return fallback.isBlank() ? List.of() : List.of(fallback);
        }
    }

    private String resolveFirstActiveKbId() {
        try {
            List<String> rows = jdbc.query(
                    "SELECT id FROM knowledge_base WHERE deleted = 0 ORDER BY CASE WHEN visibility='ORGANIZATION' THEN 0 ELSE 1 END, updated_at DESC LIMIT 1",
                    (rs, n) -> rs.getString("id"));
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) return rows.get(0);
        } catch (Exception ignored) { }
        return "";
    }

    private List<String> extractStringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                String s = String.valueOf(item).trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    private String resolveSpaceName(String spaceId) {
        if (spaceId == null || spaceId.isBlank()) return null;
        try {
            List<String> names = jdbc.query(
                    "SELECT name FROM kb_space WHERE id=? AND deleted_at IS NULL LIMIT 1",
                    (rs, n) -> rs.getString("name"), spaceId);
            return names.isEmpty() ? null : names.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private RetrievalOutcome retrieveAndBuildPrompt(PreparedAsk prepared) {
        List<Map<String, Object>> historyRows = prepared.existingConversation
                ? loadRecentHistoryRows(prepared.conversationId) : List.of();
        if ("general".equals(prepared.chatMode)) {
            String historyBlock = formatHistoryBlock(historyRows);
            String roleInstruction = (prepared.presetSystemPrompt != null && !prepared.presetSystemPrompt.isBlank())
                    ? prepared.presetSystemPrompt
                    : "你是面向公司老板与员工的企业办公智能助手。请用通俗、清晰、得体的职场语言直接回答问题（如起草通知、撰写周报、整理汇报要点、头脑风暴或日常咨询），先给结论再分点展开，并保持多轮上下文连贯。";
            String promptText = """
                    %s
                    %s
                    【当前用户问题】
                    %s
                    """.formatted(roleInstruction, historyBlock, prepared.question);
            return new RetrievalOutcome(List.of(), promptText, false, Math.max(1, promptText.length() / 4),
                    List.of(), "none", false, null, "none", List.of(), false, false, null, historyRows);
        }
        String retrievalQuery = prepared.question;
        String rewrittenQuery = null;
        String queryRewriteMode = "none";
        if (queryRewriter != null && !historyRows.isEmpty()) {
            ConversationalQueryRewriter.RewriteResult rw = queryRewriter.rewrite(
                    prepared.question, historyRows, prepared.localOnly, prepared.config);
            if (rw.rewritten() && rw.query() != null && !rw.query().isBlank()) {
                retrievalQuery = rw.query();
                rewrittenQuery = rw.query();
                queryRewriteMode = rw.mode();
            }
        }

        List<Map<String, Object>> hits;
        boolean multiScope = prepared.targetKbIds.size() > 1 || !prepared.mentionDocumentIds.isEmpty();
        int multiTopK = prepared.localOnly ? 4 : 6;
        int singleTopK = prepared.localOnly ? 3 : 5;
        if (multiScope) {
            hits = prepared.localOnly
                    ? rag.localHybridSearchMulti(retrievalQuery, multiTopK, prepared.targetKbIds, prepared.mentionDocumentIds)
                    : rag.hybridSearchWithRerankMulti(retrievalQuery, multiTopK, prepared.targetKbIds, prepared.mentionDocumentIds,
                            Reranker.RerankStrategy.HYBRID, DocumentSegmenter.StrategyType.CHAPTER);
        } else {
            hits = prepared.localOnly
                    ? rag.localHybridSearch(retrievalQuery, singleTopK, prepared.targetKbIds.get(0))
                    : rag.hybridSearchWithRerank(retrievalQuery, singleTopK, prepared.targetKbIds.get(0),
                            Reranker.RerankStrategy.HYBRID, DocumentSegmenter.StrategyType.CHAPTER);
        }
        List<Map<String, Object>> sources = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        List<String> expandedKeywords = List.of();
        String queryExpansionMode = "none";
        boolean parentChildApplied = false;
        int index = 1;
        int maxSnippetChars = prepared.localOnly ? 750 : 1200;
        for (Map<String, Object> hit : hits) {
            if (expandedKeywords.isEmpty() && hit.get("expandedKeywords") instanceof List<?> list && !list.isEmpty()) {
                expandedKeywords = list.stream().map(String::valueOf).toList();
            }
            if ("none".equals(queryExpansionMode) && hit.get("queryExpansionMode") != null) {
                queryExpansionMode = String.valueOf(hit.get("queryExpansionMode"));
            }
            if (Boolean.TRUE.equals(hit.get("parentExpanded"))) {
                parentChildApplied = true;
            }
            String documentId = hit.get("documentId") == null ? String.valueOf(hit.get("id")) : String.valueOf(hit.get("documentId"));
            String snippet = text(hit.get("content"));
            if (snippet == null) continue;
            if (snippet.length() > maxSnippetChars) snippet = snippet.substring(0, maxSnippetChars);
            String childPreview = text(hit.get("matchedChildSnippet"));
            String cardSnippet = childPreview != null ? childPreview : snippet;
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("index", index);
            source.put("documentId", documentId);
            source.put("segmentId", hit.get("id"));
            source.put("title", titleOfDocument(documentId));
            source.put("parentTitle", hit.get("parentTitle"));
            source.put("parentExpanded", Boolean.TRUE.equals(hit.get("parentExpanded")));
            source.put("fullContent", snippet);
            source.put("snippet", cardSnippet.length() > 420 ? cardSnippet.substring(0, 420) : cardSnippet);
            source.put("score", hit.getOrDefault("finalScore", hit.getOrDefault("similarity", 0)));
            sources.add(source);
            context.append("[").append(index).append("] 《").append(source.get("title")).append("》\n")
                    .append(snippet).append("\n\n");
            index++;
        }
        GraphRagService.GraphContext graphCtx = (graphRagService != null)
                ? graphRagService.queryRelatedContext(retrievalQuery, prepared.targetKbIds)
                : new GraphRagService.GraphContext(List.of(), "");
        SafeWebSearchService.WebSearchResult webRes = (safeWebSearchService != null)
                ? safeWebSearchService.searchIfAllowed(retrievalQuery, prepared.webSearchRequested, prepared.localOnly)
                : SafeWebSearchService.WebSearchResult.disabled();
        if (webRes.used()) {
            for (SafeWebSearchService.WebSnippet ws : webRes.snippets()) {
                Map<String, Object> webSrc = new LinkedHashMap<>();
                webSrc.put("index", index);
                webSrc.put("documentId", null);
                webSrc.put("segmentId", "web-" + index);
                webSrc.put("title", "🌐 公网参考：" + ws.title());
                webSrc.put("parentTitle", ws.url());
                webSrc.put("fullContent", ws.snippet() + (ws.url() != null && !ws.url().isBlank() ? "\n来源：" + ws.url() : ""));
                webSrc.put("snippet", ws.snippet().length() > 360 ? ws.snippet().substring(0, 360) : ws.snippet());
                webSrc.put("score", 0.75);
                sources.add(webSrc);
                index++;
            }
        }
        boolean hasHistory = historyRows != null && !historyRows.isEmpty();
        if (context.length() == 0 && graphCtx.isEmpty() && !webRes.used() && !hasHistory) {
            return new RetrievalOutcome(sources, "", true, 0, expandedKeywords, queryExpansionMode,
                    parentChildApplied, rewrittenQuery, queryRewriteMode, List.of(),
                    webRes.used(), webRes.blocked(), webRes.blockReason(), List.of());
        }
        String historyBlock = formatHistoryBlock(historyRows);
        String graphBlock = graphCtx.isEmpty() ? "" : ("\n【知识图谱多跳关联事实】\n" + graphCtx.formattedBlock() + "\n");
        String webBlock = webRes.used() ? ("\n【公网补充参考（仅非涉密库开启）】\n" + webRes.formattedBlock() + "\n") : "";
        String roleInstruction = (prepared.presetSystemPrompt != null && !prepared.presetSystemPrompt.isBlank())
                ? prepared.presetSystemPrompt
                : """
                  你是面向公司管理层与员工的企业内部知识助手。请严格遵循以下回答规范：
                  1. 结论先行、排版清晰：
                     - 单个问题直接给明确结论，关键数字、金额、天数、截止时间与审批节点用加粗标出，超过两点时分条列出；
                     - 当用户一次提出 2 个及以上子问题时，必须严格按提问顺序用编号列表（1.、2.、3. ……）逐问分行作答，每条独立一行并先写简短问题小标题（格式如：1. **请假审批**：……），每条之间换行分隔，严禁把多个问题的答案挤在同一段文字里；
                  2. 逐问必答、严守公司资料边界：不得遗漏任何一个子问题——
                     - 资料中明确写到的公司制度/业务问题，直接给出准确答案并在对应句末标 [1]；
                     - 客观明确的通用常识或简单算术问题（如数学计算等），可直接给出正确答案（不要加引用编号）；
                     - 涉及公司内部规定、个人隐私或资料中未收录/无权查看的子问题，必须在该条目中直白说明“目前公司资料中暂未查到相关信息”或“无法判断/暂无查看权限”，绝不编造，也不要给未查到的句子加引用编号；
                  3. 禁止机器腔与技术术语：严禁出现“根据您提供的知识库片段”“根据检索结果”“综上所述”“希望对您有所帮助”等套话，也不要提及模型、向量检索、路由等内部技术词。
                  """.trim();
        String promptText = """
                %s
                %s%s%s
                【参考资料】
                %s
                【问题】
                %s
                """.formatted(roleInstruction,
                historyBlock, graphBlock, webBlock,
                context.length() == 0 ? "（未查到相关公司资料；若前文对话有提到请结合上文回答，否则直接告知暂未查到相关资料）" : context.toString(),
                prepared.question);
        return new RetrievalOutcome(sources, promptText, false, Math.max(1, promptText.length() / 4),
                expandedKeywords, queryExpansionMode, parentChildApplied, rewrittenQuery, queryRewriteMode,
                graphCtx.triples(), webRes.used(), webRes.blocked(), webRes.blockReason(), historyRows);
    }

    private List<Map<String, Object>> loadRecentHistoryRows(String conversationId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT role, content FROM kb_chat_message
                    WHERE conversation_id=?
                    ORDER BY id DESC LIMIT ?
                    """, conversationId, MAX_HISTORY_MESSAGES * 2);
            if (rows.isEmpty()) return List.of();
            List<Map<String, Object>> ordered = new ArrayList<>(rows);
            Collections.reverse(ordered);
            List<Map<String, Object>> healthy = filterHealthyHistory(ordered);
            if (healthy.size() > MAX_HISTORY_MESSAGES) {
                return new ArrayList<>(healthy.subList(healthy.size() - MAX_HISTORY_MESSAGES, healthy.size()));
            }
            return healthy;
        } catch (Exception e) {
            return List.of();
        }
    }

    static boolean isDegradedReply(String answer) {
        if (answer == null || answer.isBlank()) return true;
        String t = answer.trim();
        String[] markers = {
                "AI 生成失败", "AI生成失败", "抱歉，处理您的问题时出现了异常", "抱歉，我暂时无法回答",
                "抱歉，回答已被取消", "本地推理服务暂不可用", "本地模型服务暂不可用",
                "知识库问答失败", "目前公司资料中暂未查到", "当前问题涉及你没有权限访问",
                "已切换为文件搜索模式"
        };
        for (String m : markers) {
            if (t.startsWith(m) || (m.equals("已切换为文件搜索模式") && t.contains(m))) {
                return true;
            }
        }
        return false;
    }

    static List<Map<String, Object>> filterHealthyHistory(List<Map<String, Object>> ordered) {
        if (ordered == null || ordered.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : ordered) {
            String role = String.valueOf(row.get("role"));
            String content = row.get("content") == null ? "" : String.valueOf(row.get("content"));
            if ("assistant".equalsIgnoreCase(role) && isDegradedReply(content)) {
                if (!out.isEmpty() && "user".equalsIgnoreCase(String.valueOf(out.get(out.size() - 1).get("role")))) {
                    out.remove(out.size() - 1);
                }
                continue;
            }
            out.add(row);
        }
        return out;
    }

    private String formatHistoryBlock(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n【多轮对话记忆（请保持上下文连贯，记住前文用户偏好、设定与已讨论内容）】\n");
        for (Map<String, Object> row : rows) {
            String role = "user".equals(String.valueOf(row.get("role"))) ? "用户" : "助手";
            String content = String.valueOf(row.get("content"));
            if (content.length() > MAX_HISTORY_ITEM_CHARS) content = content.substring(0, MAX_HISTORY_ITEM_CHARS) + "...";
            sb.append(role).append("：").append(content).append("\n");
        }
        sb.append("\n");
        return sb.toString();
    }

    static List<Map<String, String>> buildMultiTurnMessages(List<Map<String, Object>> historyRows, String currentPrompt) {
        List<Map<String, String>> msgs = new ArrayList<>();
        msgs.add(Map.of("role", "system", "content",
                "你是面向公司管理层与员工的企业内部知识助手。回答要求：结论先行、简明扼要、重点数字与流程加粗；严格依据公司资料作答并标 [1]，查不到或无权限的直接坦诚说明，绝不编造；严禁使用“根据您提供的知识库片段”“综上所述”“希望对您有所帮助”等机器套话。"));
        if (historyRows != null) {
            for (Map<String, Object> row : historyRows) {
                String rawRole = String.valueOf(row.get("role"));
                String role = "user".equalsIgnoreCase(rawRole) ? "user" : "assistant";
                String content = row.get("content") == null ? "" : String.valueOf(row.get("content")).trim();
                if (content.isEmpty()) continue;
                if (content.length() > MAX_HISTORY_ITEM_CHARS) {
                    content = content.substring(0, MAX_HISTORY_ITEM_CHARS) + "...";
                }
                msgs.add(Map.of("role", role, "content", content));
            }
        }
        msgs.add(Map.of("role", "user", "content", currentPrompt));
        return msgs;
    }

    private Map<String, Object> finalizeSuccess(PreparedAsk prepared, RetrievalOutcome retrieval,
                                                String answer, long promptTokens, long completionTokens) throws Exception {
        List<Map<String, Object>> sources = retrieval.sources;
        jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                prepared.conversationId, "user", prepared.question, null, prepared.traceId);
        jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                prepared.conversationId, "assistant", answer, json.writeValueAsString(sources), prepared.traceId);
        jdbc.update("UPDATE kb_chat_conversation SET updated_at=NOW() WHERE id=?", prepared.conversationId);
        long duration = System.currentTimeMillis() - prepared.started;
        BigDecimal costCny = estimateCostCny(prepared.localOnly, promptTokens, completionTokens);
        trace(prepared.traceId, prepared.userId, prepared.conversationId, prepared.kbId, prepared.question, answer,
                "success", duration, promptTokens, completionTokens, costCny, prepared.provider, prepared.sensitivity,
                prepared.model, null, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", prepared.conversationId);
        out.put("traceId", prepared.traceId);
        out.put("answer", answer);
        out.put("sources", sources);
        out.put("provider", prepared.provider);
        out.put("sensitivityLevel", prepared.sensitivity);
        out.put("model", prepared.model);
        out.put("spaceId", prepared.spaceId);
        out.put("spaceName", prepared.spaceName);
        out.put("targetKbIds", prepared.targetKbIds);
        out.put("mentionDocumentIds", prepared.mentionDocumentIds);
        out.put("expandedKeywords", retrieval.expandedKeywords);
        out.put("queryExpansionMode", retrieval.queryExpansionMode);
        out.put("parentChildApplied", retrieval.parentChildApplied);
        if (retrieval.rewrittenQuery != null) {
            out.put("rewrittenQuery", retrieval.rewrittenQuery);
            out.put("queryRewriteMode", retrieval.queryRewriteMode);
        }
        if (retrieval.graphTriples != null && !retrieval.graphTriples.isEmpty()) {
            out.put("graphTriples", retrieval.graphTriples);
        }
        if (prepared.presetName != null) out.put("presetName", prepared.presetName);
        out.put("webSearchUsed", retrieval.webSearchUsed);
        out.put("webSearchBlocked", retrieval.webSearchBlocked);
        if (retrieval.webSearchBlockReason != null) out.put("webSearchBlockReason", retrieval.webSearchBlockReason);
        out.put("promptTokens", promptTokens);
        out.put("completionTokens", completionTokens);
        out.put("costCny", costCny);
        return out;
    }

    private FaqLibraryService.FaqMatch checkFaqDirectHit(PreparedAsk prepared) {
        if ("general".equals(prepared.chatMode) || faqLibrary == null || !prepared.mentionDocumentIds.isEmpty()) return null;
        return faqLibrary.findDirectHit(prepared.question, prepared.targetKbIds);
    }

    private static final java.util.regex.Pattern KB_DOMAIN_HINT = java.util.regex.Pattern.compile(
            "(?i)(知识库|文档|文件|资料|制度|规范|标准|规程|流程|手册|报告|群聊|日报|周报|月报|微盘|会议|纪要|审批|部门|公司|项目|产品|报销|请假|考勤|员工|同事|客户|订单|合同|编号|型号|报价|价格|库存|设备|故障|sop|erp|crm|oa|pdf|word|excel|[a-z]{2,}-\\d+)");

    public static String trySmallTalkReply(String rawQuestion) {
        if (rawQuestion == null) return null;
        String trimmed = rawQuestion.trim();
        if (trimmed.isEmpty() || trimmed.length() > 60) return null;
        // 命中企业知识库领域关键词时绝不短路，必须走完整检索链路
        if (KB_DOMAIN_HINT.matcher(trimmed).find()) return null;

        String q = trimmed.replaceAll("[\\s，。！？!?,\\.～~]+", "").toLowerCase();
        if (q.isEmpty()) return null;
        if (q.matches("^(你好|您好|你好呀|你好啊|哈喽|嗨|在吗|在不在|早上好|早安|上午好|中午好|下午好|晚上好|晚安|hello|hi|hey)$")) {
            return "您好！我是您的企业智能助手，可以帮您查公司制度、找业务资料、整理汇报要点或解答日常办公问题。请问有什么可以帮您？";
        }
        if (q.matches("^(谢谢|谢谢你|非常感谢|多谢|辛苦了|感谢|thanks|thankyou)$")) {
            return "不客气！随时为您效劳，如果还需要查制度、找资料或整理文档内容，直接告诉我就行。";
        }
        if (q.matches("^(再见|拜拜|bye|byebye|88|886)$")) {
            return "好的，再见！有需要随时回来找我。";
        }
        if (q.matches("^(请问)?(你|您)?(是谁|叫什么|叫什么名字|能做什么|可以做什么|会做什么|有什么功能|介绍一下你自己|自我介绍|是什么模型|用的什么模型)$")) {
            return "我是 SmartDoc 企业智能知识助手，专门为公司管理层和员工提供内部制度查询、文档问答、要点总结和日常办公辅助。您可以直接提问，比如问我报销标准、请假流程，或者让我帮您整理一份汇报提纲。";
        }
        // 纯四则运算零 Token 快路（如 "(12+8)*3 等于多少？" / "100除以4"）
        return tryEvaluateArithmetic(trimmed);
    }

    static String tryEvaluateArithmetic(String raw) {
        if (raw == null || raw.isBlank()) return null;
        java.util.regex.Matcher numCheck = java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)?").matcher(raw);
        int nums = 0;
        while (numCheck.find()) nums++;
        if (nums < 2) return null;
        if (!java.util.regex.Pattern.compile("[+\\-*/×÷]|加|减|乘以|乘|除以|除").matcher(raw).find()) return null;

        String leftover = raw.replaceAll("(?i)(请问|帮我|请帮我|麻烦|算一下|算一算|计算一下|计算|求一下|求|等于几|等于多少|是多少|得几|得多少|等于|的结果|乘以|除以|[+\\-*/×÷=()（）加减乘除]|[?？。，,!！]|多少|几|吗|呢|呀|啊|吧|\\d+(?:\\.\\d+)?|\\s+)", "");
        if (!leftover.isEmpty()) return null;

        String expr = raw
                .replaceAll("(请问|帮我|请帮我|麻烦|算一下|算一算|计算一下|计算|求一下|求|等于几|等于多少|是多少|得几|得多少|等于|的结果|多少|几|吗|呢|呀|啊|吧|[?？。，,!！])", "")
                .replace("×", "*").replace("÷", "/")
                .replace("乘以", "*").replace("除以", "/")
                .replace("加", "+").replace("减", "-")
                .replace("乘", "*").replace("除", "/")
                .replace("（", "(").replace("）", ")")
                .replaceAll("\\s+", "");
        if (expr.endsWith("=")) expr = expr.substring(0, expr.length() - 1);
        if (!expr.matches("^[0-9.+\\-*/()]+$")) return null;
        try {
            double val = evalArithmeticExpr(expr);
            if (!Double.isFinite(val)) return "计算出错：除数不能为 0。";
            java.math.BigDecimal bd = java.math.BigDecimal.valueOf(val)
                    .setScale(6, java.math.RoundingMode.HALF_UP)
                    .stripTrailingZeros();
            return "计算结果：**" + bd.toPlainString() + "**";
        } catch (Exception e) {
            return null;
        }
    }

    private static double evalArithmeticExpr(String s) {
        final int[] pos = {0};
        final class Parser {
            double parseExpr() {
                double x = parseTerm();
                while (pos[0] < s.length()) {
                    char c = s.charAt(pos[0]);
                    if (c == '+') { pos[0]++; x += parseTerm(); }
                    else if (c == '-') { pos[0]++; x -= parseTerm(); }
                    else break;
                }
                return x;
            }
            double parseTerm() {
                double x = parseFactor();
                while (pos[0] < s.length()) {
                    char c = s.charAt(pos[0]);
                    if (c == '*') { pos[0]++; x *= parseFactor(); }
                    else if (c == '/') {
                        pos[0]++;
                        double d = parseFactor();
                        if (d == 0.0) throw new ArithmeticException("div by zero");
                        x /= d;
                    } else break;
                }
                return x;
            }
            double parseFactor() {
                if (pos[0] >= s.length()) throw new IllegalArgumentException("eof");
                char c = s.charAt(pos[0]);
                if (c == '+') { pos[0]++; return parseFactor(); }
                if (c == '-') { pos[0]++; return -parseFactor(); }
                if (c == '(') {
                    pos[0]++;
                    double x = parseExpr();
                    if (pos[0] < s.length() && s.charAt(pos[0]) == ')') pos[0]++;
                    else throw new IllegalArgumentException("missing )");
                    return x;
                }
                int start = pos[0];
                while (pos[0] < s.length() && (Character.isDigit(s.charAt(pos[0])) || s.charAt(pos[0]) == '.')) {
                    pos[0]++;
                }
                if (start == pos[0]) throw new IllegalArgumentException("unexpected char: " + c);
                return Double.parseDouble(s.substring(start, pos[0]));
            }
        }
        Parser p = new Parser();
        double res = p.parseExpr();
        if (pos[0] != s.length()) throw new IllegalArgumentException("trailing chars");
        return res;
    }

    private Map<String, Object> finalizeSmallTalkReply(PreparedAsk prepared, String answer) throws Exception {
        jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                prepared.conversationId, "user", prepared.question, null, prepared.traceId);
        jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                prepared.conversationId, "assistant", answer, "[]", prepared.traceId);
        jdbc.update("UPDATE kb_chat_conversation SET updated_at=NOW() WHERE id=?", prepared.conversationId);
        long duration = System.currentTimeMillis() - prepared.started;
        trace(prepared.traceId, prepared.userId, prepared.conversationId, prepared.kbId, prepared.question,
                answer, "success", duration, 0, 0, BigDecimal.ZERO, "assistant-greeting", prepared.sensitivity,
                "instant-greeting", null, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", prepared.conversationId);
        out.put("traceId", prepared.traceId);
        out.put("answer", answer);
        out.put("sources", List.of());
        out.put("provider", "assistant-greeting");
        out.put("sensitivityLevel", prepared.sensitivity);
        out.put("model", "instant-greeting");
        out.put("spaceId", prepared.spaceId);
        out.put("spaceName", prepared.spaceName);
        out.put("promptTokens", 0L);
        out.put("completionTokens", 0L);
        out.put("costCny", BigDecimal.ZERO);
        return out;
    }

    private Map<String, Object> finalizeFaqDirectHit(PreparedAsk prepared, FaqLibraryService.FaqMatch faqHit) throws Exception {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("index", 1);
        source.put("documentId", null);
        source.put("segmentId", faqHit.id());
        source.put("title", "FAQ 标准问答：" + faqHit.standardQuestion());
        source.put("parentTitle", "FAQ 零幻觉直出");
        source.put("fullContent", "标准问：" + faqHit.standardQuestion() + "\n标准答案：" + faqHit.answer());
        source.put("snippet", faqHit.answer().length() > 360 ? faqHit.answer().substring(0, 360) : faqHit.answer());
        source.put("score", faqHit.score());
        List<Map<String, Object>> sources = List.of(source);

        jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                prepared.conversationId, "user", prepared.question, null, prepared.traceId);
        jdbc.update("INSERT INTO kb_chat_message (conversation_id,role,content,sources_json,trace_id) VALUES (?,?,?,?,?)",
                prepared.conversationId, "assistant", faqHit.answer(), json.writeValueAsString(sources), prepared.traceId);
        jdbc.update("UPDATE kb_chat_conversation SET updated_at=NOW() WHERE id=?", prepared.conversationId);

        long duration = System.currentTimeMillis() - prepared.started;
        trace(prepared.traceId, prepared.userId, prepared.conversationId, faqHit.knowledgeBaseId(), prepared.question,
                faqHit.answer(), "success", duration, 0, 0, BigDecimal.ZERO, "faq-direct", prepared.sensitivity,
                "zero-hallucination-faq", null, null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", prepared.conversationId);
        out.put("traceId", prepared.traceId);
        out.put("answer", faqHit.answer());
        out.put("sources", sources);
        out.put("provider", "faq-direct");
        out.put("sensitivityLevel", prepared.sensitivity);
        out.put("model", "zero-hallucination-faq");
        out.put("spaceId", prepared.spaceId);
        out.put("spaceName", prepared.spaceName);
        out.put("targetKbIds", prepared.targetKbIds);
        out.put("faqDirectHit", true);
        out.put("promptTokens", 0L);
        out.put("completionTokens", 0L);
        out.put("costCny", BigDecimal.ZERO);
        return out;
    }

    private void recordFailure(PreparedAsk prepared, Exception e) {
        long duration = System.currentTimeMillis() - prepared.started;
        trace(prepared.traceId, prepared.userId, prepared.conversationId, prepared.kbId, prepared.question, null,
                "failed", duration, 0, 0, BigDecimal.ZERO, prepared.provider, prepared.sensitivity, prepared.model,
                "answer", safeMessage(e));
        // 若首轮即失败且未写入任何消息，自动清理空壳会话，避免侧边栏出现“啥也没有”的空白记录
        if (!prepared.existingConversation && prepared.conversationId != null) {
            try {
                Integer msgCount = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM kb_chat_message WHERE conversation_id=?",
                        Integer.class, prepared.conversationId);
                if (msgCount == null || msgCount == 0) {
                    jdbc.update("DELETE FROM kb_chat_conversation WHERE id=?", prepared.conversationId);
                }
            } catch (Exception ignored) { }
        }
    }

    public String callLocalChatDirect(Map<String, Object> config, String prompt) {
        return callLocalModel(config, prompt, 0.2, List.of()).content;
    }

    private ModelReply callLocalModel(Map<String, Object> config, String prompt, double temperature,
                                      List<Map<String, Object>> historyRows) {
        String base = String.valueOf(config.get("localChatBaseUrl")).replaceAll("/+$", "");
        if (!HybridRoutingService.isLocalEndpoint(base)) {
            throw new BusinessException("本地对话服务地址非内网地址，已阻止数据出域");
        }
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
            payload.put("temperature", temperature);
            payload.put("max_tokens", 512);
            payload.put("keep_alive", "15m");
            payload.put("messages", buildMultiTurnMessages(historyRows, prompt));
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> response = rest.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
            JsonNode root = json.readTree(response.getBody());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (!content.isTextual() || content.asText().isBlank()) {
                throw new IllegalStateException("本地模型返回空回答");
            }
            long pt = root.path("usage").path("prompt_tokens").asLong(0);
            long ct = root.path("usage").path("completion_tokens").asLong(0);
            return new ModelReply(content.asText(), pt, ct);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("本地模型服务暂不可用（" + model + "），已阻止回退到云端模型");
        }
    }

    private ModelReply streamLocalModel(Map<String, Object> config, String prompt, double temperature,
                                        List<Map<String, Object>> historyRows, Consumer<String> onDelta) {
        String base = String.valueOf(config.get("localChatBaseUrl")).replaceAll("/+$", "");
        if (!HybridRoutingService.isLocalEndpoint(base)) {
            throw new BusinessException("本地对话服务地址非内网地址，已阻止数据出域");
        }
        String endpoint = base.endsWith("/v1") ? base + "/chat/completions" : base + "/v1/chat/completions";
        String model = String.valueOf(config.get("localChatModel"));
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("stream", true);
            payload.put("temperature", temperature);
            payload.put("max_tokens", 512);
            payload.put("keep_alive", "15m");
            payload.put("messages", buildMultiTurnMessages(historyRows, prompt));
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<java.io.InputStream> response = streamingHttp.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Ollama HTTP " + response.statusCode());
            }
            StringBuilder full = new StringBuilder();
            long pt = 0;
            long ct = 0;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) continue;
                    JsonNode root = json.readTree(data);
                    JsonNode delta = root.path("choices").path(0).path("delta").path("content");
                    if (delta.isTextual() && !delta.asText().isEmpty()) {
                        String chunk = delta.asText();
                        full.append(chunk);
                        onDelta.accept(chunk);
                    }
                    if (root.has("usage")) {
                        pt = root.path("usage").path("prompt_tokens").asLong(pt);
                        ct = root.path("usage").path("completion_tokens").asLong(ct);
                    }
                }
            }
            if (full.isEmpty()) throw new IllegalStateException("本地模型返回空回答");
            return new ModelReply(full.toString(), pt, ct);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("本地模型服务暂不可用（" + model + "），已阻止回退到云端模型");
        }
    }

    private void emitChunked(SseEmitter emitter, String answer) {
        if (answer == null || answer.isEmpty()) return;
        int step = 10;
        for (int i = 0; i < answer.length(); i += step) {
            sendEventQuietly(emitter, "delta", Map.of("text", answer.substring(i, Math.min(answer.length(), i + step))));
            if (i + step < answer.length()) {
                try { Thread.sleep(14); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    private void sendEventQuietly(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (Exception ignored) { }
    }

    private BigDecimal estimateCostCny(boolean localOnly, long promptTokens, long completionTokens) {
        if (localOnly) return BigDecimal.ZERO;
        BigDecimal million = new BigDecimal("1000000");
        BigDecimal inCost = BigDecimal.valueOf(promptTokens).multiply(CLOUD_PROMPT_PRICE_PER_1M).divide(million, 6, RoundingMode.HALF_UP);
        BigDecimal outCost = BigDecimal.valueOf(completionTokens).multiply(CLOUD_COMPLETION_PRICE_PER_1M).divide(million, 6, RoundingMode.HALF_UP);
        return inCost.add(outCost);
    }

    private String noHitMessage() {
        return "目前公司资料中暂未查到与该问题相关的信息，暂无法确认。";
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
                       BigDecimal costCny, String provider, String sensitivity, String model,
                       String errorStage, String errorMessage) {
        try {
            jdbc.update("""
                    INSERT INTO ai_rag_trace
                      (trace_id,user_id,conversation_id,knowledge_base_id,question,answer,status,duration_ms,
                       prompt_tokens,completion_tokens,cost_cny,route_provider,sensitivity_level,model_name,
                       error_stage,error_message)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, traceId, userId, conversationId, kbId, question, answer, status, duration,
                    promptTokens, completionTokens, costCny, provider, sensitivity, model, errorStage,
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

    private String safeMessage(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    static boolean isNoHitAnswer(String answer) {
        if (answer == null || answer.isBlank()) {
            return true;
        }
        String trimmed = answer.trim();
        boolean startsWithPureRefusal = trimmed.startsWith("目前公司资料中暂未查到")
                || trimmed.startsWith("公司资料中暂未查到")
                || trimmed.startsWith("暂未查到")
                || trimmed.startsWith("未查到")
                || trimmed.startsWith("没有查到")
                || trimmed.startsWith("未找到相关")
                || trimmed.startsWith("暂未收录")
                || trimmed.startsWith("没有相关资料")
                || trimmed.startsWith("抱歉，目前")
                || trimmed.startsWith("抱歉，暂未");
        if (!startsWithPureRefusal) {
            if (INLINE_CITATION_PATTERN.matcher(trimmed).find() && trimmed.length() >= 100) {
                return false;
            }
            if (trimmed.length() >= 140 && (trimmed.contains("已确认")
                    || trimmed.contains("主要流程")
                    || trimmed.contains("具体步骤")
                    || trimmed.contains("未查到部分"))) {
                return false;
            }
        }
        String head = trimmed.length() > 140 ? trimmed.substring(0, 140) : trimmed;
        return head.contains("暂未查到") || head.contains("未查到") || head.contains("没有查到")
                || head.contains("未找到相关") || head.contains("暂未收录") || head.contains("没有相关资料")
                || head.contains("资料中未提及") || head.contains("无法确认");
    }

    private void recordBlindspotQuietly(PreparedAsk prepared, Map<String, Object> body) {
        if (qaFeedbackService == null || prepared == null) return;
        try {
            String channel = body != null && "wecom".equalsIgnoreCase(String.valueOf(body.get("channel"))) ? "wecom" : "web";
            qaFeedbackService.recordAutoBlindspot(
                    prepared.userId, prepared.kbId, prepared.traceId, prepared.conversationId, prepared.question, channel);
        } catch (Exception ignored) { }
    }

    private record PreparedAsk(Long userId, String conversationId, boolean existingConversation, String kbId,
                               List<String> targetKbIds, List<String> mentionDocumentIds,
                               String spaceId, String spaceName, String chatMode,
                               String presetId, String presetName, String presetSystemPrompt,
                               double temperature, boolean webSearchRequested,
                               String question, String sensitivity, Map<String, Object> config,
                               boolean localOnly, String provider, String model, String traceId, long started) {}

    private record RetrievalOutcome(List<Map<String, Object>> sources, String promptText,
                                    boolean contextEmpty, long estimatedPromptTokens,
                                    List<String> expandedKeywords, String queryExpansionMode,
                                    boolean parentChildApplied,
                                    String rewrittenQuery, String queryRewriteMode,
                                    List<Map<String, Object>> graphTriples,
                                    boolean webSearchUsed, boolean webSearchBlocked, String webSearchBlockReason,
                                    List<Map<String, Object>> historyRows) {}

    private record ModelReply(String content, long promptTokens, long completionTokens) {}
}
