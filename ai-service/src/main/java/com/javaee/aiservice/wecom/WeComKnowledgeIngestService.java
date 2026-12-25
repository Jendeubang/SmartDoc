package com.javaee.aiservice.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.*;

/**
 * 企微群聊知识沉淀服务（方案 1）：
 * 1) /沉淀 [标题] | 群聊内容：AI 自动去口水话提炼结构化 Markdown，写入知识库并父子分段建索（涉密库禁止外发云端）；
 * 2) /faq 问题 | 答案：写入 kb_faq_entry 专库，后续高频提问 0 Token 零幻觉直出；
 * 3) 转发文件/图片：通过企微 media/get 拉取原件 → 上传 file-service (MinIO + ClamAV) → 创建文档自动解析/OCR → 父子分段建索。
 */
@Service
public class WeComKnowledgeIngestService {
    private static final Logger log = LoggerFactory.getLogger(WeComKnowledgeIngestService.class);

    private final JdbcTemplate jdbc;
    private final DocumentServiceClient documentClient;
    private final KnowledgeBase knowledgeBase;
    private final ChatService chatService;
    private final WeComMessageSender sender;
    private final ObjectMapper json = new ObjectMapper();

    public WeComKnowledgeIngestService(JdbcTemplate jdbc,
                                       DocumentServiceClient documentClient,
                                       KnowledgeBase knowledgeBase,
                                       ChatService chatService,
                                       WeComMessageSender sender) {
        this.jdbc = jdbc;
        this.documentClient = documentClient;
        this.knowledgeBase = knowledgeBase;
        this.chatService = chatService;
        this.sender = sender;
    }

    /**
     * 1. 处理 /沉淀 指令：AI 去噪整理结构化文档 + 入库 + 建索。
     */
    public Map<String, Object> ingestChatText(Long userId, String role, String wecomUserId,
                                              String kbId, String explicitTitle, String rawContent) {
        String cleanRaw = rawContent == null ? "" : rawContent.trim();
        if (cleanRaw.length() < 6) {
            throw new BusinessException("沉淀内容过短，请使用格式：`/沉淀 标题 | 讨论内容` 或直接粘贴群聊记录");
        }
        String safeKbId = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        Map<String, Object> kb = documentClient.runAsUser(userId, role, () -> documentClient.getKnowledgeBase(safeKbId));
        String kbName = String.valueOf(kb.getOrDefault("name", safeKbId));
        String sensitivity = String.valueOf(kb.getOrDefault("sensitivityLevel", "INTERNAL"));
        boolean reviewRequired = Boolean.TRUE.equals(kb.get("reviewRequired"));

        // 涉密/机密知识库禁止发往云端模型，仅做本地安全清洗整理
        StructuredDoc docDraft = HybridRoutingService.isLocalOnlyLevel(sensitivity)
                ? buildLocalStructuredDoc(explicitTitle, cleanRaw)
                : refineWithLlm(explicitTitle, cleanRaw);

        Map<String, Object> created = documentClient.runAsUser(userId, role,
                () -> documentClient.importTextDocument(safeKbId, docDraft.title(), docDraft.content(), "企微群聊沉淀"));
        String docId = String.valueOf(created.get("id"));

        // 立即建立父子分段索引（未审核文档仍会由 document_governance 拦截检索，审核通过后即刻可查）
        int segmentCount = indexDocumentSafe(docId, docDraft.content(), safeKbId, docDraft.title());
        audit("WECOM_BOT_INGEST_DOC", userId, role, docId,
                Map.of("wecomUserId", wecomUserId, "knowledgeBaseId", safeKbId, "title", docDraft.title(), "aiRefined", docDraft.aiRefined()));

        String statusText = reviewRequired ? "已进入「待审核草稿」，管理员审核通过后参与问答检索" : "已自动发布并完成检索建索";
        String reply = "**✅ 群聊内容已沉淀到知识库**\n"
                + "> **标题**：《" + docDraft.title() + "》\n"
                + "> **目标知识库**：" + kbName + "（`" + safeKbId + "`）\n"
                + "> **整理方式**：" + (docDraft.aiRefined() ? "AI 自动去噪并结构化整理" : "本地安全直存（涉密保护/快速落库）") + "\n"
                + "> **入库状态**：" + statusText + (segmentCount > 0 ? "（" + segmentCount + " 个分段）" : "") + "\n\n"
                + previewSnippet(docDraft.content(), 240);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ingested_doc");
        out.put("documentId", docId);
        out.put("title", docDraft.title());
        out.put("knowledgeBaseId", safeKbId);
        out.put("reviewRequired", reviewRequired);
        out.put("aiRefined", docDraft.aiRefined());
        out.put("reply", reply);
        return out;
    }

