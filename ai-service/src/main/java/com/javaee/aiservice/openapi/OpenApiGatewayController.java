package com.javaee.aiservice.openapi;

import com.javaee.aiservice.agent.KnowledgeIndexAgent;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.PermissionAwareRagService;
import com.javaee.aiservice.rag.Reranker;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.aiservice.service.KbChatService;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standardized Open API Data Hub Gateway (/api/open/v1/*) + Admin API Key Console (/api/ai/open-api/keys).
 * Designed for external ERP / OA / CRM / BI / custom AI Agent integration with strict employee RBAC & hybrid routing.
 */
@RestController
public class OpenApiGatewayController {
    private final OpenApiKeyService keys;
    private final PermissionAwareRagService rag;
    private final KbChatService kbChat;
    private final DocumentServiceClient documents;
    private final KnowledgeIndexAgent indexAgent;
    private final HybridRoutingService hybridRouting;
    private final RequestUserContext users;

    public OpenApiGatewayController(OpenApiKeyService keys,
                                    PermissionAwareRagService rag,
                                    KbChatService kbChat,
                                    DocumentServiceClient documents,
                                    KnowledgeIndexAgent indexAgent,
                                    HybridRoutingService hybridRouting,
                                    RequestUserContext users) {
        this.keys = keys;
        this.rag = rag;
        this.kbChat = kbChat;
        this.documents = documents;
        this.indexAgent = indexAgent;
        this.hybridRouting = hybridRouting;
        this.users = users;
    }

    // ──────────────── 公开 OpenAPI 3.0.3 规范 ────────────────

    @GetMapping("/api/open/v1/spec")
    public Map<String, Object> spec() {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.0.3");
        spec.put("info", Map.of(
                "title", "SmartDoc Enterprise Knowledge Hub Open API",
                "version", "1.0.0",
                "description", "面向 ERP / OA / CRM / 自研 Agent 的企业知识检索、混合路由问答与幂等文档入库标准接口"
        ));
        spec.put("components", Map.of(
                "securitySchemes", Map.of(
                        "ApiKeyAuth", Map.of("type", "apiKey", "in", "header", "name", "X-API-Key")
                )
        ));
        spec.put("security", List.of(Map.of("ApiKeyAuth", List.of())));
        Map<String, Object> paths = new LinkedHashMap<>();
        paths.put("/api/open/v1/retrieve", Map.of("post", Map.of(
                "summary", "权限感知知识片段检索（支持 X-Acting-User-ID 透传）",
                "requestBody", Map.of("required", true)
        )));
        paths.put("/api/open/v1/chat", Map.of("post", Map.of(
                "summary", "企业知识库混合路由问答（带引用来源与 Trace ID）",
                "requestBody", Map.of("required", true)
        )));
        paths.put("/api/open/v1/documents/upsert", Map.of("post", Map.of(
                "summary", "基于 external_id 的幂等文档写入/更新并触发索引",
                "requestBody", Map.of("required", true)
        )));
        spec.put("paths", paths);
        return spec;
    }

    // ──────────────── 外部系统业务接口 (/api/open/v1/*) ────────────────

    @PostMapping("/api/open/v1/retrieve")
    public Result<Map<String, Object>> retrieve(
            @RequestHeader(value = "X-API-Key", required = false) String apiKeyHeader,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Acting-User-ID", required = false) String actingUserHeader,
            @RequestBody Map<String, Object> body) {
        String rawKey = extractApiKey(apiKeyHeader, authHeader);
        String query = str(body.get("query"));
        if (query.isEmpty()) throw new BusinessException("query 不能为空");
        String kbId = strOr(body.get("knowledgeBaseId"), "default");
        int topK = Math.max(1, Math.min(parseInt(body.get("topK"), 5), 20));

        OpenApiKeyService.ApiKeyPrincipal principal = keys.authenticate(rawKey, "retrieve", kbId);
        OpenApiKeyService.ActingUser acting = keys.resolveActingUser(actingUserHeader, principal);

        return Result.success(documents.runAsUser(acting.userId(), acting.role(), () -> {
            Map<String, Object> kb = documents.getKnowledgeBase(kbId);
            String sensitivity = hybridRouting.normalizeLevel(kb.get("sensitivityLevel") == null
                    ? "RESTRICTED" : String.valueOf(kb.get("sensitivityLevel")));
            boolean localOnly = hybridRouting.requiresLocal(sensitivity, hybridRouting.getConfig());
            if (localOnly && Boolean.TRUE.equals(kb.get("reindexRequired"))) {
                throw new BusinessException("该知识库密级已变更为涉密，请先完成本地重建索引后再检索");
            }
            List<Map<String, Object>> hits = localOnly
                    ? rag.localHybridSearch(query, topK, kbId)
                    : rag.hybridSearchWithRerank(query, topK, kbId, Reranker.RerankStrategy.HYBRID,
                            DocumentSegmenter.StrategyType.CHAPTER);
            List<Map<String, Object>> enrichedHits = hits.stream().map(h -> {
                Map<String, Object> copy = new LinkedHashMap<>(h);
                double vectorScore = com.javaee.aiservice.rag.BuiltinSignalReranker.extractVectorScore(h);
                copy.put("vectorScore", Math.round(vectorScore * 10000.0) / 10000.0);
                copy.putIfAbsent("rrfAnchored", false);
                return copy;
            }).toList();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("knowledgeBaseId", kbId);
            out.put("actingUserId", acting.userId());
            out.put("provider", localOnly ? "local" : "cloud");
            out.put("sensitivityLevel", sensitivity);
            out.put("hits", enrichedHits);
            return out;
        }));
    }

    @PostMapping("/api/open/v1/chat")
    public Result<Map<String, Object>> chat(
            @RequestHeader(value = "X-API-Key", required = false) String apiKeyHeader,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Acting-User-ID", required = false) String actingUserHeader,
            @RequestBody Map<String, Object> body) {
        String rawKey = extractApiKey(apiKeyHeader, authHeader);
        String question = str(body.get("question"));
        if (question.isEmpty()) throw new BusinessException("question 不能为空");
        String kbId = strOr(body.get("knowledgeBaseId"), "default");

        OpenApiKeyService.ApiKeyPrincipal principal = keys.authenticate(rawKey, "chat", kbId);
        OpenApiKeyService.ActingUser acting = keys.resolveActingUser(actingUserHeader, principal);

        return Result.success(documents.runAsUser(acting.userId(), acting.role(), () -> {
            Map<String, Object> askBody = new LinkedHashMap<>();
            askBody.put("question", question);
            askBody.put("knowledgeBaseId", kbId);
            if (body.get("conversationId") != null) askBody.put("conversationId", body.get("conversationId"));
            return kbChat.ask(askBody, acting.userId());
        }));
    }

    @PostMapping("/api/open/v1/documents/upsert")
    public Result<Map<String, Object>> upsertDocument(
            @RequestHeader(value = "X-API-Key", required = false) String apiKeyHeader,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Acting-User-ID", required = false) String actingUserHeader,
            @RequestBody Map<String, Object> body) {
        String rawKey = extractApiKey(apiKeyHeader, authHeader);
        String externalId = str(body.get("externalId"));
        String title = str(body.get("title"));
        String content = str(body.get("content"));
        String kbId = strOr(body.get("knowledgeBaseId"), "default");
        if (title.isEmpty() || content.isEmpty()) {
            throw new BusinessException("title 和 content 不能为空");
        }

        OpenApiKeyService.ApiKeyPrincipal principal = keys.authenticate(rawKey, "ingest", kbId);
        OpenApiKeyService.ActingUser acting = keys.resolveActingUser(actingUserHeader, principal);

        return Result.success(documents.runAsUser(acting.userId(), acting.role(), () -> {
            Map<String, Object> kb = documents.getKnowledgeBase(kbId);
            String sensitivity = hybridRouting.normalizeLevel(kb.get("sensitivityLevel") == null
                    ? "RESTRICTED" : String.valueOf(kb.get("sensitivityLevel")));
            boolean localOnly = hybridRouting.requiresLocal(sensitivity, hybridRouting.getConfig());

            String existingDocId = keys.findExternalDocumentId(principal.id(), externalId);
            String docId;
            String action;
            if (existingDocId != null) {
                Map<String, Object> updatePayload = new LinkedHashMap<>();
                updatePayload.put("title", title);
                updatePayload.put("content", content);
                updatePayload.put("knowledgeBaseId", kbId);
                documents.updateDocument(existingDocId, updatePayload);
                docId = existingDocId;
                action = "updated";
            } else {
                Map<String, Object> createPayload = new LinkedHashMap<>();
                createPayload.put("title", title);
                createPayload.put("content", content);
                createPayload.put("knowledgeBaseId", kbId);
                createPayload.put("category", strOr(body.get("category"), "OpenAPI"));
                Map<String, Object> created = documents.createDocument(createPayload);
                docId = str(created.get("id"));
                if (docId.isEmpty()) throw new BusinessException("创建文档失败：未返回文档 ID");
                if (!externalId.isEmpty()) {
                    keys.saveExternalDocumentMapping(principal.id(), externalId, kbId, docId);
                }
                action = "created";
            }

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("userId", String.valueOf(acting.userId()));
            meta.put("knowledgeBaseId", kbId);
            meta.put("sensitivityLevel", sensitivity);
            meta.put("localOnly", localOnly);
            Map<String, Object> job = indexAgent.indexDocumentAsync(docId, content, meta);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("action", action);
            out.put("externalId", externalId);
            out.put("documentId", docId);
            out.put("knowledgeBaseId", kbId);
            out.put("localOnly", localOnly);
            out.put("indexJobId", job.get("jobId"));
            return out;
        }));
    }

    // ──────────────── 管理员 API Key 管理接口 ────────────────

    @GetMapping("/api/ai/open-api/keys")
    public Result<List<Map<String, Object>>> listKeys() {
        requireAdmin();
        return Result.success(keys.listKeys());
    }

    @PostMapping("/api/ai/open-api/keys")
    public Result<Map<String, Object>> createKey(@RequestBody Map<String, Object> body) {
        requireAdmin();
        return Result.success(keys.createKey(body, Long.valueOf(users.getRequiredUserId())));
    }

    @PostMapping("/api/ai/open-api/keys/{id}/revoke")
    public Result<Void> revokeKey(@PathVariable String id) {
        requireAdmin();
        keys.revokeKey(id);
        return Result.success();
    }

    @DeleteMapping("/api/ai/open-api/keys/{id}")
    public Result<Void> deleteKey(@PathVariable String id) {
        requireAdmin();
        keys.deleteKey(id);
        return Result.success();
    }

    private void requireAdmin() {
        if (!users.isAdmin()) throw new SecurityException("Open API Key 管理仅管理员可操作");
    }

    private String extractApiKey(String apiKeyHeader, String authHeader) {
        if (apiKeyHeader != null && !apiKeyHeader.isBlank()) return apiKeyHeader.trim();
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring(7).trim();
            if (token.startsWith("sk-sd-")) return token;
        }
        return "";
    }

    private int parseInt(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        try { return v == null ? fallback : Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return fallback; }
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }
}
