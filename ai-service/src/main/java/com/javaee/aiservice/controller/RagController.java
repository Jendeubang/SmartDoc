package com.javaee.aiservice.controller;

/**
 * 【简历：RAG 知识库问答 API】
 * 提供知识库检索、问答对话、分段策略查询、Rerank 精排等接口。
 */

import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.faq.FaqLibraryService;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.aiservice.rag.PermissionAwareRagService;
import com.javaee.aiservice.rag.Reranker;
import com.javaee.aiservice.rag.VectorStore;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.aiservice.service.KbChatService;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * RAG控制器
 * 提供知识库相关的REST API接口
 * 支持基础检索、混合检索和重排序功能
 */
@RestController
@RequestMapping("/api/ai/rag")
@Tag(name = "RAG知识库", description = "知识库索引、搜索、问答接口")
public class RagController {

    @Autowired
    private KnowledgeBase knowledgeBase;

    @Autowired
    private VectorStore vectorStore;

    @Autowired
    private Reranker reranker;

    @Autowired
    private DocumentSegmenter documentSegmenter;

    @Autowired
    private ChatService chatService;

    @Autowired
    private RequestUserContext requestUserContext;

    @Autowired
    private PermissionAwareRagService permissionAwareRag;

    @Autowired
    private DocumentServiceClient documentServiceClient;

    @Autowired
    private HybridRoutingService hybridRouting;

    @Autowired(required = false)
    private KbChatService kbChatService;

    @Autowired(required = false)
    private FaqLibraryService faqLibraryService;

    /**
     * 文档索引
     */
    @PostMapping("/index")
    @Operation(summary = "文档索引", description = "将文档添加到知识库")
    public Result<Void> indexDocument(
            @Parameter(description = "文档ID") @RequestParam String documentId,
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId,
            @Parameter(description = "文档内容") @RequestBody String content) {
        permissionAwareRag.assertCanIndex(documentId);
        knowledgeBase.addDocument(documentId, content, userMetadata(documentId, knowledgeBaseId));
        return Result.success();
    }

    /**
     * 文档索引（指定分段策略）
     */
    @PostMapping("/index/segment")
    @Operation(summary = "文档索引（指定分段策略）", description = "将文档添加到知识库并指定分段策略")
    public Result<Void> indexDocumentWithSegment(
            @Parameter(description = "文档ID") @RequestParam String documentId,
            @Parameter(description = "文档内容") @RequestBody String content,
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId,
            @Parameter(description = "分段策略: AUTO, FIXED_LENGTH, CHAPTER, SEMANTIC, HYBRID")
            @RequestParam(defaultValue = "AUTO") String strategy) {

        permissionAwareRag.assertCanIndex(documentId);

        DocumentSegmenter.StrategyType strategyType;
        try {
            strategyType = DocumentSegmenter.StrategyType.valueOf(strategy.toUpperCase());
        } catch (IllegalArgumentException e) {
            return Result.fail("无效的分段策略: " + strategy);
        }

        knowledgeBase.addDocument(documentId, content, userMetadata(documentId, knowledgeBaseId), strategyType);
        return Result.success();
    }

    /**
     * 基础向量检索
     */
    @GetMapping("/search")
    @Operation(summary = "基础检索", description = "使用向量相似度搜索知识库（涉密库自动锁定本地检索）")
    public Result<List<Map<String, Object>>> search(
            @Parameter(description = "查询词") @RequestParam String query,
            @Parameter(description = "返回数量") @RequestParam(defaultValue = "5") int topK,
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId) {
        if (isLocalOnlyKb(knowledgeBaseId)) {
            return Result.success(permissionAwareRag.localHybridSearch(query, limitTopK(topK), knowledgeBaseId));
        }
        List<Map<String, Object>> results = permissionAwareRag.search(query, limitTopK(topK), knowledgeBaseId,
                DocumentSegmenter.StrategyType.CHAPTER);
        return Result.success(results);
    }

