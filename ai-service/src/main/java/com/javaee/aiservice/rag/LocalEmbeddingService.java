package com.javaee.aiservice.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Local Ollama embedding client for SENSITIVE/RESTRICTED knowledge bases.
 * Strictly enforces intranet-only endpoints and never falls back to cloud embedding.
 */
@Service
public class LocalEmbeddingService {
    private static final Logger log = LoggerFactory.getLogger(LocalEmbeddingService.class);

    private final HybridRoutingService routing;
    private final ObjectMapper json = new ObjectMapper();
    private final RestTemplate restTemplate;

    @Autowired
    public LocalEmbeddingService(HybridRoutingService routing) {
        this(routing, defaultRestTemplate());
    }

    LocalEmbeddingService(HybridRoutingService routing, RestTemplate restTemplate) {
        this.routing = routing;
        this.restTemplate = restTemplate;
    }

    private static RestTemplate defaultRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(60));
        return new RestTemplate(factory);
    }

    public boolean isStrictRequired() {
        Map<String, Object> cfg = routing.getConfig();
        Object required = cfg.get("localEmbeddingRequired");
        return Boolean.TRUE.equals(required);
    }

    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            throw new BusinessException("待向量化文本不能为空");
        }
        Map<String, Object> cfg = routing.getConfig();
        String model = String.valueOf(cfg.getOrDefault("localEmbeddingModel", "qwen2.5:3b")).trim();
        String baseUrl = String.valueOf(cfg.getOrDefault("localEmbeddingBaseUrl",
                cfg.getOrDefault("localChatBaseUrl", "http://host.docker.internal:11434"))).trim().replaceAll("/+$", "");
        if (model.isEmpty()) {
            throw new BusinessException("未配置本地模型（如 qwen2.5:3b），禁止使用云端向量模型");
        }
        if (!HybridRoutingService.isLocalEndpoint(baseUrl)) {
            throw new BusinessException("本地向量服务地址非内网地址，已拒绝调用：" + baseUrl);
        }

        // Prefer Ollama /api/embed -> /api/embeddings -> OpenAI-compatible /v1/embeddings
        try {
            return callOllamaEmbedV2(baseUrl, model, text);
        } catch (Exception v2Err) {
            log.debug("Ollama /api/embed 调用失败，尝试 /api/embeddings: {}", v2Err.getMessage());
            try {
                return callOllamaEmbeddingsLegacy(baseUrl, model, text);
            } catch (Exception v1Err) {
                log.debug("Ollama /api/embeddings 调用失败，尝试 /v1/embeddings: {}", v1Err.getMessage());
                try {
                    return callOpenAiCompatibleEmbeddings(baseUrl, model, text);
                } catch (Exception v3Err) {
                    throw new BusinessException("本地向量接口不可用（" + model + "），已阻止回退云端；涉密库将自动使用纯本地 BM25 + 本地对话模型：" + v3Err.getMessage());
                }
            }
        }
    }

    public Map<String, Object> testLocalEmbedding() {
        Map<String, Object> cfg = routing.getConfig();
        String model = String.valueOf(cfg.getOrDefault("localEmbeddingModel", "qwen2.5:3b")).trim();
        String baseUrl = String.valueOf(cfg.getOrDefault("localEmbeddingBaseUrl",
                cfg.getOrDefault("localChatBaseUrl", "http://host.docker.internal:11434"))).trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", model);
        out.put("baseUrl", baseUrl);
        try {
            float[] vector = embed("SmartDoc 本地向量连通性测试");
            out.put("available", true);
            out.put("dimensions", vector.length);
            out.put("message", "本地向量可达（" + model + "，维度 " + vector.length + "）");
        } catch (Exception e) {
            out.put("available", false);
            out.put("dimensions", 0);
            String msg = e.getMessage() == null ? "" : e.getMessage();
            out.put("message", msg.contains("--embeddings")
                    ? "当前本地服务未开启 --embeddings，涉密知识库将自动使用本地 BM25 检索 + 本地 " + model + " 推理（0 数据出域）"
                    : msg);
        }
        return out;
    }

    private float[] callOllamaEmbedV2(String baseUrl, String model, String text) throws Exception {
        String endpoint = baseUrl + "/api/embed";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> payload = Map.of("model", model, "input", List.of(text));
        ResponseEntity<String> response = restTemplate.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
        JsonNode root = json.readTree(response.getBody());
        JsonNode embeddings = root.path("embeddings");
        if (!embeddings.isArray() || embeddings.isEmpty() || !embeddings.get(0).isArray()) {
            throw new IllegalStateException("Ollama /api/embed 未返回有效向量");
        }
        return parseFloatArray(embeddings.get(0));
    }

    private float[] callOllamaEmbeddingsLegacy(String baseUrl, String model, String text) throws Exception {
        String endpoint = baseUrl + "/api/embeddings";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> payload = Map.of("model", model, "prompt", text);
        ResponseEntity<String> response = restTemplate.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
        JsonNode root = json.readTree(response.getBody());
        JsonNode embedding = root.path("embedding");
        if (!embedding.isArray() || embedding.isEmpty()) {
            throw new IllegalStateException("Ollama /api/embeddings 未返回有效向量");
        }
        return parseFloatArray(embedding);
    }

    private float[] callOpenAiCompatibleEmbeddings(String baseUrl, String model, String text) throws Exception {
        String endpoint = baseUrl.endsWith("/v1") ? baseUrl + "/embeddings" : baseUrl + "/v1/embeddings";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> payload = Map.of("model", model, "input", text);
        ResponseEntity<String> response = restTemplate.postForEntity(endpoint, new HttpEntity<>(payload, headers), String.class);
        JsonNode root = json.readTree(response.getBody());
        JsonNode embedding = root.path("data").path(0).path("embedding");
        if (!embedding.isArray() || embedding.isEmpty()) {
            throw new IllegalStateException("/v1/embeddings 未返回有效向量");
        }
        return parseFloatArray(embedding);
    }

    private float[] parseFloatArray(JsonNode node) {
        float[] vector = new float[node.size()];
        for (int i = 0; i < node.size(); i++) {
            vector[i] = (float) node.get(i).asDouble();
        }
        if (vector.length == 0) {
            throw new IllegalStateException("本地向量维度为 0");
        }
        return vector;
    }
}
