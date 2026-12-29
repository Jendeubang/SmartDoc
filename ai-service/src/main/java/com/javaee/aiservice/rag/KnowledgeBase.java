package com.javaee.aiservice.rag;

/**
 * 【简历：RAG 知识库模型】
 * 知识库领域模型，管理知识库元信息、分段列表及相关配置。
 */

import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

// RAG 检索核心（简历第 2 条）：负责文档入库、向量+BM25 混合检索、查询扩展、上下文贯通与知识库统计
@Component
public class KnowledgeBase {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBase.class);
    private static final String DOCUMENT_PREFIX = "doc:";
    private static final String CONTENT_PREFIX = "content:";
    private static final String SEGMENT_PREFIX = "segment:";
    private static final String PARENT_PREFIX = "parent:";
    private static final String DOC_SEGMENTS_PREFIX = "doc_segments:";
    // [NEW] 分块元数据前缀，与 VectorStore 保持一致
    private static final String METADATA_PREFIX = "metadata:";

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private VectorStore vectorStore;

    @Autowired
    private Reranker reranker;

    @Autowired
    private DocumentSegmenter documentSegmenter;

    @Autowired(required = false)
    private LocalEmbeddingService localEmbeddingService;

    @Autowired(required = false)
    private HybridRoutingService hybridRoutingService;

    @Autowired(required = false)
    private LocalQueryExpander localQueryExpander;

    /**
     * 本地 BM25 索引：启动时从 Redis 构建，文档增删时增量维护。
     * 这样查询阶段不再对 Redis 执行 SCAN + 逐条 GET。
     */
    private final Map<String, IndexedText> bm25Index = new java.util.concurrent.ConcurrentHashMap<>();

    /** 向量召回与本地 BM25 并行执行，线程数固定，避免请求高峰无限创建线程。 */
    private final ExecutorService retrievalExecutor = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "rag-retrieval");
        thread.setDaemon(true);
        return thread;
    });

    @PostConstruct
    void rebuildBm25Index() {
        try {
            for (String key : scanKeys(CONTENT_PREFIX + "*", 1000)) {
                indexRedisText(key, getDocumentMetadata(key.substring(CONTENT_PREFIX.length())));
            }
            for (String key : scanKeys(SEGMENT_PREFIX + "*", 1000)) {
                indexRedisText(key, vectorStoreMetadata(key.substring(SEGMENT_PREFIX.length())));
            }
            log.info("BM25 本地索引构建完成: entries={}", bm25Index.size());
        } catch (Exception e) {
            log.warn("BM25 本地索引构建失败，后续请求将尝试从 Redis 恢复", e);
        }
    }

    @jakarta.annotation.PreDestroy
    void shutdownRetrievalExecutor() {
        retrievalExecutor.shutdownNow();
    }

    public void addDocument(String documentId, String content, Map<String, Object> metadata) {
        addDocumentWithSegment(documentId, content, metadata, DocumentSegmenter.StrategyType.AUTO);
    }

    // 写入文档：保存正文与元数据，分段后逐段入库并登记分段 ID 列表
    public void addDocumentWithSegment(String documentId, String content, Map<String, Object> metadata,
                                       DocumentSegmenter.StrategyType strategyType) {
        log.info("添加文档到知识库: documentId={}, strategy={}", documentId, strategyType);

        try {
            String docKey = DOCUMENT_PREFIX + documentId;
            String contentKey = CONTENT_PREFIX + documentId;

            Map<String, Object> docMetadata = normalizeMetadata(metadata);
            boolean localOnly = isLocalOnlyMetadata(docMetadata);
            if (localOnly && hybridRoutingService != null) {
                String sensitivity = String.valueOf(docMetadata.getOrDefault("sensitivityLevel", "RESTRICTED"));
                hybridRoutingService.assertLocalEmbeddingGuard(sensitivity, hybridRoutingService.getConfig());
            }
            docMetadata.put("strategy", strategyType.name());
            docMetadata.put("totalLength", content.length());
            docMetadata.put("vectorSpace", localOnly ? "local" : "cloud");

            redisTemplate.opsForValue().set(contentKey, content);
            redisTemplate.opsForHash().putAll(docKey, docMetadata);
            indexText(contentKey, documentId, content, docMetadata);

            List<SegmentStrategy.Segment> segments = documentSegmenter.segment(documentId, content, strategyType);

            if (segments.isEmpty()) {
                log.warn("文档分段结果为空，直接存储完整文档");
                if (localOnly) {
                    storeLocalEmbedding(documentId, content, docMetadata);
                } else {
                    vectorStore.store(documentId, content, docMetadata);
                }
                return;
            }

            List<String> segmentIds = new ArrayList<>();
            Set<String> persistedParents = new HashSet<>();
            for (SegmentStrategy.Segment segment : segments) {
                String segmentId = segment.getSegmentId();
                segmentIds.add(segmentId);

                String segmentContentKey = SEGMENT_PREFIX + segmentId;
                redisTemplate.opsForValue().set(segmentContentKey, segment.getContent());

                Map<String, Object> segmentMetadata = new HashMap<>(docMetadata);
                segmentMetadata.put("documentId", documentId);
                segmentMetadata.put("segmentIndex", segment.getIndex());
                segmentMetadata.put("segmentTitle", segment.getTitle() == null ? "" : segment.getTitle());
                segmentMetadata.put("charCount", segment.getCharCount());
                segmentMetadata.put("sourceType", "auto");
                // [NEW] 保存语义分块的相邻链接，支持检索时上下文贯通
                if (segment.getPrevChunkId() != null) {
                    segmentMetadata.put("prevChunkId", segment.getPrevChunkId());
                }
                if (segment.getNextChunkId() != null) {
                    segmentMetadata.put("nextChunkId", segment.getNextChunkId());
                }
                // [P2] 保存父子分段关联，支持“小块精准召回 + 完整父段生成”
                if (segment.getParentId() != null && segment.getParentContent() != null) {
                    segmentMetadata.put("parentId", segment.getParentId());
                    segmentMetadata.put("parentTitle", segment.getParentTitle() == null ? "" : segment.getParentTitle());
                    segmentMetadata.put("parentCharCount", segment.getParentContent().length());
                    if (persistedParents.add(segment.getParentId())) {
                        redisTemplate.opsForValue().set(PARENT_PREFIX + segment.getParentId(), segment.getParentContent());
                    }
                }
                // Always persist segment metadata in Redis so local BM25-only chunks retain full metadata
                redisTemplate.opsForHash().putAll(METADATA_PREFIX + segmentId, segmentMetadata);

                indexText(segmentContentKey, segmentId, segment.getContent(), segmentMetadata);

                if (localOnly) {
                    storeLocalEmbedding(segmentId, segment.getContent(), segmentMetadata);
                } else {
                    vectorStore.store(segmentId, segment.getContent(), segmentMetadata);
                }
            }

            redisTemplate.opsForValue().set(DOC_SEGMENTS_PREFIX + documentId, segmentIds);

            log.info("文档添加成功: documentId={}, 分段数={}", documentId, segments.size());
        } catch (Exception e) {
            log.error("添加文档失败", e);
            throw new RuntimeException("添加文档失败: " + e.getMessage(), e);
        }
    }

    public void addDocument(String documentId, String content, Map<String, Object> metadata,
                           DocumentSegmenter.StrategyType strategyType) {
        addDocumentWithSegment(documentId, content, metadata, strategyType);
    }

    // 删除文档及其所有分段、向量和相关元数据
    public void removeDocument(String documentId) {
        log.info("从知识库移除文档: documentId={}", documentId);

        try {
            List<String> segmentIds = getSegmentIds(documentId);

            for (String segmentId : segmentIds) {
                String parentId = getChunkMetadata(segmentId, "parentId");
                if (parentId != null && !parentId.isBlank()) {
                    redisTemplate.delete(PARENT_PREFIX + parentId);
                }
                redisTemplate.delete(SEGMENT_PREFIX + segmentId);
                redisTemplate.delete(METADATA_PREFIX + segmentId);
                vectorStore.delete(segmentId);
            }

            // 无分段文档会直接以 documentId 写入向量库，删除时也必须清理该向量。
            vectorStore.delete(documentId);

            redisTemplate.delete(DOC_SEGMENTS_PREFIX + documentId);
            redisTemplate.delete(DOCUMENT_PREFIX + documentId);
            redisTemplate.delete(CONTENT_PREFIX + documentId);
            bm25Index.remove(CONTENT_PREFIX + documentId);
            for (String segmentId : segmentIds) {
                bm25Index.remove(SEGMENT_PREFIX + segmentId);
            }

            log.info("文档移除成功: documentId={}, 删除了{}个分段", documentId, segmentIds.size());
        } catch (Exception e) {
            log.error("移除文档失败", e);
            throw new RuntimeException("移除文档失败: " + e.getMessage(), e);
        }
    }

    public String getDocumentContent(String documentId) {
        try {
            return (String) redisTemplate.opsForValue().get(CONTENT_PREFIX + documentId);
        } catch (Exception e) {
            log.warn("获取文档内容失败", e);
            return null;
        }
    }

    public String getSegmentContent(String segmentId) {
        try {
            return (String) redisTemplate.opsForValue().get(SEGMENT_PREFIX + segmentId);
        } catch (Exception e) {
            log.warn("获取分段内容失败", e);
            return null;
        }
    }

    public List<String> getSegmentIds(String documentId) {
        try {
            Object segmentIdsObj = redisTemplate.opsForValue().get(DOC_SEGMENTS_PREFIX + documentId);
            if (segmentIdsObj == null) {
                return Collections.emptyList();
            }
            if (segmentIdsObj instanceof List) {
                return ((List<?>) segmentIdsObj).stream()
                        .map(Object::toString)
                        .collect(Collectors.toList());
            }
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("获取文档分段ID列表失败", e);
            return Collections.emptyList();
        }
    }

    public Map<String, Object> getDocumentMetadata(String documentId) {
        try {
            Map<Object, Object> hash = redisTemplate.opsForHash().entries(DOCUMENT_PREFIX + documentId);
            Map<String, Object> metadata = new HashMap<>();
            for (Map.Entry<Object, Object> entry : hash.entrySet()) {
                metadata.put(entry.getKey().toString(), entry.getValue());
            }
            return metadata;
        } catch (Exception e) {
            log.warn("获取文档元数据失败", e);
            return Collections.emptyMap();
        }
    }

    public List<Map<String, Object>> getDocumentSegments(String documentId) {
        log.info("获取文档分段: documentId={}", documentId);

        try {
            List<String> segmentIds = getSegmentIds(documentId);
            List<Map<String, Object>> segments = new ArrayList<>();
            Map<String, Object> docMeta = getDocumentMetadata(documentId);
            int seq = 0;

            for (String segmentId : segmentIds) {
                String content = getSegmentContent(segmentId);
                Map<String, Object> meta = vectorStoreMetadata(segmentId);
                Map<String, Object> segmentInfo = new LinkedHashMap<>();
                segmentInfo.put("segmentId", segmentId);
                segmentInfo.put("documentId", documentId);
                segmentInfo.put("index", meta.getOrDefault("segmentIndex", seq));
                segmentInfo.put("title", meta.getOrDefault("segmentTitle", meta.getOrDefault("parentTitle", "分段 #" + (seq + 1))));
                segmentInfo.put("content", content == null ? "" : content);
                int charCount = content == null ? 0 : content.length();
                segmentInfo.put("charCount", charCount);
                segmentInfo.put("estimatedTokens", Math.max(1, (charCount + 1) / 2));
                segmentInfo.put("parentId", meta.get("parentId"));
                segmentInfo.put("parentTitle", meta.get("parentTitle"));
                segmentInfo.put("parentCharCount", meta.get("parentCharCount"));
                segmentInfo.put("sourceType", meta.getOrDefault("sourceType", "auto"));
                segmentInfo.put("strategy", meta.getOrDefault("strategy", docMeta.getOrDefault("strategy", "AUTO")));
                segmentInfo.put("vectorSpace", meta.getOrDefault("vectorSpace", docMeta.getOrDefault("vectorSpace", "cloud")));
                segments.add(segmentInfo);
                seq++;
            }

            return segments;
        } catch (Exception e) {
            log.error("获取文档分段失败", e);
            throw new RuntimeException("获取文档分段失败: " + e.getMessage(), e);
        }
    }

    /**
     * P1 Manual Chunk Curation: edit an existing segment's title & content and sync BM25 + vector store.
     */
    public Map<String, Object> updateSegment(String documentId, String segmentId, String title, String newContent) {
        if (newContent == null || newContent.trim().isEmpty()) {
            throw new BusinessException("切片内容不能为空");
        }
        List<String> segmentIds = new ArrayList<>(getSegmentIds(documentId));
        if (!segmentIds.contains(segmentId)) {
            throw new BusinessException("目标切片不存在或不属于该文档");
        }
        String cleanContent = newContent.trim();
        Map<String, Object> docMeta = normalizeMetadata(getDocumentMetadata(documentId));
        Map<String, Object> segMeta = new HashMap<>(docMeta);
        segMeta.putAll(vectorStoreMetadata(segmentId));
        segMeta.put("documentId", documentId);
        if (title != null && !title.trim().isEmpty()) {
            segMeta.put("segmentTitle", title.trim());
        }
        segMeta.put("charCount", cleanContent.length());
        segMeta.put("sourceType", "edited");
        // Edited child overrides any stale parent text so curator edits take effect verbatim
        segMeta.remove("parentId");

        boolean localOnly = isLocalOnlyMetadata(segMeta);
        String segmentContentKey = SEGMENT_PREFIX + segmentId;
        redisTemplate.opsForValue().set(segmentContentKey, cleanContent);
        redisTemplate.opsForHash().putAll(METADATA_PREFIX + segmentId, segMeta);
        indexText(segmentContentKey, segmentId, cleanContent, segMeta);

        if (vectorStore != null) {
            vectorStore.delete(segmentId);
            if (localOnly) {
                storeLocalEmbedding(segmentId, cleanContent, segMeta);
            } else {
                vectorStore.store(segmentId, cleanContent, segMeta);
            }
        }
        return Map.of("segmentId", segmentId, "documentId", documentId,
                "title", segMeta.getOrDefault("segmentTitle", ""),
                "content", cleanContent, "charCount", cleanContent.length());
    }

    /**
     * P1 Manual Chunk Curation: remove a dirty/noisy segment from Redis, BM25, and vector index.
     */
    public void deleteSegment(String documentId, String segmentId) {
        List<String> segmentIds = new ArrayList<>(getSegmentIds(documentId));
        if (!segmentIds.remove(segmentId)) {
            throw new BusinessException("目标切片不存在或不属于该文档");
        }
        redisTemplate.delete(SEGMENT_PREFIX + segmentId);
        redisTemplate.delete(METADATA_PREFIX + segmentId);
        bm25Index.remove(SEGMENT_PREFIX + segmentId);
        if (vectorStore != null) {
            vectorStore.delete(segmentId);
        }
        redisTemplate.opsForValue().set(DOC_SEGMENTS_PREFIX + documentId, segmentIds);
    }

    /**
     * P1 Manual Chunk Curation: append a curated FAQ Q&A segment directly into this document's live RAG index.
     */
    public Map<String, Object> addFaqSegment(String documentId, String question, String answer, Map<String, Object> fallbackDocMeta) {
        String q = question == null ? "" : question.trim();
        String a = answer == null ? "" : answer.trim();
        if (q.isEmpty() || a.isEmpty()) {
            throw new BusinessException("FAQ 问题和标准答案均不能为空");
        }
        String content = "【标准 FAQ 补充】\n问题：" + q + "\n标准答案：" + a;
        String segmentId = documentId + "_faq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);

        Map<String, Object> docMeta = getDocumentMetadata(documentId);
        if (docMeta.isEmpty() && fallbackDocMeta != null) {
            docMeta = normalizeMetadata(fallbackDocMeta);
            redisTemplate.opsForHash().putAll(DOCUMENT_PREFIX + documentId, docMeta);
        } else {
            docMeta = normalizeMetadata(docMeta);
        }

        List<String> segmentIds = new ArrayList<>(getSegmentIds(documentId));
        int nextIndex = segmentIds.size();
        segmentIds.add(segmentId);

        Map<String, Object> segMeta = new HashMap<>(docMeta);
        segMeta.put("documentId", documentId);
        segMeta.put("segmentIndex", nextIndex);
        segMeta.put("segmentTitle", "FAQ: " + (q.length() > 48 ? q.substring(0, 48) : q));
        segMeta.put("charCount", content.length());
        segMeta.put("sourceType", "manual_faq");

        boolean localOnly = isLocalOnlyMetadata(segMeta);
        String segmentContentKey = SEGMENT_PREFIX + segmentId;
        redisTemplate.opsForValue().set(segmentContentKey, content);
        redisTemplate.opsForHash().putAll(METADATA_PREFIX + segmentId, segMeta);
        redisTemplate.opsForValue().set(DOC_SEGMENTS_PREFIX + documentId, segmentIds);
        indexText(segmentContentKey, segmentId, content, segMeta);

        if (vectorStore != null) {
            if (localOnly) {
                storeLocalEmbedding(segmentId, content, segMeta);
            } else {
                vectorStore.store(segmentId, content, segMeta);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("segmentId", segmentId);
        out.put("documentId", documentId);
        out.put("index", nextIndex);
        out.put("title", segMeta.get("segmentTitle"));
        out.put("content", content);
        out.put("charCount", content.length());
        out.put("estimatedTokens", Math.max(1, (content.length() + 1) / 2));
        out.put("sourceType", "manual_faq");
        return out;
    }

    public List<Map<String, Object>> search(String query, int topK) {
        return search(query, topK, DocumentSegmenter.StrategyType.CHAPTER);
    }

    public List<Map<String, Object>> search(String query, int topK,
                                            DocumentSegmenter.StrategyType strategyType) {
        return search(query, topK, strategyType, Collections.emptyMap());
    }

    // 纯向量检索：带查询扩展与空结果兜底，最后为命中分块贯通上下文
    public List<Map<String, Object>> search(String query, int topK,
                                            DocumentSegmenter.StrategyType strategyType,
                                            Map<String, Object> filters) {
        log.info("搜索知识库: query={}, topK={}, strategy={}", query, topK, strategyType);

        try {
            // [NEW] 查询扩展：生成同义变体提高召回
            String expandedQuery = expandQuery(query);
            String effectiveQuery = expandedQuery != null ? expandedQuery : query;

            // 由 VectorStore 内部调用 EmbeddingModel 计算查询向量
            List<Map<String, Object>> results = vectorStore.search(effectiveQuery, topK, filters);

            // [NEW] 空结果兜底：回退到原始查询 + 扩大候选数
            if (results.isEmpty() && expandedQuery != null) {
                log.info("扩展查询无结果，回退到原始查询: query={}", query);
                results = vectorStore.search(query, topK * 2, filters);
            }

            for (Map<String, Object> result : results) {
                String id = (String) result.get("id");
                String content = getSegmentContent(id);
                if (content == null) {
                    content = getDocumentContent(id);
                }
                // Redis 短暂不可用时保留 HNSW 返回的已有内容；正常情况下用 Redis 中的最新内容覆盖。
                if (content != null) {
                    result.put("content", content);
                }
            }

            // [NEW] 上下文贯通：为匹配的分块拉取相邻分块
            results = bridgeContext(results);

            return results;
        } catch (Exception e) {
            log.error("知识库搜索失败", e);
            throw new RuntimeException("知识库搜索失败: " + e.getMessage(), e);
        }
    }

    /**
     * Local-only lexical retrieval fallback (never calls cloud Embedding/Rerank).
     */
    public List<Map<String, Object>> bm25OnlySearch(String query, int topK,
                                                    Map<String, Object> filters) {
        List<Map<String, Object>> results = hydrateResults(bm25Search(query, Math.max(10, topK * 3), filters));
        if (results.size() > topK) results = new ArrayList<>(results.subList(0, topK));
        return bridgeContext(results);
    }

    /**
     * True local-only hybrid retrieval for SENSITIVE/RESTRICTED knowledge bases:
     * combines local Ollama embedding (if enabled) + dual-query local BM25 (original + P2 qwen/dictionary
     * keyword expansion via RRF) + P2 parent-child section expansion.
     * Never calls cloud EmbeddingModel, Spring AI cloud VectorStore, or cloud Rerank.
     */
    public List<Map<String, Object>> localHybridSearch(String query, int topK, Map<String, Object> filters) {
        int recallSize = Math.max(10, topK * 3);
        List<Map<String, Object>> exactBm25 = bm25Search(query, recallSize, filters);

        // P2: Zero-extra-model local query keyword expansion (dictionary + local qwen2.5:3b)
        List<String> expandedKeywords = Collections.emptyList();
        String expansionMode = "none";
        List<Map<String, Object>> bm25Results = exactBm25;
        if (localQueryExpander != null) {
            LocalQueryExpander.ExpansionResult exp = localQueryExpander.expand(query, true);
            expandedKeywords = exp.keywords();
            expansionMode = exp.mode();
            if (!expandedKeywords.isEmpty() && !exp.expandedQuery().equals(query)) {
                List<Map<String, Object>> expandedBm25 = bm25Search(exp.expandedQuery(), recallSize, filters);
                bm25Results = exactBm25.isEmpty()
                        ? expandedBm25
                        : RrfFusion.fuse(exactBm25, expandedBm25, recallSize);
            }
        } else {
            String legacyExpanded = expandQuery(query);
            if (legacyExpanded != null) {
                List<Map<String, Object>> expandedBm25 = bm25Search(legacyExpanded, recallSize, filters);
                bm25Results = exactBm25.isEmpty()
                        ? expandedBm25
                        : RrfFusion.fuse(exactBm25, expandedBm25, recallSize);
                expansionMode = "dictionary";
            }
        }

        List<Map<String, Object>> localVectorResults = Collections.emptyList();
        if (localEmbeddingService != null && vectorStore != null) {
            try {
                float[] queryVec = localEmbeddingService.embed(query);
                localVectorResults = vectorStore.searchLocal(queryVec, recallSize, filters);
            } catch (Exception e) {
                log.warn("涉密库本地向量召回不可用，仅回退到本地 BM25（禁止回退云端）: {}", e.getMessage());
            }
        }
        List<Map<String, Object>> merged;
        if (localVectorResults.isEmpty()) {
            merged = hydrateResults(bm25Results);
            merged = BuiltinSignalReranker.rerank(query, merged, topK);
        } else {
            merged = RrfFusion.fuse(hydrateResults(localVectorResults), hydrateResults(bm25Results), Math.max(topK * 2, 10));
            merged = BuiltinSignalReranker.rerank(query, merged, topK);
        }
        List<Map<String, Object>> expanded = bridgeContext(merged);
        for (Map<String, Object> item : expanded) {
            item.put("expandedKeywords", expandedKeywords);
            item.put("queryExpansionMode", expansionMode);
        }
        return expanded;
    }

    /**
     * Purge all cloud vectors belonging to a knowledge base (used when upgrading KB to SENSITIVE/RESTRICTED).
     */
    public int purgeCloudVectorsForKnowledgeBase(String knowledgeBaseId) {
        if (knowledgeBaseId == null || knowledgeBaseId.isBlank()) return 0;
        List<String> cloudIds = new ArrayList<>();
        for (String docId : getAllDocumentIds()) {
            Map<String, Object> meta = getDocumentMetadata(docId);
            if (knowledgeBaseId.equals(String.valueOf(meta.getOrDefault("knowledgeBaseId", "default")))) {
                cloudIds.add(docId);
                cloudIds.addAll(getSegmentIds(docId));
            }
        }
        return vectorStore == null ? 0 : vectorStore.purgeCloudVectors(knowledgeBaseId, cloudIds);
    }

    private void storeLocalEmbedding(String id, String content, Map<String, Object> metadata) {
        if (localEmbeddingService == null) {
            log.debug("未注入 LocalEmbeddingService，涉密文档保留本地 BM25 词法索引: id={}", id);
            return;
        }
        try {
            float[] localVector = localEmbeddingService.embed(content);
            vectorStore.storeLocal(id, content, metadata, localVector);
        } catch (BusinessException e) {
            if (localEmbeddingService.isStrictRequired()) {
                throw e;
            }
            log.warn("本地向量化失败（非严格模式，仅保留本地 BM25，禁止回退云端）: id={}, reason={}", id, e.getMessage());
        } catch (Exception e) {
            if (localEmbeddingService.isStrictRequired()) {
                throw new BusinessException("本地向量化失败，已阻止涉密文档回退到云端向量：" + e.getMessage());
            }
            log.warn("本地向量化失败（非严格模式，仅保留本地 BM25，禁止回退云端）: id={}, reason={}", id, e.getMessage());
        }
    }

    private boolean isLocalOnlyMetadata(Map<String, Object> metadata) {
        if (metadata == null) return false;
        Object value = metadata.get("localOnly");
        if (Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value))) return true;
        Object sensitivity = metadata.get("sensitivityLevel");
        return sensitivity != null && HybridRoutingService.isLocalOnlyLevel(String.valueOf(sensitivity));
    }

    public List<Map<String, Object>> hybridSearch(String query, int topK) {
        return hybridSearch(query, topK, DocumentSegmenter.StrategyType.CHAPTER);
    }

    public List<Map<String, Object>> hybridSearch(String query, int topK,
                                                   DocumentSegmenter.StrategyType strategyType) {
        return hybridSearch(query, topK, strategyType, Collections.emptyMap());
    }

    // 混合检索：向量 + BM25 双路召回，带权 RRF 融合取 topK，再附带相邻上下文
    public List<Map<String, Object>> hybridSearch(String query, int topK,
                                                   DocumentSegmenter.StrategyType strategyType,
                                                   Map<String, Object> filters) {
        return hybridSearchInternal(query, topK, strategyType, filters, true);
    }

    private List<Map<String, Object>> hybridSearchInternal(String query, int topK,
                                                            DocumentSegmenter.StrategyType strategyType,
                                                            Map<String, Object> filters,
                                                            boolean includeContext) {
        log.info("混合检索: query={}, topK={}, strategy={}", query, topK, strategyType);

        try {
            // [NEW] 查询扩展
            String expandedQuery = expandQuery(query);
            String effectiveQuery = expandedQuery != null ? expandedQuery : query;

            // 向量检索与本地 BM25 并行，降低两条召回链路的总等待时间。
            CompletableFuture<List<Map<String, Object>>> vectorFuture = CompletableFuture.supplyAsync(
                    () -> vectorStore.search(effectiveQuery, topK * 3, filters), retrievalExecutor);
            CompletableFuture<List<Map<String, Object>>> bm25Future = CompletableFuture.supplyAsync(
                    () -> bm25Search(effectiveQuery, topK * 3, filters), retrievalExecutor);
            List<Map<String, Object>> vectorResults = vectorFuture.join();
            List<Map<String, Object>> bm25Results = bm25Future.join();

            // [NEW] 空结果兜底：回退到原始查询 + 扩大检索范围
            if (vectorResults.isEmpty() && bm25Results.isEmpty() && expandedQuery != null) {
                log.info("扩展查询无结果，回退到原始查询: query={}", query);
                vectorResults = vectorStore.search(query, topK * 5, filters);
                bm25Results = bm25Search(query, topK * 5, filters);
            }

            // 融合前只补齐正文，不丢失 documentId 等元数据；下游权限过滤依赖这些字段。
            List<Map<String, Object>> finalResults = RrfFusion.fuse(
                    hydrateResults(vectorResults), hydrateResults(bm25Results), topK);
            return includeContext ? bridgeContext(finalResults) : finalResults;

        } catch (Exception e) {
            log.error("混合检索失败", e);
            throw new RuntimeException("混合检索失败: " + e.getMessage(), e);
        }
    }

    private List<Map<String, Object>> hydrateResults(List<Map<String, Object>> results) {
        List<Map<String, Object>> hydrated = new ArrayList<>();
        for (Map<String, Object> result : results) {
            Map<String, Object> copy = new HashMap<>(result);
            Object rawId = result.get("id");
            if (rawId != null) {
                String id = rawId.toString();
                String content = getSegmentContent(id);
                if (content == null) {
                    content = getDocumentContent(id);
                }
                if (content != null) {
                    copy.put("content", content);
                }
            }
            hydrated.add(copy);
        }
        return hydrated;
    }

    public List<Map<String, Object>> hybridSearchWithRerank(String query, int topK,
                                                            Reranker.RerankStrategy rerankStrategy,
                                                            DocumentSegmenter.StrategyType strategyType) {
        return hybridSearchWithRerank(query, topK, rerankStrategy, strategyType, Collections.emptyMap());
    }

    // 混合检索 + Rerank 精排：先召回更大候选集，再用重排序器精排取 topK
    public List<Map<String, Object>> hybridSearchWithRerank(String query, int topK,
                                                            Reranker.RerankStrategy rerankStrategy,
                                                            DocumentSegmenter.StrategyType strategyType,
                                                            Map<String, Object> filters) {
        log.info("混合检索加重排序: query={}, topK={}, strategy={}, rerankStrategy={}",
                query, topK, strategyType, rerankStrategy);

        try {
            // 先召回再精排；上下文贯通放到精排后，避免给大量候选读取相邻分块。
            List<Map<String, Object>> candidates = hybridSearchWithoutContext(query, topK * 3, strategyType, filters);
            List<Map<String, Object>> results = reranker.rerank(query, candidates, rerankStrategy, topK);
            return bridgeContext(results);
        } catch (Exception e) {
            log.error("混合检索加重排序失败", e);
            throw new RuntimeException("混合检索加重排序失败: " + e.getMessage(), e);
        }
    }

    public List<Map<String, Object>> hybridSearchWithRerank(String query, int topK,
                                                            Reranker.RerankStrategy rerankStrategy) {
        return hybridSearchWithRerank(query, topK, rerankStrategy, DocumentSegmenter.StrategyType.CHAPTER);
    }

    public List<Map<String, Object>> hybridSearchWithRerank(String query, int topK,
                                                            Reranker.RerankStrategy rerankStrategy,
                                                            String userId,
                                                            String knowledgeBaseId) {
        Map<String, Object> filters = new HashMap<>();
        filters.put("userId", userId);
        filters.put("knowledgeBaseId", knowledgeBaseId);
        return hybridSearchWithRerank(query, topK, rerankStrategy, DocumentSegmenter.StrategyType.CHAPTER, filters);
    }

    // BM25 关键词召回：扫描全部分段/文档计算相关性得分，过滤后按分数降序返回
    private List<Map<String, Object>> bm25Search(String query, int topK, Map<String, Object> filters) {
        List<Map<String, Object>> results = new ArrayList<>();
        if (bm25Index.isEmpty()) {
            rebuildBm25Index();
        }
        if (bm25Index.isEmpty()) {
            return results;
        }

        for (IndexedText indexed : bm25Index.values()) {
            if (!matchesFilters(indexed.metadata(), filters)) {
                continue;
            }
            float score = computeBM25(query, indexed.terms());
            if (score > 0) {
                Map<String, Object> candidate = new LinkedHashMap<>(indexed.metadata());
                candidate.put("id", indexed.id());
                candidate.put("bm25Score", score);
                candidate.put("similarity", score);
                results.add(candidate);
            }
        }

        results.sort((a, b) -> Float.compare(
            ((Number) b.get("bm25Score")).floatValue(),
            ((Number) a.get("bm25Score")).floatValue()
        ));

        return results.subList(0, Math.min(topK, results.size()));
    }

    private List<Map<String, Object>> hybridSearchWithoutContext(String query, int topK,
                                                                   DocumentSegmenter.StrategyType strategyType,
                                                                   Map<String, Object> filters) {
        return hybridSearchInternal(query, topK, strategyType, filters, false);
    }

    private void indexText(String redisKey, String id, String content, Map<String, Object> metadata) {
        if (content == null || content.isBlank()) {
            return;
        }
        List<String> terms = ChineseTextTokenizer.tokenize(content);
        if (terms.isEmpty()) {
            return;
        }
        bm25Index.put(redisKey, new IndexedText(
                id,
                terms.toArray(String[]::new),
                metadata == null ? Collections.emptyMap() : new HashMap<>(metadata)));
    }

    private void indexRedisText(String redisKey, Map<String, Object> metadata) {
        Object rawContent = redisTemplate.opsForValue().get(redisKey);
        if (rawContent == null) {
            return;
        }
        String id = redisKey.substring(redisKey.lastIndexOf(':') + 1);
        indexText(redisKey, id, rawContent.toString(), metadata);
    }

    // 简化 BM25 打分：查询和文档使用同一套中文二元组/英文词分词
    private float computeBM25(String query, String[] docTerms) {
        if (query == null || docTerms == null) {
            return 0.0f;
        }

        List<String> queryTerms = ChineseTextTokenizer.tokenize(query);

        int docLength = docTerms.length;
        if (docLength == 0 || queryTerms.isEmpty()) {
            return 0.0f;
        }

        float score = 0.0f;
        for (String term : queryTerms) {
            if (term.isEmpty()) continue;

            int termFreq = 0;
            for (String docTerm : docTerms) {
                if (docTerm.equals(term)) {
                    termFreq++;
                }
            }

            if (termFreq > 0) {
                float tf = (float) termFreq / docLength;
                float bm25 = (float)(tf * (2.2 + 1) / (tf + 2.2));
                score += bm25;
            }
        }

        return score / queryTerms.size();
    }

    // 扫描并返回知识库中所有文档 ID
    public List<String> getAllDocumentIds() {
        try {
            List<String> keys = scanKeys(DOCUMENT_PREFIX + "*", 1000);
            if (keys == null) {
                return Collections.emptyList();
            }
            return keys.stream()
                .map(key -> key.substring(DOCUMENT_PREFIX.length()))
                .toList();
        } catch (Exception e) {
            log.warn("获取文档ID列表失败", e);
            return Collections.emptyList();
        }
    }

    public List<String> getAllDocumentIds(String userId, String knowledgeBaseId) {
        return getAllDocumentIds().stream()
                .filter(documentId -> matchesFilters(getDocumentMetadata(documentId), Map.of(
                        "userId", userId,
                        "knowledgeBaseId", knowledgeBaseId
                )))
                .toList();
    }

    public void updateDocument(String documentId, String content, Map<String, Object> metadata) {
        log.info("更新文档: documentId={}", documentId);
        removeDocument(documentId);
        addDocumentWithSegment(documentId, content, metadata, DocumentSegmenter.StrategyType.AUTO);
    }

    public void updateDocument(String documentId, String content, Map<String, Object> metadata,
                              DocumentSegmenter.StrategyType strategyType) {
        log.info("更新文档: documentId={}, strategy={}", documentId, strategyType);
        removeDocument(documentId);
        addDocumentWithSegment(documentId, content, metadata, strategyType);
    }

    public Map<String, Object> getStatistics() {
        return getStatistics(null, null);
    }

    // 知识库统计：统计指定范围内的文档数、分段数与总字符数
    public Map<String, Object> getStatistics(String userId, String knowledgeBaseId) {
        Map<String, Object> stats = new HashMap<>();

        List<String> docIds = (userId == null || knowledgeBaseId == null)
                ? getAllDocumentIds()
                : getAllDocumentIds(userId, knowledgeBaseId);
        stats.put("documentCount", docIds.size());

        int totalSegments = 0;
        for (String docId : docIds) {
            totalSegments += getSegmentIds(docId).size();
        }
        stats.put("segmentCount", totalSegments);

        long totalContentSize = 0;
        for (String docId : docIds) {
            String content = getDocumentContent(docId);
            if (content != null) {
                totalContentSize += content.length();
            }
        }
        stats.put("totalContentSize", totalContentSize);

        return stats;
    }

    // [NEW] ──────────── 查询扩展与上下文贯通 ────────────────────────

    /** 同义词典：中文常见同义词映射 */
    private static final Map<String, String> SYNONYM_MAP = Map.ofEntries(
            Map.entry("文档", "document 文件 资料"),
            Map.entry("AI", "人工智能 大模型 机器学习"),
            Map.entry("微服务", "分布式 服务拆分"),
            Map.entry("部署", "deploy 发布 上线"),
            Map.entry("配置", "config 设置 参数"),
            Map.entry("检索", "search 查询 搜索"),
            Map.entry("分段", "chunk 分块 切片"),
            Map.entry("向量", "embedding 嵌入"),
            Map.entry("RAG", "检索增强生成 知识库问答"),
            Map.entry("网关", "gateway 路由 代理")
    );

    /** 查询扩展：用同义词丰富查询文本，提高召回率 */
    private String expandQuery(String query) {
        if (query == null || query.trim().isEmpty()) {
            return null;
        }
        String lower = query.toLowerCase();
        StringBuilder expanded = new StringBuilder(query);
        boolean expanded_flag = false;
        for (Map.Entry<String, String> entry : SYNONYM_MAP.entrySet()) {
            if (lower.contains(entry.getKey())) {
                expanded.append(" ").append(entry.getValue());
                expanded_flag = true;
            }
        }
        return expanded_flag ? expanded.toString() : null;
    }

    /**
     * P2 Parent-Child context expansion + sibling context bridging:
     * - If a matched Child chunk belongs to a Parent section, expand to the full Parent content
     *   and deduplicate multiple child hits from the same parent so lightweight LLMs receive
     *   coherent, non-fragmented clauses/tables.
     * - Otherwise attach prev/next sibling context chunks as before.
     */
    private List<Map<String, Object>> bridgeContext(List<Map<String, Object>> results) {
        if (results == null || results.isEmpty()) {
            return results;
        }

        List<Map<String, Object>> bridged = new ArrayList<>(results.size());
        Set<String> seenParents = new HashSet<>();
        for (Map<String, Object> result : results) {
            Map<String, Object> enriched = new LinkedHashMap<>(result);
            Object rawId = result.get("id");
            String parentId = result.get("parentId") != null
                    ? String.valueOf(result.get("parentId"))
                    : (rawId == null ? null : getChunkMetadata(rawId.toString(), "parentId"));

            if (parentId != null && !parentId.isBlank()) {
                if (!seenParents.add(parentId)) {
                    // Deduplicate multiple child hits from the same Parent section
                    continue;
                }
                String parentContent = getParentContent(parentId);
                if (parentContent != null && !parentContent.isBlank()) {
                    enriched.put("matchedChildSnippet", result.get("content"));
                    enriched.put("content", parentContent);
                    enriched.put("parentId", parentId);
                    enriched.put("parentExpanded", true);
                    String pTitle = result.get("parentTitle") != null
                            ? String.valueOf(result.get("parentTitle"))
                            : getChunkMetadata(rawId == null ? "" : rawId.toString(), "parentTitle");
                    if (pTitle != null && !pTitle.isBlank()) {
                        enriched.put("parentTitle", pTitle);
                    }
                    bridged.add(enriched);
                    continue;
                }
            }

            List<Map<String, Object>> contextChunks = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            if (rawId != null) {
                seen.add(rawId.toString());
            }
            addContextChunk(contextChunks, result, "prevChunkId", seen);
            addContextChunk(contextChunks, result, "nextChunkId", seen);
            if (!contextChunks.isEmpty()) {
                enriched.put("contextChunks", contextChunks);
            }
            bridged.add(enriched);
        }
        return bridged;
    }

    private String getParentContent(String parentId) {
        try {
            Object v = redisTemplate.opsForValue().get(PARENT_PREFIX + parentId);
            return v == null ? null : v.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 从 Redis 读取分块元数据中的指定字段 */
    private String getChunkMetadata(String segmentId, String field) {
        try {
            Map<Object, Object> hash = redisTemplate.opsForHash().entries(METADATA_PREFIX + segmentId);
            Object value = hash.get(field);
            return value != null ? value.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 拉取指定分块的相邻分段，作为仅用于理解上下文的附属数据。 */
    private void addContextChunk(List<Map<String, Object>> contextChunks,
                                 Map<String, Object> matched, String field, Set<String> seen) {
        Object rawId = matched.get("id");
        if (rawId == null) {
            return;
        }
        String chunkId = getChunkMetadata(rawId.toString(), field);
        if (chunkId == null || chunkId.isBlank() || !seen.add(chunkId)) {
            return;
        }
        String content = getSegmentContent(chunkId);
        if (content == null) {
            return;
        }
        Map<String, Object> neighbor = new LinkedHashMap<>(matched);
        neighbor.remove("contextChunks");
        for (String fieldName : List.of("similarity", "vectorSimilarity", "bm25Score", "retrievalScore",
                "rerankScore", "finalScore", "originalScore", "vectorRank", "bm25Rank")) {
            neighbor.remove(fieldName);
        }
        neighbor.put("id", chunkId);
        neighbor.put("content", content);
        neighbor.put("source", "context");
        neighbor.put("isContextOnly", true);
        contextChunks.add(neighbor);
    }

    // 归一化元数据：补全默认的 userId/knowledgeBaseId，用于多用户知识库隔离
    private Map<String, Object> normalizeMetadata(Map<String, Object> metadata) {
        Map<String, Object> normalized = metadata == null ? new HashMap<>() : new HashMap<>(metadata);
        normalized.putIfAbsent("userId", "system");
        normalized.putIfAbsent("knowledgeBaseId", "default");
        return normalized;
    }

    // 用 SCAN 游标遍历匹配前缀的 Redis key，避免 KEYS 命令阻塞
    private List<String> scanKeys(String pattern, int count) {
        List<String> keys = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(count).build();
        try (var cursor = redisTemplate.getConnectionFactory().getConnection().scan(options)) {
            while (cursor.hasNext()) {
                keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
            }
        }
        return keys;
    }

    // 判断元数据是否命中所有过滤条件，用于多用户/知识库维度的隔离过滤
    private boolean matchesFilters(Map<String, Object> metadata, Map<String, Object> filters) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, Object> filter : filters.entrySet()) {
            Object expected = filter.getValue();
            if (expected == null || expected.toString().isBlank()) {
                continue;
            }
            if (PermissionAwareRagService.ALLOWED_DOCUMENT_IDS_FILTER.equals(filter.getKey())) {
                if (!(expected instanceof Collection<?> allowedIds)
                        || !allowedIds.contains(String.valueOf(metadata.get("documentId")))) {
                    return false;
                }
                continue;
            }
            if (PermissionAwareRagService.ALLOWED_KB_IDS_FILTER.equals(filter.getKey())) {
                if (!(expected instanceof Collection<?> kbIds)
                        || !kbIds.contains(String.valueOf(metadata.getOrDefault("knowledgeBaseId", "default")))) {
                    return false;
                }
                continue;
            }
            Object actual = metadata.get(filter.getKey());
            if (actual == null || !expected.toString().equals(actual.toString())) {
                return false;
            }
        }
        return true;
    }

    // 读取分块在向量库中的元数据
    private Map<String, Object> vectorStoreMetadata(String id) {
        try {
            Map<Object, Object> hash = redisTemplate.opsForHash().entries("metadata:" + id);
            Map<String, Object> metadata = new HashMap<>();
            for (Map.Entry<Object, Object> entry : hash.entrySet()) {
                metadata.put(entry.getKey().toString(), entry.getValue());
            }
            return metadata;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private record IndexedText(String id, String[] terms, Map<String, Object> metadata) {}
}