    /**
     * 混合检索（向量检索 + BM25）
     */
    @GetMapping("/search/hybrid")
    @Operation(summary = "混合检索", description = "使用向量检索和BM25检索的混合方式搜索（涉密库强制本地混合检索）")
    public Result<List<Map<String, Object>>> hybridSearch(
            @Parameter(description = "查询词") @RequestParam String query,
            @Parameter(description = "返回数量") @RequestParam(defaultValue = "5") int topK,
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId) {
        if (isLocalOnlyKb(knowledgeBaseId)) {
            return Result.success(permissionAwareRag.localHybridSearch(query, limitTopK(topK), knowledgeBaseId));
        }
        List<Map<String, Object>> results = permissionAwareRag.hybridSearch(query, limitTopK(topK), knowledgeBaseId,
                DocumentSegmenter.StrategyType.CHAPTER);
        return Result.success(results);
    }

    /**
     * 混合检索加重排序
     */
    @GetMapping("/search/hybrid/rerank")
    @Operation(summary = "混合检索加重排序", description = "混合检索后使用指定策略进行重排序（涉密库禁止云端重排）")
    public Result<List<Map<String, Object>>> hybridSearchWithRerank(
            @Parameter(description = "查询词") @RequestParam String query,
            @Parameter(description = "返回数量") @RequestParam(defaultValue = "5") int topK,
            @Parameter(description = "重排序策略: BM25_FUSION, CROSS_ENCODER, HYBRID")
            @RequestParam(defaultValue = "HYBRID") String strategy,
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId) {
        if (isLocalOnlyKb(knowledgeBaseId)) {
            return Result.success(permissionAwareRag.localHybridSearch(query, limitTopK(topK), knowledgeBaseId));
        }

        Reranker.RerankStrategy rerankStrategy;
        try {
            rerankStrategy = Reranker.RerankStrategy.valueOf(strategy.toUpperCase());
        } catch (IllegalArgumentException e) {
            return Result.fail("无效的重排序策略: " + strategy);
        }

        List<Map<String, Object>> results = permissionAwareRag.hybridSearchWithRerank(query, limitTopK(topK), knowledgeBaseId,
                rerankStrategy, DocumentSegmenter.StrategyType.CHAPTER);
        return Result.success(results);
    }

