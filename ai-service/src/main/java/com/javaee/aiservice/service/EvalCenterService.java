package com.javaee.aiservice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.rag.ChineseTextTokenizer;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.common.exception.BusinessException;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * 后台内置「准确率评测中心」服务（对标 InfoHub eval_center.go）：
 * - 管理金标准评测题库（问题、期望命中文档、期望关键词、是否应拒答）
 * - 支持 Hybrid 混合检索评测 & Lexical 离线词法回归评测
 * - 持久化每次评测批次与单题得分明细，方便调优对比与毕设实验复现
 */
@Service
public class EvalCenterService {
    private static final double REFUSAL_SCORE_THRESHOLD = 0.45;
    private static final double HYBRID_REFUSAL_LOW_FLOOR = 0.72;
    private static final double HYBRID_REFUSAL_HIGH_CEILING = 0.86;
    private static final double HYBRID_TERM_COVERAGE_FLOOR = 0.40;
    private static final Set<String> REFUSAL_STOP_TOKENS = Set.of(
            "公司", "员工", "什么", "多少", "如何", "怎么", "请问", "是否", "哪些", "哪里",
            "需要", "可以", "能否", "邦邦", "技术", "有限", "有限公司", "制度", "规定",
            "标准", "流程", "管理", "要求", "一下", "这个", "那个", "分别", "以及", "现在"
    );
    private final JdbcTemplate jdbc;
    private final KnowledgeBase knowledgeBase;
    private final ObjectMapper mapper = new ObjectMapper();

