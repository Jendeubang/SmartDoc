package com.javaee.aiservice.feedback;

import com.javaee.aiservice.agent.KnowledgeIndexAgent;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.aiservice.wecom.WeComBotService;
import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * QA thumbs-up/down feedback ledger & one-click FAQ promotion loop (modeled on InfoHub qafeedback).
 * Also implements WeComFeedbackHook for zero-token feedback recording from WeCom chats.
 */
@Service
public class QaFeedbackService implements WeComBotService.WeComFeedbackHook {
    private static final Set<String> RATINGS = Set.of("up", "down");
    private static final Set<String> STATUSES = Set.of("open", "resolved", "promoted", "ignored");
    private static final Set<String> CATEGORIES = Set.of("missing_info", "outdated", "inaccurate", "wrong_citation", "other");

    private final JdbcTemplate jdbc;
    private final DocumentServiceClient documents;
    private final KnowledgeIndexAgent indexAgent;
    private final HybridRoutingService hybridRouting;

    public QaFeedbackService(JdbcTemplate jdbc,
                             DocumentServiceClient documents,
                             KnowledgeIndexAgent indexAgent,
                             HybridRoutingService hybridRouting) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.indexAgent = indexAgent;
        this.hybridRouting = hybridRouting;
    }

    public Map<String, Object> submit(Map<String, Object> body, Long userId) {
        String rating = normalizeChoice(body.get("rating"), RATINGS, "", "反馈类型");
        if (rating.isEmpty()) throw new BusinessException("rating 必须为 up 或 down");
        String category = normalizeChoice(body.get("category"), CATEGORIES, "down".equals(rating) ? "inaccurate" : null, "问题分类");
        String channel = "wecom".equalsIgnoreCase(str(body.get("channel"))) ? "wecom" : "web";
        String traceId = str(body.get("traceId"));
        String conversationId = str(body.get("conversationId"));
        String kbId = strOr(body.get("knowledgeBaseId"), "default");
        String question = str(body.get("question"));
        String originalAnswer = str(body.get("originalAnswer"));
        String correction = str(body.get("correction"));

        // Hydrate question / originalAnswer / kbId from ai_rag_trace if traceId is supplied
        if (!traceId.isEmpty() && (question.isEmpty() || originalAnswer.isEmpty())) {
            try {
                List<Map<String, Object>> traces = jdbc.queryForList(
                        "SELECT conversation_id, knowledge_base_id, question, answer FROM ai_rag_trace WHERE trace_id=? LIMIT 1",
                        traceId);
                if (!traces.isEmpty()) {
                    Map<String, Object> t = traces.get(0);
                    if (conversationId.isEmpty()) conversationId = str(t.get("conversation_id"));
                    if ("default".equals(kbId) && !str(t.get("knowledge_base_id")).isEmpty()) kbId = str(t.get("knowledge_base_id"));
                    if (question.isEmpty()) question = str(t.get("question"));
                    if (originalAnswer.isEmpty()) originalAnswer = str(t.get("answer"));
                }
            } catch (Exception ignored) { }
        }

        String id = "fb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String initialStatus = "up".equals(rating) ? "resolved" : "open";
        jdbc.update("""
                INSERT INTO qa_feedback
                  (id, trace_id, conversation_id, knowledge_base_id, user_id, channel, rating,
                   category, question, original_answer, correction, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, nullIfBlank(traceId), nullIfBlank(conversationId), kbId, userId, channel, rating,
                category, nullIfBlank(question), nullIfBlank(originalAnswer), nullIfBlank(correction), initialStatus);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("rating", rating);
        out.put("status", initialStatus);
        out.put("knowledgeBaseId", kbId);
        return out;
    }

    /**
     * 检索未命中时自动登记为知识盲区（24 小时内同知识库同名问题自动去重）。
     */
    public String recordAutoBlindspot(Long userId, String kbId, String traceId,
                                      String conversationId, String question, String channel) {
        String q = question == null ? "" : question.trim();
        if (q.length() < 3) return null;
        String safeKbId = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        String safeChannel = "wecom".equalsIgnoreCase(channel) ? "wecom" : "web";
        try {
            Integer dup = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM qa_feedback
                    WHERE knowledge_base_id=? AND question=? AND status='open'
                      AND created_at >= DATE_SUB(NOW(), INTERVAL 24 HOUR)
                    """, Integer.class, safeKbId, q);
            if (dup != null && dup > 0) return null;
        } catch (Exception ignored) { }

        String id = "fb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try {
            jdbc.update("""
                    INSERT INTO qa_feedback
                      (id, trace_id, conversation_id, knowledge_base_id, user_id, channel, rating,
                       category, question, original_answer, correction, status)
                    VALUES (?, ?, ?, ?, ?, ?, 'down', 'missing_info', ?, '[未检索到相关资料]',
                            '[系统自动登记] 检索未命中相关资料，建议补充文档或一键沉淀 FAQ', 'open')
                    """, id, nullIfBlank(traceId), nullIfBlank(conversationId), safeKbId, userId, safeChannel, q);
            return id;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String recordFromWeCom(Long userId, String knowledgeBaseId, boolean positive, String comment) {
        String traceId = "";
        String question = "";
        String answer = "";
        String kbId = (knowledgeBaseId == null || knowledgeBaseId.isBlank()) ? "default" : knowledgeBaseId;
        try {
            List<Map<String, Object>> latest = jdbc.queryForList("""
                    SELECT trace_id, knowledge_base_id, question, answer
                    FROM ai_rag_trace WHERE user_id=? ORDER BY id DESC LIMIT 1
                    """, userId);
            if (!latest.isEmpty()) {
                Map<String, Object> t = latest.get(0);
                traceId = str(t.get("trace_id"));
                if (!str(t.get("knowledge_base_id")).isEmpty()) kbId = str(t.get("knowledge_base_id"));
                question = str(t.get("question"));
                answer = str(t.get("answer"));
            }
        } catch (Exception ignored) { }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rating", positive ? "up" : "down");
        payload.put("channel", "wecom");
        payload.put("traceId", traceId);
        payload.put("knowledgeBaseId", kbId);
        payload.put("question", question);
        payload.put("originalAnswer", answer);
        payload.put("correction", comment == null ? "" : comment);
        payload.put("category", positive ? null : "inaccurate");
        Map<String, Object> saved = submit(payload, userId);
        return positive
                ? "已收到您的点赞反馈（编号 `" + saved.get("id") + "`），感谢认可！"
                : "已零 Token 登记您的纠偏反馈（编号 `" + saved.get("id") + "`），管理员审核后可一键沉淀为标准 FAQ 入库。";
    }

    public Map<String, Object> summary(int days) {
        int safeDays = Math.max(1, Math.min(days, 365));
        Map<String, Object> totals = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(CASE WHEN rating='up' THEN 1 ELSE 0 END), 0) AS positiveCount,
                       COALESCE(SUM(CASE WHEN rating='down' THEN 1 ELSE 0 END), 0) AS negativeCount,
                       COALESCE(SUM(CASE WHEN rating='down' AND status='open' THEN 1 ELSE 0 END), 0) AS openBlindspots,
                       COALESCE(SUM(CASE WHEN status='promoted' THEN 1 ELSE 0 END), 0) AS promotedFaqs
                FROM qa_feedback
                WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                """, safeDays);
        long total = ((Number) totals.getOrDefault("total", 0)).longValue();
        long positive = ((Number) totals.getOrDefault("positiveCount", 0)).longValue();
        double satisfaction = total == 0 ? 100.0 : Math.round((positive * 1000.0) / total) / 10.0;

        List<Map<String, Object>> byCategory = jdbc.queryForList("""
                SELECT COALESCE(category, 'other') AS category, COUNT(*) AS count
                FROM qa_feedback
                WHERE rating='down' AND created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                GROUP BY category ORDER BY count DESC
                """, safeDays);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("positiveCount", positive);
        out.put("negativeCount", ((Number) totals.getOrDefault("negativeCount", 0)).longValue());
        out.put("openBlindspots", ((Number) totals.getOrDefault("openBlindspots", 0)).longValue());
        out.put("promotedFaqs", ((Number) totals.getOrDefault("promotedFaqs", 0)).longValue());
        out.put("satisfactionRate", satisfaction);
        out.put("byCategory", byCategory);
        return out;
    }

    public List<Map<String, Object>> list(String status, String rating, String kbId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        StringBuilder sql = new StringBuilder("""
                SELECT f.*, k.name AS kb_name, COALESCE(u.nickname, u.username) AS reporter_name
                FROM qa_feedback f
                LEFT JOIN knowledge_base k ON k.id = f.knowledge_base_id
                LEFT JOIN `user` u ON u.id = f.user_id
                WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            sql.append(" AND f.status=?");
            args.add(status.trim().toLowerCase(Locale.ROOT));
        }
        if (rating != null && !rating.isBlank() && !"all".equalsIgnoreCase(rating)) {
            sql.append(" AND f.rating=?");
            args.add(rating.trim().toLowerCase(Locale.ROOT));
        }
        if (kbId != null && !kbId.isBlank()) {
            sql.append(" AND f.knowledge_base_id=?");
            args.add(kbId.trim());
        }
        sql.append(" ORDER BY f.created_at DESC LIMIT ?");
        args.add(safeLimit);

        return jdbc.query(sql.toString(), (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("traceId", rs.getString("trace_id"));
            row.put("conversationId", rs.getString("conversation_id"));
            String kbIdVal = rs.getString("knowledge_base_id");
            String kbName = rs.getString("kb_name");
            if ("__ALL__".equals(kbIdVal)) {
                kbName = "联合全部知识库";
            } else if ((kbName == null || kbName.isBlank()) && "default".equals(kbIdVal)) {
                kbName = "历史默认知识库";
            }
            row.put("knowledgeBaseId", kbIdVal);
            row.put("kbName", kbName);
            row.put("userId", rs.getObject("user_id"));
            row.put("reporterName", rs.getString("reporter_name"));
            row.put("channel", rs.getString("channel"));
            row.put("rating", rs.getString("rating"));
            row.put("category", rs.getString("category"));
            row.put("question", rs.getString("question"));
            row.put("originalAnswer", rs.getString("original_answer"));
            row.put("correction", rs.getString("correction"));
            row.put("status", rs.getString("status"));
            row.put("promotedDocumentId", rs.getString("promoted_document_id"));
            row.put("resolvedBy", rs.getObject("resolved_by"));
            row.put("resolvedAt", rs.getTimestamp("resolved_at"));
            row.put("createdAt", rs.getTimestamp("created_at"));
            return row;
        }, args.toArray());
    }

    public Map<String, Object> update(String id, Map<String, Object> body, Long adminUserId) {
        Map<String, Object> existing = requireById(id);
        String nextStatus = body.containsKey("status")
                ? normalizeChoice(body.get("status"), STATUSES, str(existing.get("status")), "状态")
                : str(existing.get("status"));
        String correction = body.containsKey("correction") ? str(body.get("correction")) : str(existing.get("correction"));
        jdbc.update("""
                UPDATE qa_feedback SET status=?, correction=?, resolved_by=?, resolved_at=NOW(), updated_at=NOW()
                WHERE id=?
                """, nextStatus, nullIfBlank(correction), adminUserId, id);
        return requireById(id);
    }

    /**
     * One-click FAQ promotion: converts verified feedback + correction into a standard Markdown FAQ document,
     * persists it into the target knowledge base, and triggers sensitivity-aware indexing immediately.
     */
    @Transactional
    public Map<String, Object> promoteToFaq(String feedbackId, Map<String, Object> body, Long adminUserId) {
        Map<String, Object> fb = requireById(feedbackId);
        String targetKbId = strOr(body.get("knowledgeBaseId"), strOr(fb.get("knowledge_base_id"), "default"));
        String question = strOr(body.get("question"), str(fb.get("question")));
        String standardAnswer = strOr(body.get("standardAnswer"), str(fb.get("correction")));
        if (question.isEmpty()) throw new BusinessException("请填写 FAQ 标准问题");
        if (standardAnswer.isEmpty()) throw new BusinessException("请填写核实后的标准解答口径");

        Map<String, Object> kb = documents.getKnowledgeBase(targetKbId);
        String sensitivity = hybridRouting.normalizeLevel(kb.get("sensitivityLevel") == null
                ? "RESTRICTED" : String.valueOf(kb.get("sensitivityLevel")));
        boolean localOnly = hybridRouting.requiresLocal(sensitivity, hybridRouting.getConfig());

        String title = strOr(body.get("title"), "FAQ：" + (question.length() > 40 ? question.substring(0, 40) : question));
        String markdown = buildFaqMarkdown(title, question, standardAnswer, feedbackId);

        Map<String, Object> docPayload = new LinkedHashMap<>();
        docPayload.put("title", title);
        docPayload.put("content", markdown);
        docPayload.put("knowledgeBaseId", targetKbId);
        docPayload.put("category", "FAQ");
        docPayload.put("tags", List.of("FAQ", "知识盲区沉淀"));

        Map<String, Object> createdDoc = documents.createDocument(docPayload);
        String docId = str(createdDoc.get("id"));
        if (docId.isEmpty()) {
            throw new BusinessException("创建 FAQ 文档失败：未返回文档 ID");
        }

        // Trigger async indexing respecting KB sensitivity (local bge-m3 for sensitive KBs, cloud for public/internal)
        Map<String, Object> indexMeta = new LinkedHashMap<>();
        indexMeta.put("userId", String.valueOf(adminUserId));
        indexMeta.put("knowledgeBaseId", targetKbId);
        indexMeta.put("sensitivityLevel", sensitivity);
        indexMeta.put("localOnly", localOnly);
        Map<String, Object> job = indexAgent.indexDocumentAsync(docId, markdown, indexMeta);

        // Simultaneously upsert into kb_faq_entry so Web & WeCom immediately get 0-token direct hit!
        String faqEntryId = null;
        try {
            List<Map<String, Object>> existFaq = jdbc.queryForList(
                    "SELECT id FROM kb_faq_entry WHERE knowledge_base_id=? AND standard_question=? LIMIT 1",
                    targetKbId, question);
            if (!existFaq.isEmpty()) {
                faqEntryId = String.valueOf(existFaq.get(0).get("id"));
                jdbc.update("UPDATE kb_faq_entry SET answer=?, direct_hit_enabled=1, status=1 WHERE id=?",
                        standardAnswer, faqEntryId);
            } else {
                faqEntryId = "faq-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                jdbc.update("""
                        INSERT INTO kb_faq_entry
                          (id, knowledge_base_id, standard_question, similar_questions_json, negative_questions_json,
                           answer, category, direct_hit_enabled, hit_count, status, created_by)
                        VALUES (?, ?, ?, '[]', '[]', ?, '反馈纠偏', 1, 0, 1, ?)
                        """, faqEntryId, targetKbId, question, standardAnswer, adminUserId);
            }
        } catch (Exception ignored) { }

        jdbc.update("""
                UPDATE qa_feedback
                SET status='promoted', correction=?, promoted_document_id=?, resolved_by=?, resolved_at=NOW(), updated_at=NOW()
                WHERE id=?
                """, standardAnswer, docId, adminUserId, feedbackId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feedbackId", feedbackId);
        out.put("documentId", docId);
        if (faqEntryId != null) out.put("faqEntryId", faqEntryId);
        out.put("knowledgeBaseId", targetKbId);
        out.put("title", title);
        out.put("localOnly", localOnly);
        out.put("indexJobId", job.get("jobId"));
        return out;
    }

    public static String buildFaqMarkdown(String title, String question, String standardAnswer, String feedbackId) {
        return """
                # %s

                ## 常见问题
                %s

                ## 标准解答
                %s

                ---
                - 来源：问答反馈纠偏闭环（反馈编号：`%s`）
                - 沉淀时间：%s
                """.formatted(title, question, standardAnswer, feedbackId, LocalDateTime.now().withNano(0));
    }

    private Map<String, Object> requireById(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM qa_feedback WHERE id=?", id);
        if (rows.isEmpty()) throw new BusinessException("反馈记录不存在");
        return rows.get(0);
    }

    private String normalizeChoice(Object raw, Set<String> allowed, String fallback, String label) {
        String s = str(raw).toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return fallback == null ? "" : fallback;
        if (!allowed.contains(s)) throw new BusinessException(label + "取值无效: " + s);
        return s;
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }
    private String nullIfBlank(String s) { return (s == null || s.isBlank()) ? null : s; }
}