    /**
     * 2. 处理 /faq 指令：沉淀标准问答对到 kb_faq_entry（高频提问零幻觉直出）。
     */
    public Map<String, Object> ingestFaq(Long userId, String role, String wecomUserId,
                                         String kbId, String rawInput) {
        FaqPair pair = parseFaqPair(rawInput);
        if (pair == null) {
            throw new BusinessException("格式不正确，请使用：`/faq 标准问题 | 标准答案`（或 `问：... 答：...`）");
        }
        String safeKbId = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        Map<String, Object> kb = documentClient.runAsUser(userId, role, () -> documentClient.getKnowledgeBase(safeKbId));
        String kbName = String.valueOf(kb.getOrDefault("name", safeKbId));
        boolean canManage = Boolean.TRUE.equals(kb.get("canManage")) || "ADMIN".equalsIgnoreCase(role);
        boolean reviewRequired = Boolean.TRUE.equals(kb.get("reviewRequired"));
        boolean directHit = canManage || !reviewRequired;

        String faqId = "faq-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO kb_faq_entry
                  (id, knowledge_base_id, standard_question, similar_questions_json, negative_questions_json,
                   answer, category, direct_hit_enabled, hit_count, status, created_by)
                VALUES (?, ?, ?, '[]', '[]', ?, '企微沉淀', ?, 0, 1, ?)
                """, faqId, safeKbId, pair.question(), pair.answer(), directHit ? 1 : 0, userId);

        audit("WECOM_BOT_INGEST_FAQ", userId, role, faqId,
                Map.of("wecomUserId", wecomUserId, "knowledgeBaseId", safeKbId, "question", pair.question(), "directHit", directHit));

        String reply = "**✅ FAQ 问答已沉淀到专库**\n"
                + "> **标准问题**：" + pair.question() + "\n"
                + "> **标准答案**：" + previewSnippet(pair.answer(), 220) + "\n"
                + "> **目标知识库**：" + kbName + "（`" + safeKbId + "`）\n"
                + "> **生效状态**：" + (directHit ? "已开启高置信零幻觉直出（立即生效）" : "已保存为待审核 FAQ，管理员开启直出后生效");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ingested_faq");
        out.put("faqId", faqId);
        out.put("standardQuestion", pair.question());
        out.put("answer", pair.answer());
        out.put("knowledgeBaseId", safeKbId);
        out.put("directHitEnabled", directHit);
        out.put("reply", reply);
        return out;
    }

    /**
     * 3a. 企微真实回调收到转发文件或图片：先调 media/get 拉取原件，再走统一文件入库流水线。
     */
    public Map<String, Object> ingestWeComMedia(Long userId, String role, String wecomUserId,
                                                String kbId, String msgType, String mediaId, String hintFileName) {
        String fallbackName = (hintFileName != null && !hintFileName.isBlank())
                ? hintFileName
                : ("image".equalsIgnoreCase(msgType) ? "企微图片_" + LocalDate.now() + ".jpg" : "企微文件_" + LocalDate.now() + ".bin");
        WeComMessageSender.DownloadedMedia media = sender.downloadMedia(mediaId, fallbackName);
        return ingestFileBytes(userId, role, wecomUserId, kbId, media.fileName(), media.contentType(), media.bytes());
    }

    /**
     * 3b. 统一文件/图片自动入库流水线（真实企微回调与仿真联调台共用）：
     *     上传 file-service (MinIO + ClamAV) → 创建文档自动解析/OCR → 触发父子分段建索。
     */
    public Map<String, Object> ingestFileBytes(Long userId, String role, String wecomUserId,
                                               String kbId, String fileName, String contentType, byte[] bytes) {
        return ingestFileBytes(userId, role, wecomUserId, kbId, null, null, fileName, contentType, bytes);
    }

    public Map<String, Object> ingestFileBytes(Long userId, String role, String wecomUserId,
                                               String kbId, String folderId, String contentHash,
                                               String fileName, String contentType, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException("文件内容为空，无法入库");
        }
        String safeKbId = (kbId == null || kbId.isBlank()) ? "default" : kbId.trim();
        String safeFileName = (fileName == null || fileName.isBlank()) ? "企微转发文档.txt" : fileName.trim();
        Map<String, Object> kb = documentClient.runAsUser(userId, role, () -> documentClient.getKnowledgeBase(safeKbId));
        String kbName = String.valueOf(kb.getOrDefault("name", safeKbId));
        boolean reviewRequired = Boolean.TRUE.equals(kb.get("reviewRequired"));

        String fileId = documentClient.runAsUser(userId, role,
                () -> documentClient.uploadFileToFileService(bytes, safeFileName, contentType));

        Map<String, Object> docPayload = new LinkedHashMap<>();
        docPayload.put("title", safeFileName);
        docPayload.put("fileId", fileId);
        docPayload.put("knowledgeBaseId", safeKbId);
        if (folderId != null && !folderId.isBlank()) docPayload.put("folderId", folderId.trim());
        if (contentHash != null && !contentHash.isBlank()) docPayload.put("contentHash", contentHash.trim());
        docPayload.put("category", "企微转发入库");
        Map<String, Object> created = documentClient.runAsUser(userId, role, () -> documentClient.createDocument(docPayload));
        String docId = String.valueOf(created.get("id"));

        // 等待文档正文解析/OCR 完成（最多 10 秒），随后立即建立父子分段索引
        String parsedContent = waitForParsedContent(userId, role, docId, created);
        int segmentCount = 0;
        if (parsedContent != null && !parsedContent.isBlank()) {
            segmentCount = indexDocumentSafe(docId, parsedContent, safeKbId, safeFileName);
        }

        audit("WECOM_BOT_INGEST_MEDIA", userId, role, docId,
                Map.of("wecomUserId", wecomUserId, "knowledgeBaseId", safeKbId, "fileName", safeFileName,
                        "fileId", fileId, "parsedChars", parsedContent == null ? 0 : parsedContent.length()));

        boolean isImg = safeFileName.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpg|jpeg|bmp|gif|webp|tif|tiff)$");
        String parseNote = (parsedContent != null && !parsedContent.isBlank())
                ? ((isImg ? "已完成图片 OCR 识别" : "已提取正文") + "（共 " + parsedContent.length() + " 字，" + segmentCount + " 个分段）")
                : "文件已保存（异步解析/OCR 进行中或图片无文字）";
        String statusText = reviewRequired ? "已进入「待审核草稿」，审核通过后参与问答" : "已自动发布，可直接向机器人提问";

        String reply = "**✅ 企微转发" + (isImg ? "图片" : "文件") + "已自动入库**\n"
                + "> **文件名称**：《" + safeFileName + "》\n"
                + "> **目标知识库**：" + kbName + "（`" + safeKbId + "`）\n"
                + "> **解析与索引**：" + parseNote + "\n"
                + "> **入库状态**：" + statusText
                + (parsedContent != null && !parsedContent.isBlank() ? "\n\n**内容摘要预览：**\n" + previewSnippet(parsedContent, 200) : "");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ingested_media");
        out.put("documentId", docId);
        out.put("fileId", fileId);
        out.put("fileName", safeFileName);
        out.put("knowledgeBaseId", safeKbId);
        if (folderId != null && !folderId.isBlank()) out.put("folderId", folderId.trim());
        out.put("parsedChars", parsedContent == null ? 0 : parsedContent.length());
        out.put("segments", segmentCount);
        out.put("reply", reply);
        return out;
    }

    private StructuredDoc refineWithLlm(String explicitTitle, String rawContent) {
        try {
            String prompt = """
                    你是企业知识库整理助手。请把下面来自企业微信群聊的原始消息去噪（去掉“收到、好的、表情、寒暄”等口水话），提炼为一篇适合公司老板和员工查阅的简洁 Markdown 知识文档。
                    要求：
                    1. 严禁编造原文中不存在的数据、日期或结论；
                    2. 第一行严格输出：TITLE: <15字以内简明标题>
                    3. 从第二行开始输出结构化 Markdown 正文（可包含“核心结论 / 具体说明 / 注意事项或待办”）；
                    4. 不要使用 Markdown 代码围栏。

                    原始群聊内容：
                    """ + rawContent.substring(0, Math.min(rawContent.length(), 8000));
            String reply = chatService.callChatApiWithModelCode(prompt, "deepseek-chat");
            if (reply != null && !reply.isBlank()) {
                String cleaned = reply.replaceAll("^```(?:markdown|md)?\\s*", "").replaceAll("```\\s*$", "").trim();
                String title = explicitTitle;
                String body = cleaned;
                int nl = cleaned.indexOf('\n');
                String firstLine = nl > 0 ? cleaned.substring(0, nl).trim() : cleaned;
                if (firstLine.toUpperCase(Locale.ROOT).startsWith("TITLE:")) {
                    String parsedTitle = firstLine.substring(6).trim().replaceAll("^[#《【\\s]+|[》】\\s]+$", "");
                    if (title == null || title.isBlank()) title = parsedTitle;
                    body = nl > 0 ? cleaned.substring(nl + 1).trim() : cleaned;
                }
                if (title == null || title.isBlank()) {
                    title = deriveFallbackTitle(rawContent);
                }
                if (!body.isBlank()) {
                    return new StructuredDoc(truncate(title, 80), body, true);
                }
            }
        } catch (Exception e) {
            log.warn("[WeComIngest] AI 整理失败，自动降级为原文直存: {}", e.getMessage());
        }
        return buildLocalStructuredDoc(explicitTitle, rawContent);
    }

    private StructuredDoc buildLocalStructuredDoc(String explicitTitle, String rawContent) {
        String title = (explicitTitle != null && !explicitTitle.isBlank())
                ? explicitTitle.trim()
                : deriveFallbackTitle(rawContent);
        String body = "# " + title + "\n\n"
                + "> 来源：企业微信群聊沉淀（" + LocalDate.now() + "）\n\n"
                + rawContent.trim();
        return new StructuredDoc(truncate(title, 80), body, false);
    }

    private String deriveFallbackTitle(String raw) {
        String firstLine = raw.replace("\r\n", "\n").split("\n")[0].trim()
                .replaceAll("^#\\s*", "");
        if (firstLine.length() > 26) firstLine = firstLine.substring(0, 26);
        return firstLine.isBlank() ? ("企微群聊沉淀 " + LocalDate.now()) : firstLine;
    }

    private FaqPair parseFaqPair(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String text = raw.trim();
        // 1. "问题 | 答案" or "问题｜答案"
        int p1 = text.indexOf('|');
        int p2 = text.indexOf('｜');
        int sep = (p1 > 0 && p2 > 0) ? Math.min(p1, p2) : Math.max(p1, p2);
        if (sep > 0 && sep < text.length() - 1) {
            String q = text.substring(0, sep).trim();
            String a = text.substring(sep + 1).trim();
            if (!q.isEmpty() && !a.isEmpty()) return new FaqPair(truncate(q, 500), a);
        }
        // 2. "问：... 答：..." or "Q:... A:..."
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?s)^(?:问|问题|Q)\\s*[:：]\\s*(.+?)\\s+(?:答|答案|A)\\s*[:：]\\s*(.+)$", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(text);
        if (m.matches()) {
            String q = m.group(1).trim();
            String a = m.group(2).trim();
            if (!q.isEmpty() && !a.isEmpty()) return new FaqPair(truncate(q, 500), a);
        }
        // 3. Multi-line fallback: line 1 = question, rest = answer
        int nl = text.indexOf('\n');
        if (nl > 2 && nl < text.length() - 2) {
            String q = text.substring(0, nl).trim();
            String a = text.substring(nl + 1).trim();
            if (!q.isEmpty() && !a.isEmpty()) return new FaqPair(truncate(q, 500), a);
        }
        return null;
    }

    private String waitForParsedContent(Long userId, String role, String docId, Map<String, Object> created) {
        String content = created.get("content") == null ? "" : String.valueOf(created.get("content")).trim();
        if (!content.isEmpty()) return content;
        for (int i = 0; i < 10; i++) {
            try {
                Thread.sleep(900);
                Map<String, Object> detail = documentClient.runAsUser(userId, role, () -> documentClient.getDocument(docId));
                String c = detail.get("content") == null ? "" : String.valueOf(detail.get("content")).trim();
                String parseStatus = String.valueOf(detail.getOrDefault("parseStatus", ""));
                if (!c.isEmpty()) return c;
                if ("ready".equalsIgnoreCase(parseStatus) || "failed".equalsIgnoreCase(parseStatus)) break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) { }
        }
        return "";
    }

    private int indexDocumentSafe(String docId, String content, String kbId, String title) {
        if (docId == null || docId.isBlank() || content == null || content.isBlank()) return 0;
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("knowledgeBaseId", kbId);
            meta.put("title", title);
            knowledgeBase.addDocumentWithSegment(docId, content, meta, DocumentSegmenter.StrategyType.PARENT_CHILD);
            return knowledgeBase.getSegmentIds(docId).size();
        } catch (Exception e) {
            log.warn("[WeComIngest] 建索失败 docId={}: {}", docId, e.getMessage());
            return 0;
        }
    }

    private void audit(String action, Long userId, String role, String targetId, Map<String, Object> detail) {
        try {
            jdbc.update("""
                    INSERT INTO sys_audit_log (actor_user_id, actor_role, action, target_type, target_id, outcome, detail_json)
                    VALUES (?, ?, ?, 'wecom_ingest', ?, 'success', ?)
                    """, userId, role == null ? "user" : role, action, targetId, json.writeValueAsString(detail));
        } catch (Exception ignored) { }
    }

    private String previewSnippet(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private record StructuredDoc(String title, String content, boolean aiRefined) {}
    private record FaqPair(String question, String answer) {}
}
