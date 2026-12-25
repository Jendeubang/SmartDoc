package com.javaee.aiservice.graph;

import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.KnowledgeBase;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Item 12: 轻量级知识图谱（Lightweight GraphRAG，基于 MySQL kb_entity + kb_relation 两表，零 Neo4j 运维成本）。
 * - 100% 本地确定性实体/三元组抽取（绝不向公网泄露涉密文档）
 * - 支持知识库图谱可视化与问答时的 1~2 跳图谱关联上下文注入
 */
@Service
public class GraphRagService {
    private static final Logger log = LoggerFactory.getLogger(GraphRagService.class);

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(?:#{1,3}\\s+|第[一二三四五六七八九十0-9]+[章节条款]\\s+|[一二三四五六七八九十]+、\\s*)(.{2,30})$");
    private static final List<Pattern> TRIPLE_PATTERNS = List.of(
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16}?)(负责审核|负责审批|负责管理|负责维护|负责执行|负责起草|负责|审批|审核|管理|维护|统筹|执行|主管|起草)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,18})"),
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,18}?)(适用于|面向|覆盖|规范|约束)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16})"),
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16}?)(属于|隶属于|归属于|归口于)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16})"),
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,18}?)(包含|包括|涵盖|依赖|集成|基于|支持|采用)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,18})"),
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16}?)(提交至|上报给|报送|推送至|通知)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16})")
    );
    private static final Set<String> STOP_ENTITIES = Set.of(
            "我们", "你们", "他们", "员工", "人员", "相关", "以上", "以下", "规定", "内容",
            "本规定", "本办法", "系统", "文件", "信息", "数据", "情况", "工作", "时间", "如下", "其中"
    );

    private final JdbcTemplate jdbc;
    private final DocumentServiceClient documents;

    @Autowired(required = false)
    private KnowledgeBase knowledgeBase;

    public GraphRagService(JdbcTemplate jdbc, DocumentServiceClient documents) {
        this.jdbc = jdbc;
        this.documents = documents;
    }

    @PostConstruct
    public void ensureTables() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS `kb_entity` (
                      `id` VARCHAR(64) NOT NULL PRIMARY KEY,
                      `knowledge_base_id` VARCHAR(64) NOT NULL,
                      `name` VARCHAR(128) NOT NULL,
                      `entity_type` VARCHAR(32) NOT NULL DEFAULT 'CONCEPT',
                      `description` VARCHAR(500) NULL,
                      `source_doc_id` VARCHAR(64) NULL,
                      `weight` INT NOT NULL DEFAULT 1,
                      `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      UNIQUE KEY `uk_kb_entity_name` (`knowledge_base_id`, `name`),
                      INDEX `idx_kb_entity_kb` (`knowledge_base_id`, `weight`)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS `kb_relation` (
                      `id` VARCHAR(64) NOT NULL PRIMARY KEY,
                      `knowledge_base_id` VARCHAR(64) NOT NULL,
                      `source_entity` VARCHAR(128) NOT NULL,
                      `relation_type` VARCHAR(64) NOT NULL,
                      `target_entity` VARCHAR(128) NOT NULL,
                      `evidence` VARCHAR(500) NULL,
                      `source_doc_id` VARCHAR(64) NULL,
                      `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      INDEX `idx_kb_rel_kb` (`knowledge_base_id`),
                      INDEX `idx_kb_rel_src` (`knowledge_base_id`, `source_entity`),
                      INDEX `idx_kb_rel_tgt` (`knowledge_base_id`, `target_entity`)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
        } catch (Exception e) {
            log.warn("初始化轻量级知识图谱表跳过: {}", e.getMessage());
        }
    }

    public record ExtractedTriple(String source, String sourceType, String relation,
                                  String target, String targetType, String evidence, String docId) {}

    public record GraphContext(List<Map<String, Object>> triples, String formattedBlock) {
        public boolean isEmpty() {
            return triples == null || triples.isEmpty();
        }
    }

    /**
     * 确定性实体与三元组抽取（纯本地零外发，兼容涉密库与常规库）。
     */
    public List<ExtractedTriple> extractTriplesFromText(String docId, String title, String content) {
        if (content == null || content.isBlank()) return List.of();
        List<ExtractedTriple> triples = new ArrayList<>();
        Set<String> dedupe = new HashSet<>();
        String cleanTitle = cleanEntityName(title == null ? "" : title.replaceAll("\\.[a-zA-Z0-9]{1,5}$", ""));

        String[] lines = content.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.length() < 3) continue;

            // 1) 章节结构三元组
            Matcher hm = HEADING_PATTERN.matcher(line);
            if (hm.matches() && !cleanTitle.isBlank()) {
                String heading = cleanEntityName(hm.group(1));
                if (isValidEntity(heading) && !heading.equals(cleanTitle)) {
                    addTriple(triples, dedupe, cleanTitle, classifyEntityType(cleanTitle),
                            "包含章节", heading, classifyEntityType(heading), line, docId);
                }
            }

            // 2) 句子级关系三元组
            String[] sentences = line.split("[。！？；;\\n]");
            for (String sentence : sentences) {
                String s = sentence.trim();
                if (s.length() < 6) continue;
                for (Pattern pattern : TRIPLE_PATTERNS) {
                    Matcher m = pattern.matcher(s);
                    while (m.find()) {
                        String subj = cleanEntityName(m.group(1));
                        String rel = m.group(2).trim();
                        String obj = cleanEntityName(m.group(3));
                        if (!isValidEntity(subj) || !isValidEntity(obj) || subj.equals(obj)) continue;
                        String evidence = s.length() > 160 ? s.substring(0, 160) : s;
                        addTriple(triples, dedupe, subj, classifyEntityType(subj),
                                rel, obj, classifyEntityType(obj), evidence, docId);
                        if (triples.size() >= 60) return triples;
                    }
                }
            }
        }
        return triples;
    }

    private void addTriple(List<ExtractedTriple> out, Set<String> dedupe,
                           String src, String srcType, String rel, String tgt, String tgtType,
                           String evidence, String docId) {
        String key = src + "|" + rel + "|" + tgt;
        if (dedupe.add(key)) {
            out.add(new ExtractedTriple(src, srcType, rel, tgt, tgtType, evidence, docId));
        }
    }

    public static String classifyEntityType(String name) {
        if (name == null || name.isBlank()) return "CONCEPT";
        if (name.matches(".*(部|中心|办|委员会|团队|小组|学院|公司|事业群)$")) return "DEPT";
        if (name.matches(".*(制度|规定|办法|规范|手册|指南|流程|标准|政策|条例|方案|协议)$")) return "POLICY";
        if (name.matches(".*(管理员|经理|总监|负责人|员工|审批人|架构师|主管|专员|总裁|董事)$")) return "ROLE";
        if (name.matches(".*(系统|平台|服务|网关|引擎|模型|数据库|机器人|企微|微信|Ollama|Redis|MySQL|MinIO|RAG).*")) return "SYSTEM";
        return "CONCEPT";
    }

    private String cleanEntityName(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("[《》\"'“”‘’【】()（）\\[\\]]", "").trim();
        // Strip leading filler words like "的", "由", "将", "对", "可", "需", "应", "在"
        cleaned = cleaned.replaceAll("^(由|将|对|向|为|在|并|且|或|与|和|及|的|需|应|可|该|此|各|本)+", "");
        cleaned = cleaned.replaceAll("(的|等|和|及|与)$", "");
        if (cleaned.length() > 24) cleaned = cleaned.substring(0, 24);
        return cleaned.trim();
    }

    private boolean isValidEntity(String name) {
        if (name == null || name.length() < 2 || name.length() > 24) return false;
        if (name.matches("^\\d+$")) return false;
        return !STOP_ENTITIES.contains(name);
    }

    /**
     * 扫描指定知识库中的活跃文档并重新构建轻量级知识图谱。
     */
    public Map<String, Object> buildGraphForKnowledgeBase(String kbId) {
        String targetKb = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        List<Map<String, Object>> docs = jdbc.queryForList("""
                SELECT id, title FROM document
                WHERE knowledge_base_id=? AND status='active'
                ORDER BY update_time DESC LIMIT 80
                """, targetKb);

        Map<String, EntityAcc> entities = new LinkedHashMap<>();
        List<ExtractedTriple> allTriples = new ArrayList<>();
        Set<String> globalTripleKey = new HashSet<>();
        int processedDocs = 0;

        for (Map<String, Object> row : docs) {
            String docId = String.valueOf(row.get("id"));
            String title = row.get("title") == null ? "未命名文档" : String.valueOf(row.get("title"));
            String content = loadDocumentText(docId);
            if (content == null || content.isBlank()) continue;
            processedDocs++;

            List<ExtractedTriple> docTriples = extractTriplesFromText(docId, title, content);
            for (ExtractedTriple t : docTriples) {
                if (globalTripleKey.add(t.source() + "|" + t.relation() + "|" + t.target())) {
                    allTriples.add(t);
                    entities.compute(t.source(), (k, acc) -> acc == null
                            ? new EntityAcc(t.source(), t.sourceType(), t.docId(), 1)
                            : acc.bump());
                    entities.compute(t.target(), (k, acc) -> acc == null
                            ? new EntityAcc(t.target(), t.targetType(), t.docId(), 1)
                            : acc.bump());
                }
                if (allTriples.size() >= 180) break;
            }
            if (allTriples.size() >= 180) break;
        }

        // Persist cleanly (replace KB snapshot)
        jdbc.update("DELETE FROM kb_relation WHERE knowledge_base_id=?", targetKb);
        jdbc.update("DELETE FROM kb_entity WHERE knowledge_base_id=?", targetKb);

        for (EntityAcc e : entities.values()) {
            jdbc.update("""
                    INSERT INTO kb_entity (id, knowledge_base_id, name, entity_type, source_doc_id, weight)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE weight=VALUES(weight), entity_type=VALUES(entity_type)
                    """, "ent-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    targetKb, e.name, e.type, e.docId, e.weight);
        }
        for (ExtractedTriple t : allTriples) {
            jdbc.update("""
                    INSERT INTO kb_relation (id, knowledge_base_id, source_entity, relation_type, target_entity, evidence, source_doc_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, "rel-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    targetKb, t.source(), t.relation(), t.target(), t.evidence(), t.docId());
        }

        Map<String, Object> graph = getGraph(targetKb);
        graph.put("processedDocs", processedDocs);
        return graph;
    }

    private String loadDocumentText(String docId) {
        try {
            Map<String, Object> detail = documents.getDocument(docId);
            if (detail != null && detail.get("content") != null) {
                String c = String.valueOf(detail.get("content"));
                if (!c.isBlank()) return c;
            }
        } catch (Exception ignored) { }
        // Fallback to indexed chunks in KnowledgeBase
        if (knowledgeBase != null) {
            try {
                List<Map<String, Object>> segs = knowledgeBase.getDocumentSegments(docId);
                if (segs != null && !segs.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (Map<String, Object> seg : segs) {
                        if (seg.get("content") != null) sb.append(seg.get("content")).append('\n');
                    }
                    return sb.toString();
                }
            } catch (Exception ignored) { }
        }
        return "";
    }

    public Map<String, Object> getGraph(String kbId) {
        String targetKb = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        List<Map<String, Object>> nodes = jdbc.query("""
                SELECT id, name, entity_type AS entityType, description, source_doc_id AS sourceDocId, weight
                FROM kb_entity WHERE knowledge_base_id=? ORDER BY weight DESC, name ASC LIMIT 120
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("entityType", rs.getString("entityType"));
            m.put("description", rs.getString("description"));
            m.put("sourceDocId", rs.getString("sourceDocId"));
            m.put("weight", rs.getInt("weight"));
            return m;
        }, targetKb);

        List<Map<String, Object>> edges = jdbc.query("""
                SELECT id, source_entity AS source, relation_type AS relation, target_entity AS target,
                       evidence, source_doc_id AS sourceDocId
                FROM kb_relation WHERE knowledge_base_id=? ORDER BY created_at DESC LIMIT 200
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("source", rs.getString("source"));
            m.put("relation", rs.getString("relation"));
            m.put("target", rs.getString("target"));
            m.put("evidence", rs.getString("evidence"));
            m.put("sourceDocId", rs.getString("sourceDocId"));
            return m;
        }, targetKb);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("knowledgeBaseId", targetKb);
        out.put("entityCount", nodes.size());
        out.put("relationCount", edges.size());
        out.put("nodes", nodes);
        out.put("edges", edges);
        return out;
    }

    /**
     * 问答时的 1~2 跳图谱检索：在目标知识库中找出问题提及的种子实体，沿 kb_relation 扩展 1~2 跳三元组。
     */
    public GraphContext queryRelatedContext(String query, List<String> targetKbIds) {
        if (query == null || query.isBlank() || targetKbIds == null || targetKbIds.isEmpty()) {
            return new GraphContext(List.of(), "");
        }
        try {
            String placeholders = String.join(",", Collections.nCopies(targetKbIds.size(), "?"));
            List<Map<String, Object>> allRels = jdbc.query(
                    "SELECT source_entity, relation_type, target_entity, evidence, source_doc_id, knowledge_base_id " +
                            "FROM kb_relation WHERE knowledge_base_id IN (" + placeholders + ") LIMIT 400",
                    (rs, n) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("source", rs.getString("source_entity"));
                        m.put("relation", rs.getString("relation_type"));
                        m.put("target", rs.getString("target_entity"));
                        m.put("evidence", rs.getString("evidence"));
                        m.put("sourceDocId", rs.getString("source_doc_id"));
                        m.put("knowledgeBaseId", rs.getString("knowledge_base_id"));
                        return m;
                    },
                    targetKbIds.toArray()
            );
            return traverseTwoHops(query, allRels, 8);
        } catch (Exception e) {
            log.debug("图谱多跳查询跳过: {}", e.getMessage());
            return new GraphContext(List.of(), "");
        }
    }

    /**
     * 纯内存 2 跳子图扩展（便于单元测试与数据库查询复用）。
     */
    public GraphContext traverseTwoHops(String query, List<Map<String, Object>> relations, int maxTriples) {
        if (query == null || query.isBlank() || relations == null || relations.isEmpty()) {
            return new GraphContext(List.of(), "");
        }
        String qLower = query.toLowerCase();
        Set<String> seedEntities = new LinkedHashSet<>();
        for (Map<String, Object> rel : relations) {
            String src = String.valueOf(rel.get("source"));
            String tgt = String.valueOf(rel.get("target"));
            if (matchesQuery(qLower, src)) seedEntities.add(src);
            if (matchesQuery(qLower, tgt)) seedEntities.add(tgt);
        }
        if (seedEntities.isEmpty()) {
            return new GraphContext(List.of(), "");
        }

        List<Map<String, Object>> selected = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> hop1Frontier = new LinkedHashSet<>();

        // Hop 1
        for (Map<String, Object> rel : relations) {
            String src = String.valueOf(rel.get("source"));
            String tgt = String.valueOf(rel.get("target"));
            if (seedEntities.contains(src) || seedEntities.contains(tgt)) {
                String k = src + "|" + rel.get("relation") + "|" + tgt;
                if (seen.add(k)) {
                    Map<String, Object> item = new LinkedHashMap<>(rel);
                    item.put("hop", 1);
                    selected.add(item);
                    hop1Frontier.add(src);
                    hop1Frontier.add(tgt);
                }
            }
        }
        // Hop 2
        for (Map<String, Object> rel : relations) {
            if (selected.size() >= maxTriples) break;
            String src = String.valueOf(rel.get("source"));
            String tgt = String.valueOf(rel.get("target"));
            if (hop1Frontier.contains(src) || hop1Frontier.contains(tgt)) {
                String k = src + "|" + rel.get("relation") + "|" + tgt;
                if (seen.add(k)) {
                    Map<String, Object> item = new LinkedHashMap<>(rel);
                    item.put("hop", 2);
                    selected.add(item);
                }
            }
        }

        selected.sort(Comparator.comparingInt(m -> (Integer) m.getOrDefault("hop", 1)));
        if (selected.size() > maxTriples) {
            selected = new ArrayList<>(selected.subList(0, maxTriples));
        }
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> t : selected) {
            sb.append("- (").append(t.get("source")).append(") —[").append(t.get("relation")).append("]→ (")
                    .append(t.get("target")).append(")");
            Object ev = t.get("evidence");
            if (ev != null && !String.valueOf(ev).isBlank()) {
                sb.append(" | 依据：").append(ev);
            }
            sb.append('\n');
        }
        return new GraphContext(selected, sb.toString().trim());
    }

    private boolean matchesQuery(String qLower, String entity) {
        if (entity == null || entity.length() < 2) return false;
        String eLower = entity.toLowerCase();
        if (qLower.contains(eLower)) return true;
        // Partial 2-gram Chinese overlap for longer entity names (e.g., "差旅报销" matches "差旅报销管理制度")
        if (eLower.length() >= 4) {
            for (int i = 0; i <= eLower.length() - 3; i++) {
                String sub = eLower.substring(i, i + 3);
                if (qLower.contains(sub)) return true;
            }
        }
        return false;
    }

    private record EntityAcc(String name, String type, String docId, int weight) {
        EntityAcc bump() {
            return new EntityAcc(name, type, docId, weight + 1);
        }
    }
}
