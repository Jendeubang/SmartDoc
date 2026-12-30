package com.javaee.aiservice.wecom;

import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.service.KbChatService;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.utils.WeComCryptoUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WeCom intelligent bot callback processor:
 * - Verifies SHA-1 signature & decrypts AES-256-CBC callback payloads
 * - Deduplicates MsgId in Redis and responds asynchronously to avoid WeCom 5s timeout
 * - Resolves WeCom userid -> active local user (blocks offboarded/disabled users immediately)
 * - Routes intent (commands / feedback / chitchat / RAG) and executes KbChatService with real user permissions
 */
@Service
public class WeComBotService {
    private static final Logger log = LoggerFactory.getLogger(WeComBotService.class);
    private static final String MSG_DEDUPE_PREFIX = "wecom:bot:msgid:";
    static final String ALL_KB_SCOPE = "__ALL__";

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final WeComIntentRouter intentRouter;
    private final WeComMessageSender sender;
    private final KbChatService kbChat;
    private final DocumentServiceClient documentClient;
    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "wecom-bot-worker");
        t.setDaemon(true);
        return t;
    });

    @Autowired(required = false)
    private WeComFeedbackHook feedbackHook;

    @Autowired(required = false)
    private WeComKnowledgeIngestService ingestService;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ChatCaptureService chatCaptureService;

    public WeComBotService(JdbcTemplate jdbc,
                           StringRedisTemplate redis,
                           WeComIntentRouter intentRouter,
                           WeComMessageSender sender,
                           KbChatService kbChat,
                           DocumentServiceClient documentClient) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.intentRouter = intentRouter;
        this.sender = sender;
        this.kbChat = kbChat;
        this.documentClient = documentClient;
    }

    public String verifyCallbackUrl(String msgSignature, String timestamp, String nonce, String echoStr) {
        Map<String, Object> cfg = sender.loadWeComConfig();
        String token = str(cfg.get("callback_token"));
        String aesKey = str(cfg.get("encoding_aes_key"));
        String corpId = str(cfg.get("corp_id"));
        if (token.isEmpty() || aesKey.isEmpty()) {
            throw new BusinessException("企业微信回调 Token 或 EncodingAESKey 未配置");
        }
        if (!WeComCryptoUtil.verifySignature(msgSignature, token, timestamp, nonce, echoStr)) {
            throw new SecurityException("企业微信回调签名校验失败");
        }
        return WeComCryptoUtil.decrypt(aesKey, corpId, echoStr);
    }

    public String handleEncryptedCallback(String msgSignature, String timestamp, String nonce, String xmlBody) {
        Map<String, Object> cfg = sender.loadWeComConfig();
        String token = str(cfg.get("callback_token"));
        String aesKey = str(cfg.get("encoding_aes_key"));
        String corpId = str(cfg.get("corp_id"));
        String encrypt = WeComCryptoUtil.extractXmlTag(xmlBody, "Encrypt");
        if (encrypt == null || encrypt.isBlank()) {
            throw new BusinessException("回调报文缺少 Encrypt 字段");
        }
        if (!WeComCryptoUtil.verifySignature(msgSignature, token, timestamp, nonce, encrypt)) {
            throw new SecurityException("企业微信回调签名校验失败");
        }
        String decryptedXml = WeComCryptoUtil.decrypt(aesKey, corpId, encrypt);
        String msgType = str(WeComCryptoUtil.extractXmlTag(decryptedXml, "MsgType"));
        String msgId = str(WeComCryptoUtil.extractXmlTag(decryptedXml, "MsgId"));
        String fromUser = str(WeComCryptoUtil.extractXmlTag(decryptedXml, "FromUserName"));
        String content = str(WeComCryptoUtil.extractXmlTag(decryptedXml, "Content"));
        String mediaId = str(WeComCryptoUtil.extractXmlTag(decryptedXml, "MediaId"));
        String fileName = strOr(WeComCryptoUtil.extractXmlTag(decryptedXml, "FileName"),
                str(WeComCryptoUtil.extractXmlTag(decryptedXml, "Title")));
        String chatId = strOr(WeComCryptoUtil.extractXmlTag(decryptedXml, "ChatId"), "direct");

        if (fromUser.isEmpty()) {
            return "success";
        }
        if (!msgId.isEmpty() && isDuplicateMessage(msgId)) {
            return "success";
        }
        if ("text".equalsIgnoreCase(msgType)) {
            // Respond immediately (<5s WeCom requirement) and push answer asynchronously.
            executor.submit(() -> {
                try {
                    processMessage(fromUser, chatId, content, null, true);
                } catch (Exception e) {
                    log.error("[WeComBot] 异步处理文本消息失败: user={}, error={}", fromUser, e.getMessage());
                }
            });
            return "success";
        }
        if (("file".equalsIgnoreCase(msgType) || "image".equalsIgnoreCase(msgType)) && !mediaId.isEmpty()) {
            final String mType = msgType.toLowerCase();
            executor.submit(() -> {
                try {
                    processMediaMessage(fromUser, chatId, mType, mediaId, fileName, null, true);
                } catch (Exception e) {
                    log.error("[WeComBot] 异步处理媒体文件入库失败: user={}, mediaId={}, error={}", fromUser, mediaId, e.getMessage());
                }
            });
            return "success";
        }
        return "success";
    }

    /**
     * Core message handler shared by live WeCom webhook and admin simulation endpoint.
     */
    public Map<String, Object> processMessage(String wecomUserId, String chatId, String rawText,
                                              String kbIdOverride, boolean sendToWeCom) {
        return processMessageStreaming(wecomUserId, chatId, rawText, kbIdOverride, sendToWeCom, null);
    }

    /**
     * Streaming-capable message handler used by WeCom AI Bot WebSocket long-connection so users
     * see progressive answers in real time instead of waiting for full local LLM generation.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> processMessageStreaming(String wecomUserId, String chatId, String rawText,
                                                       String kbIdOverride, boolean sendToWeCom,
                                                       java.util.function.Consumer<String> onPartialText) {
        String safeChatId = (chatId == null || chatId.isBlank()) ? "direct" : chatId.trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("wecomUserId", wecomUserId);
        out.put("chatId", safeChatId);

        // Step 1: Identity & active-status guard (blocks offboarded employees immediately!)
        LocalEmployee emp = resolveLocalEmployee(wecomUserId);
        if (emp == null) {
            String reply = "您的企业微信账号（" + wecomUserId + "）尚未绑定知识库用户，请先扫码登录或联系管理员同步通讯录。";
            out.put("status", "unbound");
            out.put("reply", reply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), reply);
            return out;
        }
        if (!emp.active()) {
            String reply = "您的账号已停用或已离职，无权访问企业知识库。";
            auditBlockedAccess(emp.userId(), wecomUserId);
            out.put("status", "forbidden");
            out.put("httpStatus", 403);
            out.put("reply", reply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), reply);
            return out;
        }

        // Step 2: Zero-token intent classification
        WeComIntentRouter.IntentResult intent = intentRouter.classify(rawText);
        out.put("intent", intent.type().name());
        String activeKbId = resolveSessionKb(wecomUserId, safeChatId, kbIdOverride);

        if (intent.type() == WeComIntentRouter.IntentType.CHITCHAT) {
            out.put("status", "ok");
            out.put("reply", intent.instantReply());
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), intent.instantReply());
            return out;
        }
        if (intent.type() == WeComIntentRouter.IntentType.COMMAND) {
            String reply = handleCommand(emp, wecomUserId, safeChatId, intent);
            out.put("status", "ok");
            out.put("reply", reply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), reply);
            return out;
        }
        if (intent.type() == WeComIntentRouter.IntentType.INGEST_DOC) {
            return handleDocIngest(emp, wecomUserId, resolveIngestKb(activeKbId, safeChatId), intent, sendToWeCom, out);
        }
        if (intent.type() == WeComIntentRouter.IntentType.INGEST_FAQ) {
            return handleFaqIngest(emp, wecomUserId, resolveIngestKb(activeKbId, safeChatId), intent, sendToWeCom, out);
        }
        if (intent.type() == WeComIntentRouter.IntentType.FEEDBACK_NEGATIVE
                || intent.type() == WeComIntentRouter.IntentType.FEEDBACK_POSITIVE) {
            boolean positive = intent.type() == WeComIntentRouter.IntentType.FEEDBACK_POSITIVE;
            String reply = handleFeedback(emp.userId(), activeKbId, positive, intent.payload());
            out.put("status", "feedback_recorded");
            out.put("reply", reply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), reply);
            return out;
        }

        // Step 3: Execute RAG Q&A with exact employee permissions & hybrid sensitivity routing
        try {
            String convId = loadSessionConversation(wecomUserId, safeChatId);
            Map<String, Object> askBody = new LinkedHashMap<>();
            askBody.put("question", intent.payload());
            askBody.put("knowledgeBaseId", activeKbId);
            askBody.put("channel", "wecom");
            if (convId != null) askBody.put("conversationId", convId);

            Map<String, Object> answerPayload = documentClient.runAsUser(emp.userId(), emp.role(),
                    () -> kbChat.askWithStream(askBody, emp.userId(), onPartialText));

            String newConvId = str(answerPayload.get("conversationId"));
            if (!newConvId.isEmpty()) {
                saveSession(wecomUserId, safeChatId, newConvId, activeKbId);
            }
            String markdown = formatMarkdownReply(answerPayload);
            if (chatCaptureService != null && !"direct".equalsIgnoreCase(safeChatId)) {
                try {
                    chatCaptureService.recordBotReply(
                            safeChatId,
                            str(answerPayload.get("traceId")),
                            wecomUserId,
                            intent.payload(),
                            markdown,
                            str(answerPayload.get("provider")));
                } catch (Exception ignored) { }
            }
            out.put("status", "ok");
            out.put("knowledgeBaseId", activeKbId);
            out.put("traceId", answerPayload.get("traceId"));
            out.put("provider", answerPayload.get("provider"));
            out.put("sensitivityLevel", answerPayload.get("sensitivityLevel"));
            out.put("sources", answerPayload.get("sources"));
            out.put("reply", markdown);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), markdown);
            return out;
        } catch (Exception e) {
            String errReply = "知识库查询未能完成：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            out.put("status", "error");
            out.put("reply", errReply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), errReply);
            return out;
        }
    }

    /**
     * 处理企业微信真实回调转发的文件/图片（通过 media/get 拉取并自动入库建索）。
     */
    public Map<String, Object> processMediaMessage(String wecomUserId, String chatId, String msgType,
                                                   String mediaId, String fileName, String kbIdOverride,
                                                   boolean sendToWeCom) {
        String safeChatId = (chatId == null || chatId.isBlank()) ? "direct" : chatId.trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("wecomUserId", wecomUserId);
        out.put("chatId", safeChatId);
        out.put("intent", "INGEST_MEDIA");

        LocalEmployee emp = resolveLocalEmployee(wecomUserId);
        if (emp == null || !emp.active()) {
            String reply = emp == null
                    ? "您的企业微信账号（" + wecomUserId + "）尚未绑定知识库用户，无法转发文件入库。"
                    : "您的账号已停用或已离职，无权向企业知识库沉淀文件。";
            out.put("status", emp == null ? "unbound" : "forbidden");
            out.put("reply", reply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), reply);
            return out;
        }
        String activeKbId = resolveIngestKb(resolveSessionKb(wecomUserId, safeChatId, kbIdOverride), safeChatId);
        try {
            if (ingestService == null) throw new IllegalStateException("知识沉淀服务未初始化");
            Map<String, Object> res = ingestService.ingestWeComMedia(emp.userId(), emp.role(), wecomUserId, activeKbId, msgType, mediaId, fileName);
            out.putAll(res);
            if (sendToWeCom && res.get("reply") != null) {
                sender.sendMarkdown(List.of(wecomUserId), String.valueOf(res.get("reply")));
            }
            return out;
        } catch (Exception e) {
            String errReply = "企微文件自动入库失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            out.put("status", "error");
            out.put("reply", errReply);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), errReply);
            return out;
        }
    }

    /**
     * 仿真联调：模拟员工向企微机器人转发本地文件或图片并走完整上传、解析/OCR、建索链路。
     */
    public Map<String, Object> processUploadedFile(String wecomUserId, String chatId, String kbIdOverride,
                                                   String fileName, String contentType, byte[] bytes,
                                                   boolean sendToWeCom) {
        String safeChatId = (chatId == null || chatId.isBlank()) ? "direct" : chatId.trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("wecomUserId", wecomUserId);
        out.put("chatId", safeChatId);
        out.put("intent", "INGEST_MEDIA");

        LocalEmployee emp = resolveLocalEmployee(wecomUserId);
        if (emp == null || !emp.active()) {
            String reply = emp == null
                    ? "您的企业微信账号（" + wecomUserId + "）尚未绑定知识库用户，无法转发文件入库。"
                    : "您的账号已停用或已离职，无权向企业知识库沉淀文件。";
            out.put("status", emp == null ? "unbound" : "forbidden");
            out.put("httpStatus", emp == null ? 404 : 403);
            out.put("reply", reply);
            return out;
        }
        String activeKbId = resolveSessionKb(wecomUserId, safeChatId, kbIdOverride);
        try {
            if (!"direct".equalsIgnoreCase(safeChatId) && chatCaptureService != null) {
                String mediaType = fileName != null && fileName.toLowerCase(java.util.Locale.ROOT)
                        .matches(".*\\.(png|jpg|jpeg|bmp|gif|webp|tif|tiff)$") ? "image" : "file";
                Map<String, Object> res = chatCaptureService.saveGroupAttachment(
                        emp.userId(), emp.role(), wecomUserId, safeChatId, null,
                        mediaType, fileName, contentType, bytes, kbIdOverride);
                out.putAll(res);
                if (sendToWeCom && res.get("reply") != null) {
                    sender.sendMarkdown(List.of(wecomUserId), String.valueOf(res.get("reply")));
                }
                return out;
            }
            if (ingestService == null) throw new IllegalStateException("知识沉淀服务未初始化");
            String ingestKbId = resolveIngestKb(activeKbId, safeChatId);
            Map<String, Object> res = ingestService.ingestFileBytes(emp.userId(), emp.role(), wecomUserId, ingestKbId, fileName, contentType, bytes);
            out.putAll(res);
            if (sendToWeCom && res.get("reply") != null) {
                sender.sendMarkdown(List.of(wecomUserId), String.valueOf(res.get("reply")));
            }
            return out;
        } catch (Exception e) {
            String errReply = "文件入库失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            out.put("status", "error");
            out.put("reply", errReply);
            return out;
        }
    }

    private Map<String, Object> handleDocIngest(LocalEmployee emp, String wecomUserId, String activeKbId,
                                                WeComIntentRouter.IntentResult intent, boolean sendToWeCom,
                                                Map<String, Object> out) {
        try {
            if (ingestService == null) throw new IllegalStateException("知识沉淀服务未初始化");
            Map<String, Object> res = ingestService.ingestChatText(emp.userId(), emp.role(), wecomUserId, activeKbId, intent.argument(), intent.payload());
            out.putAll(res);
            if (sendToWeCom && res.get("reply") != null) {
                sender.sendMarkdown(List.of(wecomUserId), String.valueOf(res.get("reply")));
            }
            return out;
        } catch (Exception e) {
            String err = "群聊文档沉淀失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            out.put("status", "error");
            out.put("reply", err);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), err);
            return out;
        }
    }

    private Map<String, Object> handleFaqIngest(LocalEmployee emp, String wecomUserId, String activeKbId,
                                                WeComIntentRouter.IntentResult intent, boolean sendToWeCom,
                                                Map<String, Object> out) {
        try {
            if (ingestService == null) throw new IllegalStateException("知识沉淀服务未初始化");
            Map<String, Object> res = ingestService.ingestFaq(emp.userId(), emp.role(), wecomUserId, activeKbId, intent.payload());
            out.putAll(res);
            if (sendToWeCom && res.get("reply") != null) {
                sender.sendMarkdown(List.of(wecomUserId), String.valueOf(res.get("reply")));
            }
            return out;
        } catch (Exception e) {
            String err = "FAQ 沉淀失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            out.put("status", "error");
            out.put("reply", err);
            if (sendToWeCom) sender.sendMarkdown(List.of(wecomUserId), err);
            return out;
        }
    }

    private String handleCommand(LocalEmployee emp, String wecomUserId, String chatId, WeComIntentRouter.IntentResult intent) {
        if ("list_kbs".equals(intent.payload()) || "list_spaces".equals(intent.payload())) {
            return formatEmployeeKnowledgeBases(emp);
        }
        if ("clear".equals(intent.payload())) {
            try {
                jdbc.update("UPDATE wecom_bot_session SET conversation_id=NULL, updated_at=NOW() WHERE wecom_user_id=? AND chat_id=?",
                        wecomUserId, chatId);
            } catch (Exception ignored) { }
            return intent.instantReply();
        }
        if ("switch_kb".equals(intent.payload())) {
            String targetKb = intent.argument();
            if (targetKb == null || targetKb.isBlank()) {
                return "请指定知识库范围，例如：`/kb all`（联合全部有权限知识库）或 `/kb <知识库ID>`";
            }
            String trimmedTarget = targetKb.trim();
            if ("all".equalsIgnoreCase(trimmedTarget) || "全部".equals(trimmedTarget) || ALL_KB_SCOPE.equals(trimmedTarget)) {
                saveSession(wecomUserId, chatId, null, ALL_KB_SCOPE);
                return "已切换为：**联合检索您有权限的全部知识库**（严格按您的企业微信部门与成员权限过滤）。";
            }
            try {
                Map<String, Object> kb = documentClient.runAsUser(emp.userId(), emp.role(),
                        () -> documentClient.getKnowledgeBase(trimmedTarget));
                saveSession(wecomUserId, chatId, null, trimmedTarget);
                return "已切换当前问答知识库为：**" + kb.getOrDefault("name", trimmedTarget) + "**（`" + trimmedTarget + "`）";
            } catch (Exception e) {
                return "无法切换到知识库 `" + trimmedTarget + "`：无权访问或知识库不存在。";
            }
        }
        return intent.instantReply();
    }

    private String formatEmployeeKnowledgeBases(LocalEmployee emp) {
        try {
            boolean isAdmin = "ADMIN".equalsIgnoreCase(emp.role());
            String deptId = null;
            List<String> deptRows = jdbc.query("SELECT dept_id FROM `user` WHERE id=? AND status=1",
                    (rs, n) -> rs.getString("dept_id"), emp.userId());
            if (!deptRows.isEmpty()) deptId = deptRows.get(0);

            List<Map<String, Object>> kbs = isAdmin
                    ? jdbc.queryForList("""
                            SELECT id, name, visibility, sensitivity_level,
                                   (SELECT COUNT(*) FROM document d WHERE d.knowledge_base_id=knowledge_base.id AND d.status='active') AS doc_count
                            FROM knowledge_base WHERE deleted = 0
                            ORDER BY CASE WHEN id='default' THEN 0 ELSE 1 END, updated_at DESC
                            """)
                    : jdbc.queryForList("""
                            SELECT DISTINCT k.id, k.name, k.visibility, k.sensitivity_level, k.updated_at,
                                   (SELECT COUNT(*) FROM document d WHERE d.knowledge_base_id=k.id AND d.status='active') AS doc_count
                            FROM knowledge_base k
                            LEFT JOIN kb_permission kp ON kp.knowledge_base_id = k.id
                            WHERE k.deleted = 0
                              AND (k.owner_user_id = ?
                                   OR k.visibility = 'ORGANIZATION'
                                   OR (kp.subject_type = 'USER' AND kp.subject_id = ?)
                                   OR (? IS NOT NULL AND kp.subject_type = 'DEPT' AND kp.subject_id = ?))
                            ORDER BY CASE WHEN k.id='default' THEN 0 ELSE 1 END, k.updated_at DESC
                            """, emp.userId(), String.valueOf(emp.userId()), deptId, deptId);
            if (kbs.isEmpty()) {
                return "您当前暂无可访问的知识库，请联系管理员同步企业微信通讯录并配置部门权限。";
            }
            StringBuilder sb = new StringBuilder("**您有权访问的企业知识库：**");
            for (Map<String, Object> kb : kbs) {
                sb.append("\n- **").append(kb.get("name")).append("**（`").append(kb.get("id"))
                        .append("`，文档 ").append(kb.get("doc_count")).append(" 篇）");
            }
            sb.append("\n\n<font color=\"comment\">默认联合检索以上全部有权限知识库；发送 `/kb all` 恢复联合检索，发送 `/kb <知识库ID>` 锁定单库；发送 `/沉淀`、`/faq` 或转发文件即可入库。</font>");
            return sb.toString();
        } catch (Exception e) {
            return "查询知识库列表失败：" + e.getMessage();
        }
    }

    private String handleFeedback(Long localUserId, String kbId, boolean positive, String detail) {
        if (feedbackHook != null) {
            return feedbackHook.recordFromWeCom(localUserId, kbId, positive, detail);
        }
        return positive ? "感谢您的正向反馈！" : "已收到您的纠偏反馈，感谢协助完善企业知识库！";
    }

    private String formatMarkdownReply(Map<String, Object> payload) {
        String answer = String.valueOf(payload.getOrDefault("answer", "")).trim();
        // 企微端不展示参考资料列表，同时清理悬空的行内 [1] 编号，让回答更自然直观
        return answer.replaceAll("[ \\t]*\\[\\d+\\]", "").trim();
    }

    private LocalEmployee resolveLocalEmployee(String wecomUserId) {
        if (wecomUserId == null || wecomUserId.isBlank()) return null;
        try {
            List<LocalEmployee> rows = jdbc.query(
                    "SELECT id, role, status FROM `user` WHERE wecom_user_id=? LIMIT 1",
                    (rs, n) -> new LocalEmployee(rs.getLong("id"), rs.getString("role"), rs.getInt("status") == 1),
                    wecomUserId.trim());
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveSessionKb(String wecomUserId, String chatId, String override) {
        if (override != null && !override.isBlank()) return override.trim();
        try {
            List<String> rows = jdbc.query(
                    "SELECT knowledge_base_id FROM wecom_bot_session WHERE wecom_user_id=? AND chat_id=?",
                    (rs, n) -> rs.getString("knowledge_base_id"), wecomUserId, chatId);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) return rows.get(0);
        } catch (Exception ignored) { }
        return ALL_KB_SCOPE;
    }

    private String resolveIngestKb(String activeKbId, String chatId) {
        if (activeKbId != null && !activeKbId.isBlank()
                && !ALL_KB_SCOPE.equals(activeKbId) && !"default".equals(activeKbId)) {
            return activeKbId.trim();
        }
        if (chatId != null && !chatId.isBlank() && !"direct".equalsIgnoreCase(chatId)) {
            try {
                List<String> rows = jdbc.query(
                        "SELECT target_kb_id FROM chat_capture_policy WHERE chat_id=? LIMIT 1",
                        (rs, n) -> rs.getString("target_kb_id"), chatId.trim());
                if (!rows.isEmpty()) {
                    String mapped = str(rows.get(0));
                    if (!mapped.isEmpty() && !"default".equals(mapped) && !ALL_KB_SCOPE.equals(mapped)) {
                        return mapped;
                    }
                }
            } catch (Exception ignored) { }
        }
        Map<String, Object> cfg = sender.loadWeComConfig();
        String configured = str(cfg == null ? null : cfg.get("default_kb_id"));
        if (!configured.isEmpty() && !"default".equals(configured) && !ALL_KB_SCOPE.equals(configured)) {
            return configured;
        }
        try {
            List<String> fallback = jdbc.query(
                    "SELECT id FROM knowledge_base WHERE deleted = 0 ORDER BY CASE WHEN visibility='ORGANIZATION' THEN 0 ELSE 1 END, updated_at DESC LIMIT 1",
                    (rs, n) -> rs.getString("id"));
            if (!fallback.isEmpty() && fallback.get(0) != null && !fallback.get(0).isBlank()) {
                return fallback.get(0);
            }
        } catch (Exception ignored) { }
        return "default";
    }

    private String loadSessionConversation(String wecomUserId, String chatId) {
        try {
            List<String> rows = jdbc.query(
                    "SELECT conversation_id FROM wecom_bot_session WHERE wecom_user_id=? AND chat_id=?",
                    (rs, n) -> rs.getString("conversation_id"), wecomUserId, chatId);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) return rows.get(0);
        } catch (Exception ignored) { }
        return null;
    }

    private void saveSession(String wecomUserId, String chatId, String conversationId, String kbId) {
        try {
            jdbc.update("""
                    INSERT INTO wecom_bot_session (wecom_user_id, chat_id, conversation_id, knowledge_base_id)
                    VALUES (?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE conversation_id=VALUES(conversation_id),
                      knowledge_base_id=VALUES(knowledge_base_id), updated_at=NOW()
                    """, wecomUserId, chatId, conversationId, kbId);
        } catch (Exception ignored) { }
    }

    private boolean isDuplicateMessage(String msgId) {
        if (redis == null) return false;
        try {
            Boolean first = redis.opsForValue().setIfAbsent(MSG_DEDUPE_PREFIX + msgId, "1", Duration.ofMinutes(10));
            return !Boolean.TRUE.equals(first);
        } catch (Exception e) {
            return false;
        }
    }

    private void auditBlockedAccess(Long userId, String wecomUserId) {
        try {
            jdbc.update("""
                    INSERT INTO sys_audit_log (actor_user_id, actor_role, action, target_type, target_id, outcome, detail_json)
                    VALUES (?, 'user', 'WECOM_BOT_OFFBOARDED_BLOCK', 'wecom_bot', ?, 'blocked', '{"reason":"user_disabled_or_offboarded"}')
                    """, userId, wecomUserId);
        } catch (Exception ignored) { }
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }

    private record LocalEmployee(Long userId, String role, boolean active) {}

    public interface WeComFeedbackHook {
        String recordFromWeCom(Long userId, String knowledgeBaseId, boolean positive, String comment);
    }
}
