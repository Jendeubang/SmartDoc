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

    private static final Pattern YAML_OWNER_PATTERN = Pattern.compile("^owner\\s*:\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern YAML_KEYWORDS_PATTERN = Pattern.compile("^keywords\\s*:\\s*\\[(.*)\\]$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RECORD_RETENTION_PATTERN = Pattern.compile("由([\\u4e00-\\u9fa5A-Za-z]{2,10}(?:部|办|中心|组)|IT|EHS)(?:按月|定期|统一)?(?:负责)?(?:保存|归档)");
    private static final List<Pattern> TRIPLE_PATTERNS = List.of(
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16}?)(负责审核|负责审批|负责管理|负责维护|负责执行|负责起草|审批|审核|统筹)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,18})"),
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,18}?)(适用于|面向|归口于)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16})"),
            Pattern.compile("([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16}?)(集成|对接|推送至|报送|提交至|上报给)([\\u4e00-\\u9fa5A-Za-z0-9《》]{2,16})")
    );
    private static final List<String> KNOWN_ACTORS = List.of(
            "人力资源部", "质量部", "EHS部", "IT部", "采购部", "设备部", "仓储部",
            "工程部", "生产部", "财务部", "体系管理部", "行政部", "总裁办",
            "部门负责人", "部门主管", "直属主管", "班组长", "总经理",
            "MRB", "IPQC", "IQC"
    );
    private static final Set<String> STOP_ENTITIES = Set.of(
            "我们", "你们", "他们", "员工", "人员", "相关", "以上", "以下", "规定", "内容",
            "本规定", "本办法", "系统", "文件", "信息", "数据", "情况", "工作", "时间", "如下", "其中",
            "制度", "确认", "标准", "流程", "记录", "部门", "公司", "白天", "夜晚", "制造业",
            "知识库", "文件清单", "程序", "模板", "节选", "SOP", "规范", "管理", "要求", "说明"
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
     * 高精度企业知识图谱抽取（纯本地零外发）：
     * 1) 解析 YAML frontmatter（owner -> 归口部门，keywords -> 核心主题）
     * 2) 抽取记录保存部门、审批/复核/上报节点
     * 3) 抽取高置信度企业三元组（去除粗暴断句噪音与无意义的「包含章节」）
     */
    public List<ExtractedTriple> extractTriplesFromText(String docId, String title, String content) {
        if (content == null || content.isBlank()) return List.of();
        List<ExtractedTriple> triples = new ArrayList<>();
        Set<String> dedupe = new HashSet<>();
        String docLabel = normalizeDocTitle(title);
        String docType = classifyEntityType(docLabel);
        if ("CONCEPT".equals(docType) && !docLabel.isBlank()) docType = "POLICY";

        String[] lines = content.split("\\r?\\n");
        boolean inYaml = false;
        boolean yamlDone = false;
        int kwCount = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i] == null ? "" : lines[i].trim();
            if (line.isEmpty()) continue;

            // 1) Parse YAML frontmatter cleanly and skip it from body regex
            if (i == 0 && "---".equals(line)) {
                inYaml = true;
                continue;
            }
            if (inYaml) {
                if ("---".equals(line)) {
                    inYaml = false;
                    yamlDone = true;
                    continue;
                }
                Matcher om = YAML_OWNER_PATTERN.matcher(line);
                if (om.matches() && !docLabel.isBlank()) {
                    String rawOwner = om.group(1).trim();
                    for (String part : rawOwner.split("[/、,，]+")) {
                        String dept = normalizeDeptName(part.trim());
                        if (isValidEntity(dept) && !dept.equals(docLabel)) {
                            addTriple(triples, dedupe, docLabel, docType,
                                    "归口部门", dept, "DEPT", "归口责任部门：" + rawOwner, docId);
                        }
                    }
                    continue;
                }
                Matcher km = YAML_KEYWORDS_PATTERN.matcher(line);
                if (km.matches() && !docLabel.isBlank()) {
                    String rawKws = km.group(1);
                    for (String part : rawKws.split("[,，、]+")) {
                        if (kwCount >= 4) break;
                        String kw = cleanEntityName(part);
                        if (!isValidEntity(kw) || kw.equals(docLabel)) continue;
                        String kwType = classifyEntityType(kw);
                        addTriple(triples, dedupe, docLabel, docType,
                                "核心主题", kw, kwType, "文档核心关键词：" + kw, docId);
                        kwCount++;
                    }
                    continue;
                }
                continue;
            }
            if (!yamlDone && line.matches("^(title|doc_no|version|owner|keywords|doc_type)\\s*:.*")) {
                continue;
            }
            // Skip markdown headings and table divider lines
            if (line.startsWith("#") || line.matches("^\\|?[-:\\s|]+\\|?$")) continue;

            // 2) Body sentence-level high-precision extraction
            String[] sentences = line.split("[。！？；;\\n]");
            for (String sentence : sentences) {
                String s = sentence.replaceAll("\\*\\*", "").trim();
                if (s.length() < 6) continue;
                String evidence = s.length() > 140 ? s.substring(0, 140) : s;

                // 2a) Record retention department
                if (!docLabel.isBlank()) {
                    Matcher rm = RECORD_RETENTION_PATTERN.matcher(s);
                    while (rm.find()) {
                        String dept = normalizeDeptName(rm.group(1));
                        if (isValidEntity(dept) && !dept.equals(docLabel)) {
                            addTriple(triples, dedupe, docLabel, docType,
                                    "记录保存", dept, "DEPT", evidence, docId);
                        }
                    }
                }

                // 2b) Approval / Review / Escalation concrete actors
                if (!docLabel.isBlank() && s.matches(".*(批准|审批|复核|评审|上报|报告).*")) {
                    String rel = s.matches(".*(批准|审批).*") ? "审批节点"
                            : (s.matches(".*(评审|复核).*") ? "审核确认" : "异常上报");
                    for (String actor : KNOWN_ACTORS) {
                        if (s.contains(actor) && !actor.equals(docLabel)) {
                            String actorType = classifyEntityType(actor);
                            addTriple(triples, dedupe, docLabel, docType,
                                    rel, actor, actorType, evidence, docId);
                        }
                    }
                }

                // 2c) Curated enterprise triples (at least one typed node required to eliminate prose noise)
                for (Pattern pattern : TRIPLE_PATTERNS) {
                    Matcher m = pattern.matcher(s);
                    while (m.find()) {
                        String subj = cleanEntityName(m.group(1));
                        String rel = m.group(2).trim();
                        String obj = cleanEntityName(m.group(3));
                        if (!isValidEntity(subj) || !isValidEntity(obj) || subj.equals(obj)) continue;
                        String subjType = classifyEntityType(subj);
                        String objType = classifyEntityType(obj);
                        if ("CONCEPT".equals(subjType) && "CONCEPT".equals(objType)) continue;
                        addTriple(triples, dedupe, subj, subjType,
                                rel, obj, objType, evidence, docId);
                        if (triples.size() >= 15) return triples;
                    }
                }
                if (triples.size() >= 15) return triples;
            }
        }
        return triples;
    }

    private String normalizeDocTitle(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank()) return "";
        String t = rawTitle.replaceAll("\\.(md|docx|doc|txt|pdf|png|jpg|jpeg)$", "").trim();
        t = t.replaceAll("^BB-[A-Z]{2,4}-\\d{3}\\s+", "").trim();
        String stripped = t.replaceAll("^邦邦技术有限公司", "").trim();
        if (stripped.length() >= 4) t = stripped;
        return cleanEntityName(t);
    }

    private String normalizeDeptName(String raw) {
        if (raw == null) return "";
        String d = cleanEntityName(raw);
        return switch (d) {
            case "IT" -> "IT部";
            case "EHS" -> "EHS部";
            case "质量" -> "质量部";
            case "质量部IQC" -> "质量部";
            case "HR", "人事" -> "人力资源部";
            default -> d;
        };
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
        if (name.matches("^(MRB|EHS|EHS部|IT|IT部|HR|IQC|IPQC|质量部IQC)$")
                || name.matches(".*(部|中心|办|委员会|团队|小组|学院|公司|事业群)$")) return "DEPT";
        if (name.matches(".*(制度|规定|办法|规范|手册|指南|流程|标准|政策|条例|方案|协议|SOP|程序|模板|预案|检查表|清单|节选|新规)$")) return "POLICY";
        if (name.matches(".*(管理员|经理|总监|负责人|员工|审批人|架构师|主管|专员|总裁|董事|班组长|操作员|审核员|总指挥|指挥|监护人|代理人)$")) return "ROLE";
        if (name.matches(".*(系统|平台|服务|网关|引擎|模型|数据库|机器人|企微|微信|Ollama|Redis|MySQL|MinIO|RAG|OA|ERP|MES).*")) return "SYSTEM";
        return "CONCEPT";
    }

    private String cleanEntityName(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("[《》\"'“”‘’【】()（）\\[\\]]", "").trim();
        cleaned = cleaned.replaceAll("^(经|由|将|对|向|为|在|并|且|或|与|和|及|的|需|应|可|该|此|各|本)+", "");
        cleaned = cleaned.replaceAll("(的|等|和|及|与)$", "");
        if (cleaned.length() > 20) cleaned = cleaned.substring(0, 20);
        return cleaned.trim();
    }

    private boolean isValidEntity(String name) {
        if (name == null || name.length() < 2 || name.length() > 20) return false;
        if (name.matches("^\\d+.*") && !name.matches("^(5S|8D|3C).*")) return false;
        if (name.contains(":") || name.contains("：") || name.contains("|")) return false;
        if (name.matches("^(经|既|若|当|如|因|但|并|不|未|已).*")) return false;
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
                if (allTriples.size() >= 90) break;
            }
            if (allTriples.size() >= 90) break;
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