    /**
     * Item 5: 知识库检索命中测试台（透明展示 BM25 / 向量 / 融合分、父子分段与扩展关键词）
     */
    @PostMapping("/hit-test")
    @Operation(summary = "检索命中测试台", description = "诊断测试问题在指定知识库中的召回切片、分数构成、扩展关键词及 FAQ 直出命中")
    public Result<Map<String, Object>> hitTest(@RequestBody Map<String, Object> body) {
        String query = body.get("query") == null ? "" : String.valueOf(body.get("query")).trim();
        if (query.isEmpty()) {
            throw new BusinessException("测试问题不能为空");
        }
        String kbId = permissionAwareRag.normalizeKnowledgeBaseId(
                body.get("knowledgeBaseId") == null ? "default" : String.valueOf(body.get("knowledgeBaseId")));
        int topK = body.get("topK") instanceof Number n ? limitTopK(n.intValue()) : 5;
        long started = System.currentTimeMillis();

        boolean localOnly = isLocalOnlyKb(kbId);
        FaqLibraryService.FaqMatch faqHit = faqLibraryService == null
                ? null : faqLibraryService.findDirectHit(query, List.of(kbId));

        List<Map<String, Object>> rawHits = localOnly
                ? permissionAwareRag.localHybridSearch(query, topK, kbId)
                : permissionAwareRag.hybridSearchWithRerank(query, topK, kbId,
                        Reranker.RerankStrategy.HYBRID, DocumentSegmenter.StrategyType.CHAPTER);

        List<String> expandedKeywords = List.of();
        String queryExpansionMode = "none";
        List<Map<String, Object>> hits = new java.util.ArrayList<>();
        int rank = 1;
        for (Map<String, Object> raw : rawHits) {
            if (expandedKeywords.isEmpty() && raw.get("expandedKeywords") instanceof List<?> list && !list.isEmpty()) {
                expandedKeywords = list.stream().map(String::valueOf).toList();
            }
            if ("none".equals(queryExpansionMode) && raw.get("queryExpansionMode") != null) {
                queryExpansionMode = String.valueOf(raw.get("queryExpansionMode"));
            }
            String docId = raw.get("documentId") == null ? String.valueOf(raw.get("id")) : String.valueOf(raw.get("documentId"));
            String title = docId;
            try {
                Map<String, Object> doc = documentServiceClient.getDocument(docId);
                if (doc != null && doc.get("title") != null) title = String.valueOf(doc.get("title"));
            } catch (Exception ignored) { }

            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("rank", rank++);
            item.put("segmentId", raw.get("id"));
            item.put("documentId", docId);
            item.put("title", title);
            item.put("parentTitle", raw.get("parentTitle"));
            item.put("parentExpanded", Boolean.TRUE.equals(raw.get("parentExpanded")));
            item.put("matchedChildSnippet", raw.get("matchedChildSnippet"));
            item.put("content", raw.get("content"));
            item.put("score", raw.getOrDefault("finalScore", raw.getOrDefault("similarity", 0)));
            item.put("bm25Score", raw.get("bm25Score"));
            item.put("vectorScore", raw.get("vectorSimilarity"));
            hits.add(item);
        }

        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("query", query);
        out.put("knowledgeBaseId", kbId);
        out.put("routeMode", localOnly ? "LOCAL_ONLY (BM25 + qwen2.5:3b)" : "HYBRID_RERANK");
        out.put("localOnly", localOnly);
        out.put("durationMs", System.currentTimeMillis() - started);
        out.put("expandedKeywords", expandedKeywords);
        out.put("queryExpansionMode", queryExpansionMode);
        if (faqHit != null) {
            out.put("faqDirectHit", Map.of(
                    "id", faqHit.id(),
                    "standardQuestion", faqHit.standardQuestion(),
                    "answer", faqHit.answer(),
                    "score", faqHit.score()
            ));
        }
        out.put("hits", hits);
        return Result.success(out);
    }

    /**
     * 获取支持的重排序策略
     */
    @GetMapping("/rerank/strategies")
    @Operation(summary = "获取重排序策略", description = "获取所有支持的重排序策略")
    public Result<List<String>> getRerankStrategies() {
        List<String> strategies = reranker.getSupportedStrategies();
        return Result.success(strategies);
    }

    /**
     * 知识库问答（使用混合检索加重排序）
     */
    @PostMapping("/query")
    @Operation(summary = "知识库问答", description = "基于知识库进行问答，默认使用混合检索加重排序")
    public Result<Map<String, Object>> query(
            @Parameter(description = "问题") @RequestBody String question,
            @Parameter(description = "重排序策略") @RequestParam(defaultValue = "HYBRID") String strategy,
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId) {

        Reranker.RerankStrategy rerankStrategy;
        try {
            rerankStrategy = Reranker.RerankStrategy.valueOf(strategy.toUpperCase());
        } catch (IllegalArgumentException e) {
            return Result.fail("无效的重排序策略: " + strategy);
        }

        boolean localOnly = isLocalOnlyKb(knowledgeBaseId);
        List<Map<String, Object>> results = localOnly
                ? permissionAwareRag.localHybridSearch(question, 3, knowledgeBaseId)
                : permissionAwareRag.hybridSearchWithRerank(question, 3, knowledgeBaseId,
                        rerankStrategy, DocumentSegmenter.StrategyType.CHAPTER);

        StringBuilder context = new StringBuilder();
        for (Map<String, Object> result : results) {
            context.append(result.get("content")).append("\n\n");
        }

        String answerText = generateAnswer(question, context.toString(), strategy, localOnly);

        Map<String, Object> answer = Map.of(
            "question", question,
            "context", context.toString(),
            "answer", answerText,
            "sources", results.stream().map(r -> r.get("id")).toList(),
            "retrievalStrategy", localOnly ? "LOCAL_HYBRID" : strategy
        );

        return Result.success(answer);
    }

