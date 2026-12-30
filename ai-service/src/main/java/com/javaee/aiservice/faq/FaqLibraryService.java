package com.javaee.aiservice.faq;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.ChineseTextTokenizer;
import com.javaee.common.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Item 4: Dedicated InfoHub-aligned FAQ Knowledge Base engine.
 * - Supports standard question, multiple similar questions, negative (anti-match) questions,
 *   batch JSON/CSV import, and zero-hallucination direct hit return (0 LLM token cost).
 */
@Service
public class FaqLibraryService {
    private static final Logger log = LoggerFactory.getLogger(FaqLibraryService.class);
    private static final double DIRECT_HIT_THRESHOLD = 0.76;
    private static final double NEGATIVE_BLOCK_THRESHOLD = 0.72;

    private final JdbcTemplate jdbc;
    private final DocumentServiceClient documents;
    private final ObjectMapper json = new ObjectMapper();

    public FaqLibraryService(JdbcTemplate jdbc, DocumentServiceClient documents) {
        this.jdbc = jdbc;
        this.documents = documents;
    }

    @PostConstruct
    void ensureTable() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS kb_faq_entry (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      knowledge_base_id VARCHAR(64) NOT NULL,
                      standard_question VARCHAR(500) NOT NULL,
                      similar_questions_json TEXT NULL,
                      negative_questions_json TEXT NULL,
                      answer TEXT NOT NULL,
                      category VARCHAR(64) NULL,
                      direct_hit_enabled TINYINT(1) NOT NULL DEFAULT 1,
                      hit_count INT NOT NULL DEFAULT 0,
                      status TINYINT(1) NOT NULL DEFAULT 1,
                      created_by BIGINT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      INDEX idx_faq_kb_status (knowledge_base_id, status),
                      INDEX idx_faq_updated (updated_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
        } catch (Exception e) {
            log.debug("初始化 kb_faq_entry 跳过: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> list(String kbId, String keyword) {
        String safeKb = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        documents.getKnowledgeBase(safeKb);
        String kw = keyword == null ? "" : keyword.trim();
        List<Map<String, Object>> rows = kw.isEmpty()
                ? jdbc.queryForList("""
                        SELECT * FROM kb_faq_entry
                        WHERE knowledge_base_id=? AND status=1
                        ORDER BY hit_count DESC, updated_at DESC
                        """, safeKb)
                : jdbc.queryForList("""
                        SELECT * FROM kb_faq_entry
                        WHERE knowledge_base_id=? AND status=1
                          AND (standard_question LIKE CONCAT('%', ?, '%')
                               OR similar_questions_json LIKE CONCAT('%', ?, '%')
                               OR answer LIKE CONCAT('%', ?, '%'))
                        ORDER BY hit_count DESC, updated_at DESC
                        """, safeKb, kw, kw, kw);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            out.add(toDto(r));
        }
        return out;
    }

    public Map<String, Object> create(Map<String, Object> body, Long actorUserId) {
        String kbId = strOr(body.get("knowledgeBaseId"), "default");
        assertCanManageKb(kbId);
        String question = requiredText(body.get("standardQuestion"), "标准问题", 500);
        String answer = requiredText(body.get("answer"), "标准答案", 12000);
        List<String> similar = parseStringList(body.get("similarQuestions"));
        List<String> negative = parseStringList(body.get("negativeQuestions"));
        String category = optionalText(body.get("category"), 64);
        boolean directHit = !body.containsKey("directHitEnabled") || asBool(body.get("directHitEnabled"));

        String id = "faq-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_faq_entry
                  (id, knowledge_base_id, standard_question, similar_questions_json, negative_questions_json,
                   answer, category, direct_hit_enabled, hit_count, status, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 1, ?)
                """, id, kbId, question, toJson(similar), toJson(negative), answer, category,
                directHit ? 1 : 0, actorUserId);
        return getById(id);
    }

    public Map<String, Object> update(String id, Map<String, Object> body) {
        Map<String, Object> existing = getById(id);
        assertCanManageKb(String.valueOf(existing.get("knowledgeBaseId")));
        String question = body.containsKey("standardQuestion")
                ? requiredText(body.get("standardQuestion"), "标准问题", 500)
                : String.valueOf(existing.get("standardQuestion"));
        String answer = body.containsKey("answer")
                ? requiredText(body.get("answer"), "标准答案", 12000)
                : String.valueOf(existing.get("answer"));
        List<String> similar = body.containsKey("similarQuestions")
                ? parseStringList(body.get("similarQuestions"))
                : parseStringList(existing.get("similarQuestions"));
        List<String> negative = body.containsKey("negativeQuestions")
                ? parseStringList(body.get("negativeQuestions"))
                : parseStringList(existing.get("negativeQuestions"));
        String category = body.containsKey("category")
                ? optionalText(body.get("category"), 64)
                : optionalText(existing.get("category"), 64);
        boolean directHit = body.containsKey("directHitEnabled")
                ? asBool(body.get("directHitEnabled"))
                : Boolean.TRUE.equals(existing.get("directHitEnabled"));

        jdbc.update("""
                UPDATE kb_faq_entry
                SET standard_question=?, similar_questions_json=?, negative_questions_json=?,
                    answer=?, category=?, direct_hit_enabled=?, updated_at=NOW()
                WHERE id=?
                """, question, toJson(similar), toJson(negative), answer, category, directHit ? 1 : 0, id);
        return getById(id);
    }

    public void delete(String id) {
        Map<String, Object> existing = getById(id);
        assertCanManageKb(String.valueOf(existing.get("knowledgeBaseId")));
        jdbc.update("DELETE FROM kb_faq_entry WHERE id=?", id);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> batchImport(String kbId, List<Map<String, Object>> items, Long actorUserId) {
        String safeKb = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        assertCanManageKb(safeKb);
        if (items == null || items.isEmpty()) {
            throw new BusinessException("导入内容不能为空");
        }
        int imported = 0;
        int skipped = 0;
        for (Map<String, Object> item : items) {
            String q = item.get("standardQuestion") == null ? str(item.get("question")) : str(item.get("standardQuestion"));
            String a = str(item.get("answer"));
            if (q.isEmpty() || a.isEmpty()) {
                skipped++;
                continue;
            }
            Map<String, Object> payload = new LinkedHashMap<>(item);
            payload.put("knowledgeBaseId", safeKb);
            payload.put("standardQuestion", q);
            payload.put("answer", a);
            create(payload, actorUserId);
            imported++;
        }
        return Map.of("knowledgeBaseId", safeKb, "imported", imported, "skipped", skipped);
    }

    /**
     * Zero-hallucination FAQ direct-hit matcher (with negative-question anti-false-match guard).
     */
    public FaqMatch findDirectHit(String query, List<String> targetKbIds) {
        if (query == null || query.isBlank() || targetKbIds == null || targetKbIds.isEmpty()) {
            return null;
        }
        try {
            String placeholders = String.join(",", Collections.nCopies(targetKbIds.size(), "?"));
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM kb_faq_entry WHERE status=1 AND direct_hit_enabled=1 AND knowledge_base_id IN ("
                            + placeholders + ") LIMIT 500",
                    targetKbIds.toArray());
            FaqMatch best = selectBestMatch(query, rows);
            if (best != null) {
                try {
                    jdbc.update("UPDATE kb_faq_entry SET hit_count = hit_count + 1 WHERE id=?", best.id());
                } catch (Exception ignored) { }
            }
            return best;
        } catch (Exception e) {
            log.debug("FAQ 零幻觉直出检索跳过: {}", e.getMessage());
            return null;
        }
    }

    FaqMatch selectBestMatch(String query, List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) return null;
        String cleanQuery = normalizeQuestion(query);
        if (cleanQuery.length() < 2) return null;

        FaqMatch best = null;
        for (Map<String, Object> row : rows) {
            String stdQ = str(row.get("standard_question"));
            List<String> similar = fromJsonList(row.get("similar_questions_json"));
            List<String> negative = fromJsonList(row.get("negative_questions_json"));

            double bestPos = 0.0;
            String matchedText = stdQ;
            if (!hasExtraUnmatchedSubQuestion(query, stdQ)) {
                bestPos = questionSimilarity(cleanQuery, normalizeQuestion(stdQ));
            }
            for (String sq : similar) {
                if (hasExtraUnmatchedSubQuestion(query, sq)) continue;
                double s = questionSimilarity(cleanQuery, normalizeQuestion(sq));
                if (s > bestPos) {
                    bestPos = s;
                    matchedText = sq;
                }
            }
            if (bestPos < DIRECT_HIT_THRESHOLD) continue;

            // Negative-question guard: block false positive if query closely matches any negative example!
            double bestNeg = 0.0;
            for (String nq : negative) {
                bestNeg = Math.max(bestNeg, questionSimilarity(cleanQuery, normalizeQuestion(nq)));
            }
            if (bestNeg >= NEGATIVE_BLOCK_THRESHOLD && bestNeg >= bestPos - 0.05) {
                continue;
            }

            if (best == null || bestPos > best.score()) {
                best = new FaqMatch(
                        str(row.get("id")),
                        str(row.get("knowledge_base_id")),
                        stdQ,
                        matchedText,
                        str(row.get("answer")),
                        bestPos
                );
            }
        }
        return best;
    }

    /**
     * Guard against short-circuiting compound multi-question prompts to a single static FAQ
     * (e.g. "请假超过1天要谁审批？紧急加班最晚多久补单？1+1等于几").
     */
    static boolean hasExtraUnmatchedSubQuestion(String rawQuery, String rawCandidate) {
        if (rawQuery == null || rawCandidate == null) return false;
        List<String> queryClauses = splitSubQuestions(rawQuery);
        List<String> candidateClauses = splitSubQuestions(rawCandidate);
        String normQuery = normalizeQuestion(rawQuery);
        String normCandidate = normalizeQuestion(rawCandidate);
        if (normQuery.isEmpty() || normCandidate.isEmpty()) return false;

        if (queryClauses.size() > candidateClauses.size()) {
            for (String clause : queryClauses) {
                String nc = stripPoliteFiller(normalizeQuestion(clause));
                if (nc.length() < 2) continue;
                if (!normCandidate.contains(nc) && questionSimilarity(nc, normCandidate) < 0.55) {
                    return true;
                }
            }
        }

        if (normQuery.contains(normCandidate)) {
            String remainder = stripPoliteFiller(normQuery.replace(normCandidate, ""));
            if (remainder.length() >= 3) {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitSubQuestions(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> parts = new ArrayList<>();
        for (String p : raw.split("[？?。；;\\r\\n]+")) {
            String t = p.trim();
            if (!t.isEmpty()) parts.add(t);
        }
        return parts;
    }

    private static String stripPoliteFiller(String text) {
        if (text == null) return "";
        return text.replaceAll("(请问|麻烦|问一下|问下|一下|告诉我|帮我查下|帮我查|查下|看看|谢谢|呢|吗|呀|啊|吧|哦|哈)", "").trim();
    }

    static double questionSimilarity(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        if (a.equals(b)) return 1.0;
        if ((a.contains(b) || b.contains(a)) && Math.min(a.length(), b.length()) >= 4) {
            double ratio = (double) Math.min(a.length(), b.length()) / Math.max(a.length(), b.length());
            if (ratio >= 0.6) return 0.85 + 0.14 * ratio;
        }
        Set<String> setA = new HashSet<>(ChineseTextTokenizer.tokenize(a));
        Set<String> setB = new HashSet<>(ChineseTextTokenizer.tokenize(b));
        if (setA.isEmpty() || setB.isEmpty()) return 0.0;
        int inter = 0;
        for (String t : setA) {
            if (setB.contains(t)) inter++;
        }
        int union = setA.size() + setB.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    static String normalizeQuestion(String q) {
        if (q == null) return "";
        return q.toLowerCase(Locale.ROOT)
                .replaceAll("[？?！!。，,、；;：:\\s\"'“”‘’（）()]+", "")
                .replaceAll("^(请问|麻烦问下|帮我查一下|查一下|想问下)", "")
                .trim();
    }

    private Map<String, Object> getById(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM kb_faq_entry WHERE id=?", id);
        if (rows.isEmpty()) throw new BusinessException("FAQ 条目不存在");
        return toDto(rows.get(0));
    }

    private void assertCanManageKb(String kbId) {
        Map<String, Object> kb = documents.getKnowledgeBase(kbId);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) {
            throw new SecurityException("仅知识库管理员可维护 FAQ 专库");
        }
    }

    private Map<String, Object> toDto(Map<String, Object> r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.get("id"));
        out.put("knowledgeBaseId", r.get("knowledge_base_id"));
        out.put("standardQuestion", r.get("standard_question"));
        out.put("similarQuestions", fromJsonList(r.get("similar_questions_json")));
        out.put("negativeQuestions", fromJsonList(r.get("negative_questions_json")));
        out.put("answer", r.get("answer"));
        out.put("category", r.get("category"));
        out.put("directHitEnabled", asBool(r.get("direct_hit_enabled")));
        out.put("hitCount", r.get("hit_count"));
        out.put("updatedAt", r.get("updated_at"));
        return out;
    }

    private List<String> parseStringList(Object raw) {
        if (raw == null) return List.of();
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                String s = str(item);
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } else {
            for (String line : String.valueOf(raw).split("[\\r\\n]+")) {
                String s = line.trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    private List<String> fromJsonList(Object raw) {
        if (raw == null) return List.of();
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return List.of();
        try {
            return json.readValue(s, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(List<String> list) {
        try {
            return json.writeValueAsString(list == null ? List.of() : list);
        } catch (Exception e) {
            return "[]";
        }
    }

    private String requiredText(Object raw, String label, int max) {
        String s = str(raw);
        if (s.isEmpty()) throw new BusinessException(label + "不能为空");
        if (s.length() > max) throw new BusinessException(label + "不能超过" + max + "字");
        return s;
    }

    private String optionalText(Object raw, int max) {
        String s = str(raw);
        if (s.isEmpty()) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    private boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return v != null && ("1".equals(String.valueOf(v)) || "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }

    public record FaqMatch(String id, String knowledgeBaseId, String standardQuestion,
                           String matchedText, String answer, double score) {}
}
