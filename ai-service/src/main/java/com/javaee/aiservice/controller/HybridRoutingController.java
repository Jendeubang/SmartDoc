package com.javaee.aiservice.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.aiservice.rag.LocalEmbeddingService;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.common.model.Result;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/hybrid")
public class HybridRoutingController {
    private final HybridRoutingService routing;
    private final LocalEmbeddingService localEmbedding;
    private final KnowledgeBase knowledgeBase;
    private final RequestUserContext users;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    public HybridRoutingController(HybridRoutingService routing,
                                   LocalEmbeddingService localEmbedding,
                                   KnowledgeBase knowledgeBase,
                                   RequestUserContext users,
                                   JdbcTemplate jdbc) {
        this.routing = routing;
        this.localEmbedding = localEmbedding;
        this.knowledgeBase = knowledgeBase;
        this.users = users;
        this.jdbc = jdbc;
    }

    @GetMapping("/config")
    public Result<Map<String, Object>> getConfig() {
        requireAdmin();
        return Result.success(routing.getConfig());
    }

    @PutMapping("/config")
    public Result<Map<String, Object>> updateConfig(@RequestBody Map<String, Object> body) {
        requireAdmin();
        Map<String, Object> before = routing.getConfig();
        Map<String, Object> after = routing.updateConfig(body, Long.valueOf(users.getRequiredUserId()));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("before", before);
        detail.put("after", after);
        audit("HYBRID_CONFIG_UPDATE", "hybrid_routing_config", "1", detail);
        return Result.success(after);
    }

    @PostMapping("/test-local")
    public Result<Map<String, Object>> testLocal() {
        requireAdmin();
        Map<String, Object> cfg = routing.getConfig();
        String base = String.valueOf(cfg.get("localChatBaseUrl")).replaceAll("/+$", "");
        Map<String, Object> out = new LinkedHashMap<>();
        boolean chatAvailable = false;
        String chatMessage;
        try {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(3000);
            factory.setReadTimeout(5000);
            String response = new RestTemplate(factory).getForObject(base + "/api/tags", String.class);
            chatAvailable = response != null;
            chatMessage = chatAvailable ? "本地 Ollama 对话服务可达" : "本地服务无响应";
        } catch (Exception e) {
            chatMessage = "本地对话服务不可用；敏感知识库会直接拒绝运行，不会回退到云端";
        }
        Map<String, Object> embeddingCheck = localEmbedding.testLocalEmbedding();
        boolean embAvailable = Boolean.TRUE.equals(embeddingCheck.get("available"));
        boolean strictEmb = Boolean.TRUE.equals(cfg.get("localEmbeddingRequired"));
        out.put("available", strictEmb ? (chatAvailable && embAvailable) : chatAvailable);
        out.put("chatAvailable", chatAvailable);
        out.put("chatMessage", chatMessage);
        out.put("embeddingAvailable", embAvailable);
        out.put("embeddingDimensions", embeddingCheck.get("dimensions"));
        out.put("embeddingMessage", embeddingCheck.get("message"));
        out.put("message", chatMessage + "；" + embeddingCheck.get("message"));
        return Result.success(out);
    }

    @PostMapping("/purge-cloud/{kbId}")
    public Result<Map<String, Object>> purgeCloudVectors(@PathVariable String kbId) {
        requireAdmin();
        int removed = knowledgeBase.purgeCloudVectorsForKnowledgeBase(kbId);
        audit("HYBRID_PURGE_CLOUD_VECTORS", "knowledge_base", kbId, Map.of("removed", removed));
        return Result.success(Map.of("knowledgeBaseId", kbId, "removed", removed));
    }

    private void requireAdmin() {
        if (!users.isAdmin()) throw new SecurityException("混合部署路由仅管理员可配置");
    }

    private void audit(String action, String type, String id, Map<String, Object> detail) {
        try {
            jdbc.update("""
                    INSERT INTO sys_audit_log (actor_user_id, actor_role, action, target_type, target_id, outcome, detail_json)
                    VALUES (?, ?, ?, ?, ?, 'success', ?)
                    """, Long.valueOf(users.getRequiredUserId()), users.getCurrentRole(), action, type, id,
                    json.writeValueAsString(detail));
        } catch (Exception ignored) { }
    }
}