    /**
     * 获取文档内容
     */
    @GetMapping("/document/{documentId}")
    @Operation(summary = "获取文档内容", description = "获取知识库中的文档内容")
    public Result<String> getDocument(
            @Parameter(description = "文档ID") @PathVariable String documentId) {
        permissionAwareRag.assertCanRead(documentId);
        String content = knowledgeBase.getDocumentContent(documentId);
        return Result.success(content);
    }

    /**
     * 删除文档
     */
    @DeleteMapping("/document/{documentId}")
    @Operation(summary = "删除文档", description = "从知识库删除文档")
    public Result<Void> deleteDocument(
            @Parameter(description = "文档ID") @PathVariable String documentId) {
        permissionAwareRag.assertCanIndex(documentId);
        knowledgeBase.removeDocument(documentId);
        return Result.success();
    }

    /**
     * 获取所有文档ID
     */
    @GetMapping("/documents")
    @Operation(summary = "获取文档列表", description = "获取知识库中的所有文档ID")
    public Result<List<String>> getAllDocuments() {
        List<String> documentIds = permissionAwareRag.accessibleIndexedDocumentIds("default");
        return Result.success(documentIds);
    }

    /**
     * 获取文档元数据
     */
    @GetMapping("/document/{documentId}/metadata")
    @Operation(summary = "获取文档元数据", description = "获取文档的元数据信息")
    public Result<Map<String, Object>> getDocumentMetadata(
            @Parameter(description = "文档ID") @PathVariable String documentId) {
        permissionAwareRag.assertCanRead(documentId);
        Map<String, Object> metadata = knowledgeBase.getDocumentMetadata(documentId);
        return Result.success(metadata);
    }

    /**
     * 获取文档分段列表
     */
    @GetMapping("/document/{documentId}/segments")
    @Operation(summary = "获取文档分段", description = "获取文档的分段列表（含父子分段标题、字符/Token估算与来源类型）")
    public Result<List<Map<String, Object>>> getDocumentSegments(
            @Parameter(description = "文档ID") @PathVariable String documentId) {
        permissionAwareRag.assertCanRead(documentId);
        List<Map<String, Object>> segments = knowledgeBase.getDocumentSegments(documentId);
        return Result.success(segments);
    }

    /**
     * P1 手工修剪：编辑单个切片内容
     */
    @PutMapping("/document/{documentId}/segments/{segmentId}")
    @Operation(summary = "编辑文档切片", description = "手工修正指定切片标题与正文，并同步更新本地 BM25 与向量索引")
    public Result<Map<String, Object>> updateDocumentSegment(
            @PathVariable String documentId,
            @PathVariable String segmentId,
            @RequestBody Map<String, Object> body) {
        permissionAwareRag.assertCanIndex(documentId);
        String title = body.get("title") == null ? null : String.valueOf(body.get("title"));
        String content = body.get("content") == null ? null : String.valueOf(body.get("content"));
        return Result.success(knowledgeBase.updateSegment(documentId, segmentId, title, content));
    }

    /**
     * P1 手工修剪：删除脏切片
     */
    @DeleteMapping("/document/{documentId}/segments/{segmentId}")
    @Operation(summary = "删除文档切片", description = "从知识库索引中删除单个脏切片或冗余切片")
    public Result<Void> deleteDocumentSegment(
            @PathVariable String documentId,
            @PathVariable String segmentId) {
        permissionAwareRag.assertCanIndex(documentId);
        knowledgeBase.deleteSegment(documentId, segmentId);
        return Result.success();
    }

    /**
     * P1 手工修剪：向文档追加标准 FAQ 切片
     */
    @PostMapping("/document/{documentId}/segments/faq")
    @Operation(summary = "补充 FAQ 切片", description = "为指定文档手工补充一条标准问答 FAQ 切片并立即生效")
    public Result<Map<String, Object>> addFaqSegment(
            @PathVariable String documentId,
            @RequestBody Map<String, Object> body) {
        permissionAwareRag.assertCanIndex(documentId);
        String question = body.get("question") == null ? null : String.valueOf(body.get("question"));
        String answer = body.get("answer") == null ? null : String.valueOf(body.get("answer"));
        String kbId = body.get("knowledgeBaseId") == null ? "default" : String.valueOf(body.get("knowledgeBaseId"));
        return Result.success(knowledgeBase.addFaqSegment(documentId, question, answer, userMetadata(documentId, kbId)));
    }

