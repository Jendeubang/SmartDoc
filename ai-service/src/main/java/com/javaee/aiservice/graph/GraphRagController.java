package com.javaee.aiservice.graph;

import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Item 12: 轻量级知识图谱 REST 接口。
 */
@RestController
@RequestMapping("/api/ai/graph")
public class GraphRagController {

    private final GraphRagService graphRagService;
    private final DocumentServiceClient documents;

    public GraphRagController(GraphRagService graphRagService, DocumentServiceClient documents) {
        this.graphRagService = graphRagService;
        this.documents = documents;
    }

    @GetMapping
    public Result<Map<String, Object>> getGraph(@RequestParam(defaultValue = "default") String knowledgeBaseId) {
        documents.getKnowledgeBase(knowledgeBaseId);
        return Result.success(graphRagService.getGraph(knowledgeBaseId));
    }

    @PostMapping("/build")
    public Result<Map<String, Object>> buildGraph(@RequestBody Map<String, Object> body) {
        String kbId = body == null || body.get("knowledgeBaseId") == null || String.valueOf(body.get("knowledgeBaseId")).isBlank()
                ? "default" : String.valueOf(body.get("knowledgeBaseId")).trim();
        documents.getKnowledgeBase(kbId);
        return Result.success(graphRagService.buildGraphForKnowledgeBase(kbId));
    }

    @PostMapping("/query")
    public Result<Map<String, Object>> queryGraph(@RequestBody Map<String, Object> body) {
        String kbId = body == null || body.get("knowledgeBaseId") == null || String.valueOf(body.get("knowledgeBaseId")).isBlank()
                ? "default" : String.valueOf(body.get("knowledgeBaseId")).trim();
        String query = body == null || body.get("query") == null ? "" : String.valueOf(body.get("query")).trim();
        documents.getKnowledgeBase(kbId);
        GraphRagService.GraphContext ctx = graphRagService.queryRelatedContext(query, List.of(kbId));
        return Result.success(Map.of(
                "knowledgeBaseId", kbId,
                "triples", ctx.triples(),
                "formattedBlock", ctx.formattedBlock()
        ));
    }
}