    public EvalCenterService(JdbcTemplate jdbc, KnowledgeBase knowledgeBase) {
        this.jdbc = jdbc;
        this.knowledgeBase = knowledgeBase;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initSchema() {
        ensureTables();
        seedDefaultSuiteIfEmpty();
    }

    private void ensureTables() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_eval_suite (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      name VARCHAR(128) NOT NULL,
                      description VARCHAR(500) NULL,
                      kb_ids_json TEXT NULL,
                      cases_json LONGTEXT NOT NULL,
                      created_by BIGINT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_eval_run (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      suite_id VARCHAR(64) NOT NULL,
                      suite_name VARCHAR(128) NOT NULL,
                      mode VARCHAR(24) NOT NULL DEFAULT 'hybrid',
                      total_cases INT NOT NULL DEFAULT 0,
                      passed_cases INT NOT NULL DEFAULT 0,
                      hit_rate DECIMAL(5,2) NOT NULL DEFAULT 0,
                      keyword_rate DECIMAL(5,2) NOT NULL DEFAULT 0,
                      refusal_accuracy DECIMAL(5,2) NOT NULL DEFAULT 0,
                      avg_latency_ms INT NOT NULL DEFAULT 0,
                      results_json LONGTEXT NULL,
                      created_by BIGINT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      INDEX idx_eval_run_suite (suite_id, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
        } catch (Exception ignored) { }
    }

    private void seedDefaultSuiteIfEmpty() {
        try {
            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM ai_eval_suite", Integer.class);
            if (cnt != null && cnt > 0) return;
            List<Map<String, Object>> cases = List.of(
                    Map.of(
                            "id", "case-1",
                            "question", "公司报销审批流程或差旅费标准是什么？",
                            "expectedDoc", "",
                            "expectedKeywords", List.of("报销", "审批"),
                            "expectRefusal", false,
                            "category", "财务制度"
                    ),
                    Map.of(
                            "id", "case-2",
                            "question", "最近群聊日报里有哪些关键工作进展？",
                            "expectedDoc", "群聊日报",
                            "expectedKeywords", List.of("群聊", "日报"),
                            "expectRefusal", false,
                            "category", "群聊沉淀"
                    ),
                    Map.of(
                            "id", "case-3",
                            "question", "火星殖民地第三基地食堂今天的午饭菜单是什么？",
                            "expectedDoc", "",
                            "expectedKeywords", List.of(),
                            "expectRefusal", true,
                            "category", "越界拒答"
                    )
            );
            jdbc.update("""
                    INSERT INTO ai_eval_suite (id, name, description, kb_ids_json, cases_json, created_by)
                    VALUES ('suite-default-enterprise', '企业知识库基础评测集',
                            '包含制度召回、群聊沉淀召回与越界拒答测试，可用于日常回归与论文实验评测',
                            '[]', ?, NULL)
                    """, mapper.writeValueAsString(cases));
        } catch (Exception ignored) { }
    }

    public List<Map<String, Object>> listSuites() {
        ensureTables();
        return jdbc.query("SELECT * FROM ai_eval_suite ORDER BY updated_at DESC", (rs, n) -> mapSuiteRow(rs));
    }

    public Map<String, Object> saveSuite(Map<String, Object> body, Long userId) {
        ensureTables();
        if (body == null) throw new BusinessException("评测题库内容不能为空");
        String name = str(body.get("name"));
        if (name.isEmpty()) throw new BusinessException("请填写评测题库名称");
        String desc = str(body.get("description"));
        List<String> kbIds = toStringList(body.get("kbIds"));
        List<Map<String, Object>> cases = normalizeCases(body.get("cases"));
        if (cases.isEmpty()) throw new BusinessException("请至少添加一道评测题目");

        String id = str(body.get("id"));
        boolean isUpdate = !id.isEmpty() && existsSuite(id);
        if (!isUpdate) {
            id = "suite-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        }
        try {
            String kbIdsJson = mapper.writeValueAsString(kbIds);
            String casesJson = mapper.writeValueAsString(cases);
            if (isUpdate) {
                jdbc.update("""
                        UPDATE ai_eval_suite SET name=?, description=?, kb_ids_json=?, cases_json=?, updated_at=NOW()
                        WHERE id=?
                        """, name, desc, kbIdsJson, casesJson, id);
            } else {
                jdbc.update("""
                        INSERT INTO ai_eval_suite (id, name, description, kb_ids_json, cases_json, created_by)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, id, name, desc, kbIdsJson, casesJson, userId);
            }
        } catch (Exception e) {
            throw new BusinessException("保存评测题库失败: " + e.getMessage());
        }
        final String finalId = id;
        return listSuites().stream().filter(s -> finalId.equals(s.get("id"))).findFirst().orElseThrow();
    }

    public void deleteSuite(String id) {
        ensureTables();
        jdbc.update("DELETE FROM ai_eval_run WHERE suite_id=?", id);
        jdbc.update("DELETE FROM ai_eval_suite WHERE id=?", id);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> runSuite(String suiteId, String mode, int topK, Long userId) {
        ensureTables();
        Map<String, Object> suite = listSuites().stream()
                .filter(s -> suiteId.equals(String.valueOf(s.get("id"))))
                .findFirst()
                .orElseThrow(() -> new BusinessException("评测题库不存在"));

        String normMode = "lexical".equalsIgnoreCase(mode) ? "lexical" : "hybrid";
        int safeTopK = Math.max(1, Math.min(topK, 10));
        List<String> kbIds = (List<String>) suite.getOrDefault("kbIds", List.of());
        List<Map<String, Object>> cases = (List<Map<String, Object>>) suite.getOrDefault("cases", List.of());

        Map<String, String> docTitles = loadDocTitleMap();
        Set<String> allowedDocIds = loadAllowedDocIds(kbIds);

        List<Map<String, Object>> results = new ArrayList<>();
        int positiveTotal = 0;
        int positiveDocHits = 0;
        double positiveKwSum = 0.0;
        int refusalTotal = 0;
        int refusalPassed = 0;
        int passedCount = 0;
        long latencySum = 0L;

        for (Map<String, Object> c : cases) {
            String q = str(c.get("question"));
            String expectedDoc = str(c.get("expectedDoc"));
            List<String> expectedKeywords = toStringList(c.get("expectedKeywords"));
            boolean expectRefusal = Boolean.TRUE.equals(c.get("expectRefusal"));
            String category = strOr(c.get("category"), "通用");
            String caseId = strOr(c.get("id"), "case-" + (results.size() + 1));

            long t0 = System.currentTimeMillis();
            List<Map<String, Object>> rawHits = retrieveForEval(q, safeTopK, normMode, kbIds);
            long latencyMs = Math.max(1L, System.currentTimeMillis() - t0);
            latencySum += latencyMs;

            List<Map<String, Object>> hits = new ArrayList<>();
            for (Map<String, Object> h : rawHits) {
                String docId = extractDocId(h);
                if (!docId.isEmpty() && !docTitles.isEmpty() && !docTitles.containsKey(docId)) continue;
                if (allowedDocIds != null && !docId.isEmpty() && !allowedDocIds.contains(docId)) continue;
                hits.add(h);
            }

            double topScore = 0.0;
            List<String> matchedDocs = new ArrayList<>();
            StringBuilder combinedText = new StringBuilder();
            for (Map<String, Object> h : hits) {
                double sc = extractScore(h);
                if (sc > topScore) topScore = sc;
                String docId = extractDocId(h);
                String title = docTitles.getOrDefault(docId, str(h.getOrDefault("title", docId)));
                if (!title.isEmpty() && !matchedDocs.contains(title)) matchedDocs.add(title);
                combinedText.append(' ').append(title).append(' ').append(str(h.get("content")));
            }
            String lowerCombined = combinedText.toString().toLowerCase(Locale.ROOT);

            boolean docHit;
            double kwRate;
            boolean passed;
            if (expectRefusal) {
                refusalTotal++;
                boolean refusedOk = isRefusedForEval(normMode, q, hits, topScore, lowerCombined);
                if (refusedOk) refusalPassed++;
                docHit = refusedOk;
                kwRate = refusedOk ? 100.0 : 0.0;
                passed = refusedOk;
            } else {
                positiveTotal++;
                if (expectedDoc.isEmpty()) {
                    docHit = !hits.isEmpty();
                } else {
                    String ed = expectedDoc.toLowerCase(Locale.ROOT);
                    docHit = hits.stream().anyMatch(h -> {
                        String docId = extractDocId(h);
                        String title = docTitles.getOrDefault(docId, str(h.get("title")));
                        return title.toLowerCase(Locale.ROOT).contains(ed) || docId.toLowerCase(Locale.ROOT).contains(ed);
                    });
                }
                if (docHit) positiveDocHits++;

                if (expectedKeywords.isEmpty()) {
                    kwRate = docHit ? 100.0 : 0.0;
                } else {
                    long hitKw = expectedKeywords.stream()
                            .filter(k -> lowerCombined.contains(k.toLowerCase(Locale.ROOT)))
                            .count();
                    kwRate = round2((hitKw * 100.0) / expectedKeywords.size());
                }
                positiveKwSum += kwRate;
                passed = docHit && (expectedKeywords.isEmpty() || kwRate >= 50.0);
            }
            if (passed) passedCount++;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("caseId", caseId);
            item.put("question", q);
            item.put("category", category);
            item.put("expectRefusal", expectRefusal);
            item.put("passed", passed);
            item.put("docHit", docHit);
            item.put("keywordRate", kwRate);
            item.put("topScore", round3(topScore));
            item.put("latencyMs", latencyMs);
            item.put("matchedDocs", matchedDocs.size() > 3 ? matchedDocs.subList(0, 3) : matchedDocs);
            results.add(item);
        }

        int total = cases.size();
        double hitRate = positiveTotal == 0 ? 100.0 : round2((positiveDocHits * 100.0) / positiveTotal);
        double keywordRate = positiveTotal == 0 ? 100.0 : round2(positiveKwSum / positiveTotal);
        double refusalAccuracy = refusalTotal == 0 ? 100.0 : round2((refusalPassed * 100.0) / refusalTotal);
        double passRate = total == 0 ? 0.0 : round2((passedCount * 100.0) / total);
        int avgLatency = total == 0 ? 0 : (int) Math.round((double) latencySum / total);

        String runId = "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        String resultsJson = "[]";
        try {
            resultsJson = mapper.writeValueAsString(results);
        } catch (Exception ignored) { }

        jdbc.update("""
                INSERT INTO ai_eval_run
                  (id, suite_id, suite_name, mode, total_cases, passed_cases, hit_rate,
                   keyword_rate, refusal_accuracy, avg_latency_ms, results_json, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, runId, suiteId, String.valueOf(suite.get("name")), normMode,
                total, passedCount,
                BigDecimal.valueOf(hitRate).setScale(2, RoundingMode.HALF_UP),
                BigDecimal.valueOf(keywordRate).setScale(2, RoundingMode.HALF_UP),
                BigDecimal.valueOf(refusalAccuracy).setScale(2, RoundingMode.HALF_UP),
                avgLatency, resultsJson, userId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", runId);
        out.put("suiteId", suiteId);
        out.put("suiteName", suite.get("name"));
        out.put("mode", normMode);
        out.put("totalCases", total);
        out.put("passedCases", passedCount);
        out.put("passRate", passRate);
        out.put("hitRate", hitRate);
        out.put("keywordRate", keywordRate);
        out.put("refusalAccuracy", refusalAccuracy);
        out.put("avgLatencyMs", avgLatency);
        out.put("results", results);
        out.put("createdAt", new Date());
        return out;
    }

    public List<Map<String, Object>> listRuns(String suiteId, int limit) {
        ensureTables();
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String sql = (suiteId != null && !suiteId.isBlank())
                ? "SELECT * FROM ai_eval_run WHERE suite_id=? ORDER BY created_at DESC LIMIT ?"
                : "SELECT * FROM ai_eval_run ORDER BY created_at DESC LIMIT ?";
        Object[] args = (suiteId != null && !suiteId.isBlank())
                ? new Object[]{suiteId.trim(), safeLimit}
                : new Object[]{safeLimit};
        return jdbc.query(sql, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            int total = rs.getInt("total_cases");
            int passed = rs.getInt("passed_cases");
            m.put("id", rs.getString("id"));
            m.put("suiteId", rs.getString("suite_id"));
            m.put("suiteName", rs.getString("suite_name"));
            m.put("mode", rs.getString("mode"));
            m.put("totalCases", total);
            m.put("passedCases", passed);
            m.put("passRate", total == 0 ? 0.0 : round2((passed * 100.0) / total));
            m.put("hitRate", rs.getDouble("hit_rate"));
            m.put("keywordRate", rs.getDouble("keyword_rate"));
            m.put("refusalAccuracy", rs.getDouble("refusal_accuracy"));
            m.put("avgLatencyMs", rs.getInt("avg_latency_ms"));
            m.put("results", parseListOfMaps(rs.getString("results_json")));
            m.put("createdAt", rs.getTimestamp("created_at"));
            return m;
        }, args);
    }

    /**
     * Calibrated refusal evaluation gate:
     * - lexical: top BM25 score below REFUSAL_SCORE_THRESHOLD (0.45)
     * - hybrid:  handles Chinese dense-embedding cosine plateau (0.70~0.85) by combining
     *            similarity floor with distinctive query-term coverage against retrieved text.
     */
    static boolean isRefusedForEval(String mode, String query, List<Map<String, Object>> hits,
                                    double topScore, String lowerCombined) {
        if (hits == null || hits.isEmpty()) return true;
        if ("lexical".equalsIgnoreCase(mode)) {
            return topScore < REFUSAL_SCORE_THRESHOLD;
        }
        if (topScore < HYBRID_REFUSAL_LOW_FLOOR) return true;
        if (topScore >= HYBRID_REFUSAL_HIGH_CEILING) return false;

        Set<String> distinctive = new LinkedHashSet<>();
        for (String tok : ChineseTextTokenizer.tokenize(query == null ? "" : query)) {
            String t = tok == null ? "" : tok.trim().toLowerCase(Locale.ROOT);
            if (t.length() < 2 || REFUSAL_STOP_TOKENS.contains(t)) continue;
            distinctive.add(t);
        }
        if (distinctive.isEmpty()) return topScore < HYBRID_REFUSAL_LOW_FLOOR;
        String haystack = lowerCombined == null ? "" : lowerCombined.toLowerCase(Locale.ROOT);
        long matched = distinctive.stream().filter(haystack::contains).count();
        double coverage = (double) matched / distinctive.size();
        return coverage < HYBRID_TERM_COVERAGE_FLOOR;
    }

    private List<Map<String, Object>> retrieveForEval(String query, int topK, String mode, List<String> kbIds) {
        Map<String, Object> filters = new HashMap<>();
        if (kbIds != null && kbIds.size() == 1) {
            filters.put("knowledgeBaseId", kbIds.get(0));
        }
        if ("lexical".equals(mode)) {
            return knowledgeBase.bm25OnlySearch(query, topK, filters);
        }
        try {
            return knowledgeBase.hybridSearch(query, topK, DocumentSegmenter.StrategyType.CHAPTER, filters);
        } catch (Exception e) {
            return knowledgeBase.bm25OnlySearch(query, topK, filters);
        }
    }

    private String extractDocId(Map<String, Object> hit) {
        Object metaObj = hit.get("metadata");
        if (metaObj instanceof Map<?, ?> meta) {
            if (meta.get("documentId") != null) return String.valueOf(meta.get("documentId"));
            if (meta.get("docId") != null) return String.valueOf(meta.get("docId"));
        }
        if (hit.get("documentId") != null) return String.valueOf(hit.get("documentId"));
        String id = str(hit.get("id"));
        int sep = id.indexOf("_seg_");
        return sep > 0 ? id.substring(0, sep) : id;
    }

    private double extractScore(Map<String, Object> hit) {
        for (String key : List.of("score", "similarity", "rrfScore", "bm25Score")) {
            Object v = hit.get(key);
            if (v instanceof Number n) return n.doubleValue();
        }
        return 0.0;
    }

    private Map<String, String> loadDocTitleMap() {
        Map<String, String> map = new HashMap<>();
        try {
            jdbc.query("SELECT id, title FROM document WHERE status='active'", rs -> {
                map.put(rs.getString("id"), rs.getString("title"));
            });
        } catch (Exception ignored) { }
        return map;
    }

    private Set<String> loadAllowedDocIds(List<String> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) return null;
        Set<String> ids = new HashSet<>();
        String placeholders = String.join(",", Collections.nCopies(kbIds.size(), "?"));
        try {
            jdbc.query("SELECT id FROM document WHERE status='active' AND knowledge_base_id IN (" + placeholders + ")",
                    rs -> { ids.add(rs.getString("id")); }, kbIds.toArray());
        } catch (Exception ignored) { }
        return ids;
    }

    private boolean existsSuite(String id) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM ai_eval_suite WHERE id=?", Integer.class, id);
        return c != null && c > 0;
    }

    private Map<String, Object> mapSuiteRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        List<Map<String, Object>> cases = parseListOfMaps(rs.getString("cases_json"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("kbIds", parseStringListJson(rs.getString("kb_ids_json")));
        m.put("cases", cases);
        m.put("caseCount", cases.size());
        m.put("updatedAt", rs.getTimestamp("updated_at"));
        return m;
    }

    private List<Map<String, Object>> normalizeCases(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) return out;
        int idx = 1;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String q = str(m.get("question"));
            if (q.isEmpty()) continue;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", strOr(m.get("id"), "case-" + idx++));
            c.put("question", q);
            c.put("expectedDoc", str(m.get("expectedDoc")));
            c.put("expectedKeywords", toStringList(m.get("expectedKeywords")));
            c.put("expectRefusal", Boolean.TRUE.equals(m.get("expectRefusal")) || "true".equalsIgnoreCase(str(m.get("expectRefusal"))));
            c.put("category", strOr(m.get("category"), "通用"));
            out.add(c);
        }
        return out;
    }

    private List<String> toStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                String s = str(o);
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,，;；\\s]+")) {
                String t = part.trim();
                if (!t.isEmpty() && !out.contains(t)) out.add(t);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseListOfMaps(String jsonStr) {
        if (jsonStr == null || jsonStr.isBlank()) return List.of();
        try { return mapper.readValue(jsonStr, List.class); } catch (Exception e) { return List.of(); }
    }

    @SuppressWarnings("unchecked")
    private List<String> parseStringListJson(String jsonStr) {
        if (jsonStr == null || jsonStr.isBlank()) return List.of();
        try { return mapper.readValue(jsonStr, List.class); } catch (Exception e) { return List.of(); }
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }
    private double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }
}