    /**
     * 获取知识库统计信息
     */
    @GetMapping("/statistics")
    @Operation(summary = "获取知识库统计", description = "获取知识库的统计信息")
    public Result<Map<String, Object>> getStatistics(
            @Parameter(description = "知识库ID") @RequestParam(defaultValue = "default") String knowledgeBaseId) {
        Map<String, Object> statistics = permissionAwareRag.statistics(knowledgeBaseId);
        return Result.success(statistics);
    }

    /**
     * 获取支持的分段策略
     */
    @GetMapping("/segment/strategies")
    @Operation(summary = "获取分段策略", description = "获取所有支持的分段策略")
    public Result<Map<String, String>> getSegmentStrategies() {
        Map<String, String> strategies = documentSegmenter.getAvailableStrategies();
        return Result.success(strategies);
    }

    private String generateAnswer(String question, String context, String strategy, boolean localOnly) {
        if (context == null || context.trim().isEmpty()) {
            return "知识库中未找到相关信息。";
        }

        String prompt = String.format("""
                你是DocAI知识库问答助手。请严格基于【知识库片段】回答用户问题。
                如果片段中没有相关信息，请回答“知识库中未找到相关信息”，不要编造。

                【检索策略】
                %s

                【知识库片段】
                %s

                【用户问题】
                %s

                请给出清晰、准确、结构化的中文回答。
                """, strategy, context, question);

        if (localOnly) {
            if (kbChatService == null) {
                throw new BusinessException("本地推理服务未初始化，已阻止涉密问答回退云端");
            }
            return kbChatService.callLocalChatDirect(hybridRouting.getConfig(), prompt);
        }
        return chatService.callChatApi(prompt);
    }

    private boolean isLocalOnlyKb(String knowledgeBaseId) {
        if (hybridRouting == null || documentServiceClient == null) return false;
        String normalizedKb = permissionAwareRag.normalizeKnowledgeBaseId(knowledgeBaseId);
        Map<String, Object> kb = documentServiceClient.getKnowledgeBase(normalizedKb);
        String sensitivity = hybridRouting.normalizeLevel(kb.get("sensitivityLevel") == null
                ? "RESTRICTED" : String.valueOf(kb.get("sensitivityLevel")));
        boolean localOnly = hybridRouting.requiresLocal(sensitivity, hybridRouting.getConfig());
        if (localOnly && Boolean.TRUE.equals(kb.get("reindexRequired"))) {
            throw new BusinessException("该知识库密级已变更为涉密，请先清理云端旧索引并完成本地重建索引后再检索");
        }
        return localOnly;
    }

    private Map<String, Object> userMetadata(String documentId, String knowledgeBaseId) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("userId", requestUserContext.getRequiredUserId());
        Map<String, Object> document = documentServiceClient.getDocument(documentId);
        Object kbValue = document.get("knowledgeBaseId");
        String actualKb = kbValue == null || String.valueOf(kbValue).isBlank()
                ? permissionAwareRag.normalizeKnowledgeBaseId(knowledgeBaseId) : String.valueOf(kbValue);
        metadata.put("knowledgeBaseId", actualKb);
        String sensitivity = hybridRouting.normalizeLevel(document.get("sensitivityLevel") == null
                ? "INTERNAL" : String.valueOf(document.get("sensitivityLevel")));
        metadata.put("sensitivityLevel", sensitivity);
        metadata.put("localOnly", hybridRouting.requiresLocal(sensitivity, hybridRouting.getConfig()));
        Object organizationId = document.get("organizationId");
        if (organizationId != null && !String.valueOf(organizationId).isBlank()) metadata.put("organizationId", organizationId);
        return metadata;
    }

    private int limitTopK(int topK) {
        return Math.max(1, Math.min(topK, 20));
    }

}
