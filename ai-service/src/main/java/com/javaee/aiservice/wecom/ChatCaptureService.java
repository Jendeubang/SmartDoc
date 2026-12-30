package com.javaee.aiservice.wecom;

import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.rag.DocumentSegmenter;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.aiservice.service.HybridRoutingService;
import com.javaee.aiservice.service.KbChatService;
import com.javaee.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企微群聊自动沉淀与日/周/月分层幂等归档服务（对标 InfoHub 群聊沉淀）：
 * 1) 自动发现并记录企微智能机器人长连接收到的群聊消息（同时支持手工批量导入群聊记录）；
 * 2) 标为 SENSITIVE / RESTRICTED 的群严格走本地 Ollama qwen2.5:3b 生成纪要，绝不出域；
 * 3) 按「群 + 周期（日报/周报/月报）」维护唯一幂等文档，同日/同周/同月增量覆盖更新、零碎片、自动建索。
 */
@Service
public class ChatCaptureService {
    private static final Logger log = LoggerFactory.getLogger(ChatCaptureService.class);
    private static final ZoneId CN_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter HM_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final Pattern CHAT_LINE = Pattern.compile("^([^:：\\n]{1,24})(?:\\s+(\\d{1,2}:\\d{2}(?::\\d{2})?))?[:：]\\s*(.+)$");
    private static final Pattern BRACKET_EMOJI = Pattern.compile("\\[[^\\]]{1,12}\\]");
    private static final Pattern INLINE_CITATION = Pattern.compile("\\s*\\[\\d+\\]");
    private static final Pattern SELF_SUMMARY_QUERY = Pattern.compile(
            ".*(总结|汇总|回顾).*(聊过|群聊|今天|今日|本周|本月|日报|周报|月报).*|.*(群里|今天|今日).*(聊了什么|讨论了什么|说了什么).*");
    private static final List<String> BOT_INEFFECTIVE_PHRASES = List.of(
            "暂未查到", "未查到", "没有查到", "资料中暂未", "知识库中暂未",
            "未在公司资料中", "未找到相关", "暂无相关", "无法回答", "不能回答",
            "查询未能完成", "问答失败", "处理消息时出现异常", "暂不可用",
            "无权访问", "尚未绑定", "已停用或已离职", "请重试", "请指定知识库",
            "我是您的企业智能助手"
    );
    private static final Set<String> NOISE_EXACT = Set.of(
            "收到", "好的", "好滴", "好嘞", "好哒", "好", "行", "行吧", "嗯", "嗯嗯", "哦", "哦哦", "噢",
            "明白", "明白了", "知道了", "了解", "了解了", "ok", "okay", "yes", "no", "yeah", "yep",
            "1", "+1", "顶", "赞", "点赞", "棒", "太棒了", "厉害", "牛", "牛逼", "666", "66",
            "谢谢", "谢谢你", "感谢", "多谢", "辛苦了", "辛苦", "不客气", "不用谢", "客气", "收到谢谢", "好的谢谢",
            "哈哈", "哈哈哈", "哈哈哈哈", "呵呵", "嘿嘿", "嘻嘻", "笑死", "绝了",
            "你好", "您好", "嗨", "哈喽", "在吗", "在么", "在不在", "早", "早安", "早上好", "上午好", "中午好", "下午好", "晚上好", "晚安",
            "拜拜", "再见", "88", "886", "回见", "撤了", "下班", "打卡", "签到",
            "可以", "没问题", "妥了", "已阅", "已看", "安排", "支持", "同意", "附议", "赞同", "同上",
            "测试", "test", "ping", "hi", "hello", "hey"
    );

    private final JdbcTemplate jdbc;
    private final DocumentServiceClient documentClient;
    private final KnowledgeBase knowledgeBase;
    private final HybridRoutingService routingService;
    private final KbChatService kbChatService;
    private final ChatService cloudChat;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private WeComKnowledgeIngestService ingestService;

    private final ConcurrentHashMap<String, Long> lastAutoRefreshMs = new ConcurrentHashMap<>();
    private final ExecutorService archiveExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "chat-capture-archive");
        t.setDaemon(true);
        return t;
    });

    public ChatCaptureService(JdbcTemplate jdbc,
                              DocumentServiceClient documentClient,
                              KnowledgeBase knowledgeBase,
                              HybridRoutingService routingService,
                              KbChatService kbChatService,
                              ChatService cloudChat) {
        this.jdbc = jdbc;
        this.documentClient = documentClient;
        this.knowledgeBase = knowledgeBase;
        this.routingService = routingService;
        this.kbChatService = kbChatService;
        this.cloudChat = cloudChat;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initSchema() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS chat_capture_policy (
                      chat_id VARCHAR(128) NOT NULL PRIMARY KEY,
                      group_name VARCHAR(200) NOT NULL,
                      target_kb_id VARCHAR(64) NOT NULL DEFAULT 'default',
                      sensitivity_level VARCHAR(24) NOT NULL DEFAULT 'INTERNAL',
                      capture_mode VARCHAR(32) NOT NULL DEFAULT 'AUTO_SUMMARY',
                      archive_daily TINYINT(1) NOT NULL DEFAULT 1,
                      archive_weekly TINYINT(1) NOT NULL DEFAULT 1,
                      archive_monthly TINYINT(1) NOT NULL DEFAULT 1,
                      enabled TINYINT(1) NOT NULL DEFAULT 1,
                      last_message_at DATETIME NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS chat_capture_message (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      chat_id VARCHAR(128) NOT NULL,
                      msg_id VARCHAR(128) NULL,
                      sender_wecom_id VARCHAR(128) NULL,
                      sender_name VARCHAR(128) NULL,
                      msg_type VARCHAR(24) NOT NULL DEFAULT 'text',
                      content MEDIUMTEXT NOT NULL,
                      source_channel VARCHAR(32) NOT NULL DEFAULT 'wecom_aibot',
                      review_status VARCHAR(24) NOT NULL DEFAULT 'AUTO_CAPTURED',
                      document_id VARCHAR(64) NULL,
                      msg_time DATETIME NOT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_capture_msgid (msg_id),
                      INDEX idx_capture_chat_time (chat_id, msg_time),
                      INDEX idx_capture_status (review_status, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS chat_capture_archive (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      chat_id VARCHAR(128) NOT NULL,
                      period_type VARCHAR(16) NOT NULL,
                      period_key VARCHAR(32) NOT NULL,
                      period_label VARCHAR(64) NOT NULL,
                      target_kb_id VARCHAR(64) NOT NULL DEFAULT 'default',
                      document_id VARCHAR(64) NULL,
                      title VARCHAR(255) NOT NULL,
                      summary_markdown MEDIUMTEXT NULL,
                      message_count INT NOT NULL DEFAULT 0,
                      parse_status VARCHAR(24) NOT NULL DEFAULT 'PARSED',
                      ai_provider VARCHAR(32) NULL,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_capture_archive (chat_id, period_type, period_key),
                      INDEX idx_archive_chat (chat_id, updated_at),
                      INDEX idx_archive_type (period_type, updated_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS chat_capture_attachment (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      chat_id VARCHAR(128) NOT NULL,
                      msg_id VARCHAR(128) NULL,
                      sender_wecom_id VARCHAR(128) NULL,
                      sender_name VARCHAR(128) NULL,
                      media_type VARCHAR(16) NOT NULL,
                      file_name VARCHAR(255) NOT NULL,
                      content_hash VARCHAR(64) NOT NULL,
                      file_size BIGINT NOT NULL DEFAULT 0,
                      img_width INT NULL,
                      img_height INT NULL,
                      target_kb_id VARCHAR(64) NOT NULL DEFAULT 'default',
                      folder_id VARCHAR(64) NULL,
                      folder_name VARCHAR(64) NULL,
                      document_id VARCHAR(64) NULL,
                      status VARCHAR(24) NOT NULL,
                      ocr_chars INT NOT NULL DEFAULT 0,
                      remark VARCHAR(500) NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      INDEX idx_cca_chat_time (chat_id, created_at),
                      INDEX idx_cca_hash (chat_id, content_hash)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            log.info("[ChatCapture] 群聊沉淀与日/周/月幂等归档数据表已就绪");
            migrateLegacyGroupPoliciesToDedicatedKbs();
            backfillExistingWeComGroups();
            archiveExecutor.submit(this::scheduledArchiveSweep);
        } catch (Exception e) {
            log.warn("[ChatCapture] 初始化群聊沉淀表跳过: {}", e.getMessage());
        }
    }

    /**
     * 第一阶段规则清洗：过滤纯水聊、寒暄、表情包与无信息量口水话（保留含文件、链接或实质业务信息的发言）。
     */
    static boolean isNoiseChatter(String raw) {
        if (raw == null) return true;
        String t = raw.trim();
        if (t.isEmpty()) return true;
        // 转发文件/图片/含链接的一律视为关键信息，不过滤
        if (t.startsWith("[转发文件]") || t.startsWith("[转发图片]") || t.contains("http://") || t.contains("https://")) {
            return false;
        }
        // 去掉企微 [微笑] [握手] [动画表情] 等表情标签以及标点空白
        String noEmojiTag = BRACKET_EMOJI.matcher(t).replaceAll("").trim();
        if (noEmojiTag.isEmpty()) return true;
        String normalized = noEmojiTag
                .replaceAll("[\\s\\p{Punct}，。！？、：；“”‘’（）【】《》~～·…—]+", "")
                .toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) return true;
        if (NOISE_EXACT.contains(normalized)) return true;
        // 连续重复单字（如 "哈哈哈哈哈" / "嗯嗯嗯" / "66666" / "收到收到"）
        if (normalized.matches("^(哈|嗯|哦|呵|嘿|啊|噢|6|1|\\.)+$")) return true;
        if (normalized.matches("^(收到|好的|明白|谢谢|辛苦|ok)+$")) return true;
        // 少于 4 个有效汉字/字母数字且不含数字指标的极短水聊直接过滤
        boolean hasDigit = normalized.chars().anyMatch(Character::isDigit);
        return normalized.length() < 4 && !hasDigit;
    }

    /**
     * 判断 @机器人 回复是否属于「有效解决问题的答复」，用于决定是否沉淀到群知识库。
     * 过滤：寒暄/问候、指令、无命中/拒答、报错/无权限、不确定反问、以及“总结群聊”类防递归自引用问题。
     */
    static boolean isEffectiveBotAnswer(String question, String answer, String provider) {
        if (answer == null || answer.isBlank()) return false;
        if ("assistant-greeting".equalsIgnoreCase(provider)) return false;

        String cleanedAnswer = INLINE_CITATION.matcher(answer).replaceAll("").trim();
        if (cleanedAnswer.length() < 20) return false;

        String cleanedQ = WeComIntentRouter.stripMention(question == null ? "" : question).trim();
        if (cleanedQ.isEmpty() || cleanedQ.startsWith("/")) return false;
        if (isNoiseChatter(cleanedQ)) return false;
        if (SELF_SUMMARY_QUERY.matcher(cleanedQ).matches()) return false;

        for (String phrase : BOT_INEFFECTIVE_PHRASES) {
            if (cleanedAnswer.contains(phrase)) {
                return false;
            }
        }
        if (cleanedAnswer.contains("不太确定") || cleanedAnswer.contains("具体指哪部分") || cleanedAnswer.contains("请补充说明")) {
            if (cleanedAnswer.length() < 120 || cleanedAnswer.startsWith("您问的")) {
                return false;
            }
        }
        return true;
    }

    private static String formatBotReplyContent(String askerName, String question, String replyText) {
        String cleanedReply = INLINE_CITATION.matcher(replyText).replaceAll("").trim();
        if (cleanedReply.length() > 1200) {
            cleanedReply = cleanedReply.substring(0, 1200) + "…";
        }
        String shortQ = WeComIntentRouter.stripMention(question == null ? "" : question)
                .replaceAll("\\s+", " ").trim();
        if (shortQ.length() > 60) {
            shortQ = shortQ.substring(0, 60) + "…";
        }
        String who = (askerName == null || askerName.isBlank()) ? "群成员" : askerName.trim();
        return "【回复" + who + "关于「" + shortQ + "」的解答】\n" + cleanedReply;
    }

    private static LocalDate toLocalDate(Object tsObj) {
        if (tsObj instanceof Timestamp ts) return ts.toLocalDateTime().toLocalDate();
        if (tsObj instanceof LocalDateTime ldt) return ldt.toLocalDate();
        if (tsObj instanceof java.util.Date d) return d.toInstant().atZone(CN_ZONE).toLocalDate();
        return null;
    }

    /**
     * 自动同步 wecom_bot_session 中已发生过对话的企微群（兼容群聊沉淀模块上线前的历史群会话与有效机器人解答）。
     */
    private void backfillExistingWeComGroups() {
        try {
            List<Map<String, Object>> sessions = jdbc.queryForList("""
                    SELECT s.chat_id, s.wecom_user_id, s.conversation_id, s.knowledge_base_id, s.updated_at
                    FROM wecom_bot_session s
                    WHERE s.chat_id IS NOT NULL AND s.chat_id <> '' AND s.chat_id <> 'direct'
                    """);
            for (Map<String, Object> s : sessions) {
                String cid = str(s.get("chat_id"));
                if (cid.isEmpty()) continue;
                Map<String, Object> policy = ensurePolicyForGroup(cid, null);
                jdbc.update("""
                        UPDATE chat_capture_policy
                        SET last_message_at = COALESCE(last_message_at, ?)
                        WHERE chat_id = ?
                        """, s.get("updated_at"), cid);
                String convId = str(s.get("conversation_id"));
                String senderId = str(s.get("wecom_user_id"));
                if (!convId.isEmpty()) {
                    List<Map<String, Object>> convMsgs = jdbc.queryForList("""
                            SELECT id, role, content, created_at FROM kb_chat_message
                            WHERE conversation_id = ? AND role IN ('user', 'assistant')
                            ORDER BY id ASC LIMIT 100
                            """, convId);
                    String senderName = resolveSenderDisplayName(senderId);
                    String lastUserQuestion = "";
                    Set<LocalDate> datesNeedingRefresh = new LinkedHashSet<>();
                    for (Map<String, Object> m : convMsgs) {
                        String role = str(m.get("role"));
                        String content = str(m.get("content"));
                        if ("user".equalsIgnoreCase(role)) {
                            lastUserQuestion = content;
                            if (content.length() < 2) continue;
                            String status = isNoiseChatter(content) ? "NOISE_FILTERED" : "AUTO_CAPTURED";
                            String msgId = "backfill-kbmsg-" + m.get("id");
                            String id = "cm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                            jdbc.update("""
                                    INSERT IGNORE INTO chat_capture_message
                                      (id, chat_id, msg_id, sender_wecom_id, sender_name, msg_type, content, source_channel, review_status, msg_time)
                                    VALUES (?, ?, ?, ?, ?, 'text', ?, 'wecom_aibot', ?, ?)
                                    """, id, cid, msgId, senderId, senderName, content, status, m.get("created_at"));
                        } else if ("assistant".equalsIgnoreCase(role)) {
                            if (!isEffectiveBotAnswer(lastUserQuestion, content, null)) continue;
                            String formatted = formatBotReplyContent(senderName, lastUserQuestion, content);
                            String msgId = "backfill-kbmsg-" + m.get("id");
                            String id = "cm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                            int inserted = jdbc.update("""
                                    INSERT IGNORE INTO chat_capture_message
                                      (id, chat_id, msg_id, sender_wecom_id, sender_name, msg_type, content, source_channel, review_status, msg_time)
                                    VALUES (?, ?, ?, 'smartdoc_bot', '智能助手（解答）', 'bot_reply', ?, 'wecom_aibot', 'AUTO_CAPTURED', ?)
                                    """, id, cid, msgId, formatted, m.get("created_at"));
                            if (inserted > 0) {
                                LocalDate d = toLocalDate(m.get("created_at"));
                                if (d != null) datesNeedingRefresh.add(d);
                            }
                        }
                    }
                    if (!datesNeedingRefresh.isEmpty() && asBool(policy.get("enabled"))) {
                        final Map<String, Object> policySnap = new LinkedHashMap<>(policy);
                        final List<LocalDate> refreshDates = new ArrayList<>(datesNeedingRefresh);
                        archiveExecutor.submit(() -> {
                            Long adminId = resolvePrimaryAdminId();
                            Set<String> refreshedKeys = new HashSet<>();
                            for (LocalDate d : refreshDates) {
                                List<String> types = new ArrayList<>();
                                if (asBool(policySnap.get("archive_daily"))) types.add("DAILY");
                                if (asBool(policySnap.get("archive_weekly"))) types.add("WEEKLY");
                                if (asBool(policySnap.get("archive_monthly"))) types.add("MONTHLY");
                                for (String pType : types) {
                                    PeriodWindow w = resolveWindow(pType, d);
                                    if (!refreshedKeys.add(pType + ":" + w.key())) continue;
                                    try {
                                        buildOrUpdateArchive(cid, policySnap, pType, d, adminId);
                                    } catch (Exception e) {
                                        log.warn("[ChatCapture] 回填机器人解答后刷新归档失败 chatId={}, period={}: {}",
                                                cid, w.key(), e.getMessage());
                                    }
                                }
                            }
                        });
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[ChatCapture] 回填历史企微群会话跳过: {}", e.getMessage());
        }
    }

    /**
     * 实时沉淀企微群内 @机器人 的有效解答：绕过入站消息的 5 秒防抖，确保问答成对进入归档与知识库检索。
     */
    public boolean recordBotReply(String chatId, String traceOrMsgId, String askerWeComId,
                                  String question, String replyText, String provider) {
        if (chatId == null || chatId.isBlank() || "direct".equalsIgnoreCase(chatId.trim())) {
            return false;
        }
        if (!isEffectiveBotAnswer(question, replyText, provider)) {
            log.debug("[ChatCapture] 跳过非有效机器人回复 chatId={}, provider={}", chatId, provider);
            return false;
        }
        String cleanChatId = chatId.trim();
        try {
            Map<String, Object> policy = ensurePolicyForGroup(cleanChatId, null);
            boolean enabled = asBool(policy.get("enabled"));
            String askerName = resolveSenderDisplayName(askerWeComId);
            String formatted = formatBotReplyContent(askerName, question, replyText);
            String dedupeKey = (traceOrMsgId == null || traceOrMsgId.isBlank())
                    ? null
                    : "bot-reply-" + traceOrMsgId.trim();
            String id = "cm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            LocalDateTime now = LocalDateTime.now(CN_ZONE);

            jdbc.update("""
                    INSERT IGNORE INTO chat_capture_message
                      (id, chat_id, msg_id, sender_wecom_id, sender_name, msg_type, content, source_channel, review_status, msg_time)
                    VALUES (?, ?, ?, 'smartdoc_bot', '智能助手（解答）', 'bot_reply', ?, 'wecom_aibot', 'AUTO_CAPTURED', ?)
                    """, id, cleanChatId, dedupeKey, formatted, Timestamp.valueOf(now));
            jdbc.update("UPDATE chat_capture_policy SET last_message_at=?, updated_at=NOW() WHERE chat_id=?",
                    Timestamp.valueOf(now), cleanChatId);

            if (enabled) {
                lastAutoRefreshMs.put(cleanChatId, System.currentTimeMillis());
                archiveExecutor.submit(() -> {
                    try {
                        refreshArchivesForGroup(cleanChatId, null, resolvePrimaryAdminId());
                    } catch (Exception e) {
                        log.warn("[ChatCapture] 机器人解答后自动刷新群归档失败 chatId={}: {}", cleanChatId, e.getMessage());
                    }
                });
            }
            return true;
        } catch (Exception e) {
            log.warn("[ChatCapture] 记录机器人有效解答异常: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 企微智能机器人长连接实时采集钩子：
     * 收到任何群聊（或单聊）有效消息时自动登记群策略、记录消息，并在开启「免审核自动沉淀」时异步增量更新日/周/月归档。
     */
    public void recordIncomingWeComMessage(String chatId, String msgId, String senderWeComId,
                                           String msgType, String content) {
        recordIncomingWeComMessage(chatId, msgId, senderWeComId, msgType, content, null);
    }

    public void recordIncomingWeComMessage(String chatId, String msgId, String senderWeComId,
                                           String msgType, String content, String preferredGroupName) {
        if (chatId == null || chatId.isBlank() || content == null || content.isBlank()) return;
        String cleanChatId = chatId.trim();
        String cleanedContent = WeComIntentRouter.stripMention(content);
        if (cleanedContent.length() < 2) return;
        // 跳过纯控制指令（/help, /kbs, /clear）避免污染归档
        String lower = cleanedContent.toLowerCase(Locale.ROOT);
        if ("/help".equals(lower) || "/kbs".equals(lower) || "/clear".equals(lower) || lower.startsWith("/kb ")) {
            return;
        }
        try {
            Map<String, Object> policy = ensurePolicyForGroup(cleanChatId, preferredGroupName);
            if (preferredGroupName != null && !preferredGroupName.isBlank()) {
                String cleanPref = preferredGroupName.trim();
                String curName = str(policy.get("group_name"));
                if (curName.isEmpty() || curName.equals(defaultGroupName(cleanChatId)) || curName.startsWith("wr")) {
                    String curKbId = str(policy.get("target_kb_id"));
                    jdbc.update("UPDATE chat_capture_policy SET group_name=?, updated_at=NOW() WHERE chat_id=?",
                            cleanPref, cleanChatId);
                    if (curKbId.startsWith("kb-grp-")) {
                        syncAutoGroupKbMetadata(curKbId, cleanPref, strOr(policy.get("sensitivity_level"), "INTERNAL"));
                    }
                    policy = ensurePolicyForGroup(cleanChatId, null);
                }
            }
            boolean enabled = asBool(policy.get("enabled"));
            boolean isNoise = isNoiseChatter(cleanedContent);
            // 自动清洗水聊：水聊标为 NOISE_FILTERED 不进入归档；关键信息直接免审核 AUTO_CAPTURED 并自动归档！
            String reviewStatus = isNoise ? "NOISE_FILTERED" : "AUTO_CAPTURED";
            String senderName = resolveSenderDisplayName(senderWeComId);
            String id = "cm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            LocalDateTime now = LocalDateTime.now(CN_ZONE);

            jdbc.update("""
                    INSERT IGNORE INTO chat_capture_message
                      (id, chat_id, msg_id, sender_wecom_id, sender_name, msg_type, content, source_channel, review_status, msg_time)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'wecom_aibot', ?, ?)
                    """, id, cleanChatId, (msgId == null || msgId.isBlank()) ? null : msgId.trim(),
                    senderWeComId, senderName, strOr(msgType, "text"), cleanedContent, reviewStatus, Timestamp.valueOf(now));

            if (isNoise) {
                log.debug("[ChatCapture] 已自动清洗水聊消息 chatId={}, content={}", cleanChatId, cleanedContent);
                return;
            }

            jdbc.update("UPDATE chat_capture_policy SET last_message_at=?, updated_at=NOW() WHERE chat_id=?",
                    Timestamp.valueOf(now), cleanChatId);

            // 免审核自动沉淀：5 秒防抖后立即增量刷新日/周/月唯一归档并自动发布建索
            if (enabled) {
                long nowMs = System.currentTimeMillis();
                long prev = lastAutoRefreshMs.getOrDefault(cleanChatId, 0L);
                if (nowMs - prev >= 5_000L) {
                    lastAutoRefreshMs.put(cleanChatId, nowMs);
                    archiveExecutor.submit(() -> {
                        try {
                            refreshArchivesForGroup(cleanChatId, null, resolvePrimaryAdminId());
                        } catch (Exception e) {
                            log.warn("[ChatCapture] 自动刷新群归档失败 chatId={}: {}", cleanChatId, e.getMessage());
                        }
                    });
                }
            }
        } catch (Exception e) {
            log.warn("[ChatCapture] 采集企微消息异常: {}", e.getMessage());
        }
    }

    /**
     * 每 15 分钟巡检一次有新消息但归档尚未刷新的群，确保日/周/月文档始终最新。
     */
    @Scheduled(fixedDelay = 900_000L, initialDelay = 120_000L)
    public void scheduledArchiveSweep() {
        try {
            List<Map<String, Object>> policies = jdbc.queryForList("""
                    SELECT p.chat_id
                    FROM chat_capture_policy p
                    WHERE p.enabled = 1 AND p.capture_mode = 'AUTO_SUMMARY' AND p.last_message_at IS NOT NULL
                      AND (NOT EXISTS (SELECT 1 FROM chat_capture_archive a WHERE a.chat_id = p.chat_id)
                           OR p.last_message_at > (SELECT COALESCE(MAX(a.updated_at), '2000-01-01') FROM chat_capture_archive a WHERE a.chat_id = p.chat_id))
                    LIMIT 10
                    """);
            if (policies.isEmpty()) return;
            Long adminId = resolvePrimaryAdminId();
            for (Map<String, Object> row : policies) {
                String chatId = str(row.get("chat_id"));
                if (!chatId.isEmpty()) {
                    try {
                        refreshArchivesForGroup(chatId, null, adminId);
                    } catch (Exception e) {
                        log.warn("[ChatCapture] 定时归档失败 chatId={}: {}", chatId, e.getMessage());
                    }
                }
            }
        } catch (Exception ignored) { }
    }

    // ==================== Tab 1: 日/周/月自动归档 ====================

    public List<Map<String, Object>> listArchives(String chatIdFilter, String periodTypeFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT a.id, a.chat_id, a.period_type, a.period_key, a.period_label,
                       a.target_kb_id, a.document_id, a.title, a.message_count,
                       a.parse_status, a.ai_provider, a.updated_at,
                       COALESCE(p.group_name, a.chat_id) AS group_name,
                       COALESCE(k.name, a.target_kb_id) AS kb_name
                FROM chat_capture_archive a
                LEFT JOIN chat_capture_policy p ON p.chat_id = a.chat_id
                LEFT JOIN knowledge_base k ON k.id = a.target_kb_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (chatIdFilter != null && !chatIdFilter.isBlank() && !"ALL".equalsIgnoreCase(chatIdFilter)) {
            sql.append(" AND a.chat_id = ?");
            params.add(chatIdFilter.trim());
        }
        if (periodTypeFilter != null && !periodTypeFilter.isBlank() && !"ALL".equalsIgnoreCase(periodTypeFilter)) {
            sql.append(" AND a.period_type = ?");
            params.add(periodTypeFilter.trim().toUpperCase(Locale.ROOT));
        }
        sql.append("""
                 ORDER BY CASE a.period_type WHEN 'MONTHLY' THEN 0 WHEN 'WEEKLY' THEN 1 ELSE 2 END,
                          a.updated_at DESC
                 LIMIT 200
                """);
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.get("id"));
            item.put("chatId", r.get("chat_id"));
            item.put("groupName", r.get("group_name"));
            item.put("periodType", r.get("period_type"));
            item.put("periodKey", r.get("period_key"));
            item.put("periodLabel", r.get("period_label"));
            item.put("targetKbId", r.get("target_kb_id"));
            item.put("kbName", r.get("kb_name"));
            item.put("documentId", r.get("document_id"));
            item.put("title", r.get("title"));
            item.put("messageCount", r.get("message_count"));
            item.put("parseStatus", r.get("parse_status"));
            item.put("aiProvider", r.get("ai_provider"));
            item.put("updatedAt", formatTs(r.get("updated_at")));
            out.add(item);
        }
        return out;
    }

    public Map<String, Object> getArchiveDetail(String archiveId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.*, COALESCE(p.group_name, a.chat_id) AS group_name,
                       COALESCE(k.name, a.target_kb_id) AS kb_name,
                       COALESCE(p.sensitivity_level, 'INTERNAL') AS sensitivity_level
                FROM chat_capture_archive a
                LEFT JOIN chat_capture_policy p ON p.chat_id = a.chat_id
                LEFT JOIN knowledge_base k ON k.id = a.target_kb_id
                WHERE a.id = ?
                """, archiveId);
        if (rows.isEmpty()) throw new BusinessException("归档记录不存在");
        Map<String, Object> r = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.get("id"));
        out.put("chatId", r.get("chat_id"));
        out.put("groupName", r.get("group_name"));
        out.put("periodType", r.get("period_type"));
        out.put("periodKey", r.get("period_key"));
        out.put("periodLabel", r.get("period_label"));
        out.put("targetKbId", r.get("target_kb_id"));
        out.put("kbName", r.get("kb_name"));
        out.put("sensitivityLevel", r.get("sensitivity_level"));
        out.put("documentId", r.get("document_id"));
        out.put("title", r.get("title"));
        out.put("summaryMarkdown", r.get("summary_markdown"));
        out.put("messageCount", r.get("message_count"));
        out.put("parseStatus", r.get("parse_status"));
        out.put("aiProvider", r.get("ai_provider"));
        out.put("updatedAt", formatTs(r.get("updated_at")));
        return out;
    }

    /**
     * 核心：分层幂等归档引擎（日报 / 周报 / 月报）。
     * 同日/同周/同月永远只维护 1 份唯一文档（更新原 document_id 并重建 RAG 索引），无碎片！
     */
    public Map<String, Object> refreshArchivesForGroup(String chatId, String onlyPeriodType, Long actorUserId) {
        List<String> targetChatIds = new ArrayList<>();
        if (chatId != null && !chatId.isBlank() && !"ALL".equalsIgnoreCase(chatId)) {
            targetChatIds.add(chatId.trim());
        } else {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT chat_id FROM chat_capture_policy WHERE enabled = 1 ORDER BY updated_at DESC");
            for (Map<String, Object> r : rows) {
                targetChatIds.add(str(r.get("chat_id")));
            }
        }
        if (targetChatIds.isEmpty()) {
            return Map.of("refreshedCount", 0, "archives", List.of(), "message", "暂无已启用的群聊，可先在「群沉淀策略配置」新增群或先导入/接收群消息");
        }

        Long effectiveUserId = actorUserId != null ? actorUserId : resolvePrimaryAdminId();
        List<Map<String, Object>> updated = new ArrayList<>();
        LocalDate today = LocalDate.now(CN_ZONE);

        for (String cid : targetChatIds) {
            Map<String, Object> policy = ensurePolicyForGroup(cid, null);
            List<String> types = new ArrayList<>();
            if (onlyPeriodType != null && !onlyPeriodType.isBlank() && !"ALL".equalsIgnoreCase(onlyPeriodType)) {
                types.add(onlyPeriodType.trim().toUpperCase(Locale.ROOT));
            } else {
                if (asBool(policy.get("archive_daily"))) types.add("DAILY");
                if (asBool(policy.get("archive_weekly"))) types.add("WEEKLY");
                if (asBool(policy.get("archive_monthly"))) types.add("MONTHLY");
            }
            // 同时刷新包含最近消息的日期（防止导入历史日期消息后刷不到）
            LocalDate anchorDate = findLatestMessageDate(cid, today);
            for (String pType : types) {
                Map<String, Object> res = buildOrUpdateArchive(cid, policy, pType, anchorDate, effectiveUserId);
                if (res != null) updated.add(res);
            }
        }
        return Map.of(
                "refreshedCount", updated.size(),
                "archives", updated,
                "message", updated.isEmpty() ? "该群在当前周期内暂无有效消息，请先在「候选采集与审核」导入群聊记录或在企微群中 @机器人" : "已完成 " + updated.size() + " 份分层幂等归档并更新知识库索引"
        );
    }

    private Map<String, Object> buildOrUpdateArchive(String chatId, Map<String, Object> policy,
                                                     String periodType, LocalDate anchorDate, Long userId) {
        PeriodWindow window = resolveWindow(periodType, anchorDate);
        List<Map<String, Object>> msgs = jdbc.queryForList("""
                SELECT sender_name, sender_wecom_id, msg_type, content, msg_time
                FROM chat_capture_message
                WHERE chat_id = ? AND review_status NOT IN ('IGNORED', 'NOISE_FILTERED')
                  AND msg_time >= ? AND msg_time < ?
                ORDER BY msg_time ASC
                LIMIT 300
                """, chatId, Timestamp.valueOf(window.start()), Timestamp.valueOf(window.endExclusive()));
        if (msgs.isEmpty()) {
            return null;
        }

        String groupName = strOr(policy.get("group_name"), chatId);
        String targetKbId = strOr(policy.get("target_kb_id"), "default");
        String groupSensitivity = strOr(policy.get("sensitivity_level"), "INTERNAL");
        String kbSensitivity = loadKbSensitivity(targetKbId);
        boolean forceLocal = HybridRoutingService.isLocalOnlyLevel(groupSensitivity)
                || HybridRoutingService.isLocalOnlyLevel(kbSensitivity);

        String typeCn = switch (periodType) {
            case "MONTHLY" -> "群聊月报";
            case "WEEKLY" -> "群聊周报";
            default -> "群聊日报";
        };
        String docTitle = groupName + " - " + typeCn + "（" + window.label() + "）";

        // 构造原始对话记录文本（限制总长度避免超出小模型上下文）
        StringBuilder transcript = new StringBuilder();
        for (Map<String, Object> m : msgs) {
            String who = strOr(m.get("sender_name"), strOr(m.get("sender_wecom_id"), "群成员"));
            String timeStr = formatShortTime(m.get("msg_time"));
            String line = "[" + timeStr + "] " + who + "：" + str(m.get("content"));
            if (transcript.length() + line.length() > 6500) break;
            transcript.append(line).append("\n");
        }

        SummaryResult summary = generateArchiveSummary(groupName, typeCn, window.label(), msgs.size(), transcript.toString(), forceLocal);
        if (summary == null || summary.markdown() == null || summary.markdown().isBlank()) {
            log.info("[ChatCapture] 清洗水聊后无关键业务信息，跳过归档 chatId={}, period={}", chatId, window.key());
            return null;
        }

        // 查询该 (chat_id, period_type, period_key) 是否已有唯一文档 -> 幂等覆盖更新，不产生重复碎片！
        List<Map<String, Object>> existingRows = jdbc.queryForList(
                "SELECT id, document_id FROM chat_capture_archive WHERE chat_id=? AND period_type=? AND period_key=?",
                chatId, periodType, window.key());
        String archiveId = existingRows.isEmpty()
                ? "ca-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                : str(existingRows.get(0).get("id"));
        String existingDocId = existingRows.isEmpty() ? "" : str(existingRows.get(0).get("document_id"));

        String finalDocId = upsertArchiveDocument(userId, targetKbId, existingDocId, docTitle, summary.markdown(), typeCn);
        indexDocumentSafe(finalDocId, summary.markdown(), targetKbId, docTitle);

        jdbc.update("""
                INSERT INTO chat_capture_archive
                  (id, chat_id, period_type, period_key, period_label, target_kb_id, document_id,
                   title, summary_markdown, message_count, parse_status, ai_provider, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PARSED', ?, NOW())
                ON DUPLICATE KEY UPDATE
                  period_label = VALUES(period_label),
                  target_kb_id = VALUES(target_kb_id),
                  document_id = VALUES(document_id),
                  title = VALUES(title),
                  summary_markdown = VALUES(summary_markdown),
                  message_count = VALUES(message_count),
                  parse_status = 'PARSED',
                  ai_provider = VALUES(ai_provider),
                  updated_at = NOW()
                """, archiveId, chatId, periodType, window.key(), window.label(), targetKbId,
                finalDocId, docTitle, summary.markdown(), msgs.size(), summary.provider());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", archiveId);
        out.put("chatId", chatId);
        out.put("groupName", groupName);
        out.put("periodType", periodType);
        out.put("periodKey", window.key());
        out.put("periodLabel", window.label());
        out.put("documentId", finalDocId);
        out.put("title", docTitle);
        out.put("messageCount", msgs.size());
        out.put("aiProvider", summary.provider());
        return out;
    }

    private String upsertArchiveDocument(Long userId, String kbId, String existingDocId,
                                         String title, String markdown, String category) {
        String docId = documentClient.runAsUser(userId, "ADMIN", () -> {
            if (existingDocId != null && !existingDocId.isBlank()) {
                try {
                    Map<String, Object> updateBody = new LinkedHashMap<>();
                    updateBody.put("title", title);
                    updateBody.put("content", markdown);
                    updateBody.put("knowledgeBaseId", kbId);
                    updateBody.put("category", category);
                    documentClient.updateDocument(existingDocId, updateBody);
                    return existingDocId;
                } catch (Exception e) {
                    log.debug("[ChatCapture] 更新旧归档文档失败，将新建文档: {}", e.getMessage());
                }
            }
            Map<String, Object> created = documentClient.importTextDocument(kbId, title, markdown, category);
            return String.valueOf(created.get("id"));
        });
        // 免审核自动发布：确保即使目标知识库开启了人工审核，群聊自动归档也直接生效、立即可被问答检索
        try {
            jdbc.update("""
                    UPDATE document_governance
                    SET status = 'published', reviewed_by = COALESCE(reviewed_by, ?),
                        reviewed_at = COALESCE(reviewed_at, NOW()),
                        published_at = COALESCE(published_at, NOW()), updated_at = NOW()
                    WHERE document_id = ?
                    """, userId, docId);
        } catch (Exception ignored) { }
        return docId;
    }

    private SummaryResult generateArchiveSummary(String groupName, String typeCn, String periodLabel,
                                                 int msgCount, String transcript, boolean forceLocal) {
        String prompt = """
                你是企业知识库群聊信息清洗与归档专家。请对以下企业微信群聊记录先彻底清洗水聊、寒暄、闲扯、纯情绪表达，再只提炼有长期保留价值的关键信息，整理为简洁清晰的【%s】Markdown 文档。
                严格要求：
                1. 彻底删除水聊：忽略问候、收到、好的、表情、玩笑、无实质结论的闲聊；
                2. 只保留关键信息：明确结论与决策、时间节点与截止日期、待办事项与责任人、制度/报价/配置/故障排查要点、重要资料，以及群内提问与「智能助手（解答）」给出的有效答复（保留完整“问题→解答要点”对应关系，不要只记提问漏掉解答）；
                3. 按以下结构输出（没有实质内容的小节直接省略，绝不编造、不凑字数）：
                   ## 核心结论与决策
                   ## 常见问题与有效解答
                   ## 重点业务事项
                   ## 待办与责任人
                   ## 关键参数 / 规范要点
                4. 关键日期、金额、截止时间、责任人用加粗标注；
                5. 如果清洗后整段记录全是无价值水聊、没有任何可沉淀的关键信息，请只回复 NO_KEY_INFO。

                群名称：%s
                时间周期：%s（已过滤水聊，有效消息 %d 条）

                【群聊记录】
                %s
                """.formatted(typeCn, groupName, periodLabel, msgCount, transcript);

        String header = "# " + groupName + " · " + typeCn + "（" + periodLabel + "）\n\n"
                + "> 覆盖周期：" + periodLabel + " ｜ 关键消息：" + msgCount + " 条 ｜ 更新时间："
                + DT_FMT.format(LocalDateTime.now(CN_ZONE)) + "\n\n";

        if (forceLocal) {
            try {
                Map<String, Object> cfg = routingService.getConfig();
                String body = kbChatService.callLocalChatDirect(cfg, prompt);
                if (body != null && body.trim().contains("NO_KEY_INFO")) return null;
                if (body != null && body.trim().length() >= 15) {
                    return new SummaryResult(header + body.trim(), "local");
                }
            } catch (Exception e) {
                log.warn("[ChatCapture] 本地模型生成群纪要回退为本地结构化汇总: {}", e.getMessage());
            }
            return new SummaryResult(header + buildFallbackDigest(transcript), "local-rule");
        }

        // 非涉密群：优先走本地模型（零成本、快），不可用再回退云端或规则
        try {
            Map<String, Object> cfg = routingService.getConfig();
            String body = kbChatService.callLocalChatDirect(cfg, prompt);
            if (body != null && body.trim().contains("NO_KEY_INFO")) return null;
            if (body != null && body.trim().length() >= 15) {
                return new SummaryResult(header + body.trim(), "local");
            }
        } catch (Exception ignored) { }

        if (cloudChat != null) {
            try {
                String body = cloudChat.callChatApi(prompt);
                if (body != null && body.trim().contains("NO_KEY_INFO")) return null;
                if (body != null && body.trim().length() >= 15) {
                    return new SummaryResult(header + body.trim(), "cloud");
                }
            } catch (Exception ignored) { }
        }
        return new SummaryResult(header + buildFallbackDigest(transcript), "rule");
    }

    private String buildFallbackDigest(String transcript) {
        StringBuilder sb = new StringBuilder("## 群聊要点记录\n\n");
        for (String line : transcript.split("\\r?\\n")) {
            String t = line.trim();
            if (t.length() < 4) continue;
            sb.append("- ").append(t).append("\n");
        }
        return sb.toString();
    }

    // ==================== Tab 2: 候选采集与审核 ====================

    public List<Map<String, Object>> listCandidates(String chatIdFilter, String statusFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT m.id, m.chat_id, m.sender_wecom_id, m.sender_name, m.msg_type,
                       m.content, m.source_channel, m.review_status, m.document_id, m.msg_time,
                       COALESCE(p.group_name, m.chat_id) AS group_name,
                       COALESCE(p.target_kb_id, '') AS target_kb_id,
                       COALESCE(k.name, p.target_kb_id, '未指定知识库') AS kb_name
                FROM chat_capture_message m
                LEFT JOIN chat_capture_policy p ON p.chat_id = m.chat_id
                LEFT JOIN knowledge_base k ON k.id = p.target_kb_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (chatIdFilter != null && !chatIdFilter.isBlank() && !"ALL".equalsIgnoreCase(chatIdFilter)) {
            sql.append(" AND m.chat_id = ?");
            params.add(chatIdFilter.trim());
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"ALL".equalsIgnoreCase(statusFilter)) {
            sql.append(" AND m.review_status = ?");
            params.add(statusFilter.trim().toUpperCase(Locale.ROOT));
        }
        sql.append(" ORDER BY m.msg_time DESC, m.created_at DESC LIMIT 200");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), params.toArray());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.get("id"));
            item.put("chatId", r.get("chat_id"));
            item.put("groupName", r.get("group_name"));
            item.put("senderWecomId", r.get("sender_wecom_id"));
            item.put("senderName", strOr(r.get("sender_name"), strOr(r.get("sender_wecom_id"), "群成员")));
            item.put("msgType", r.get("msg_type"));
            item.put("content", r.get("content"));
            item.put("sourceChannel", r.get("source_channel"));
            item.put("reviewStatus", r.get("review_status"));
            item.put("targetKbId", r.get("target_kb_id"));
            item.put("kbName", r.get("kb_name"));
            item.put("documentId", r.get("document_id"));
            item.put("msgTime", formatTs(r.get("msg_time")));
            out.add(item);
        }
        return out;
    }

    /**
     * 批量粘贴/导入企微群聊记录（支持多行 "张三 10:15: 内容" 或 "张三：内容"），可勾选导入后立即刷新日/周/月归档。
     */
    public Map<String, Object> importChatTranscript(Map<String, Object> body, Long actorUserId) {
        String chatId = str(body.get("chatId"));
        String groupName = str(body.get("groupName"));
        String rawTargetKbId = str(body.get("targetKbId"));
        if ("default".equalsIgnoreCase(rawTargetKbId) || "__AUTO__".equalsIgnoreCase(rawTargetKbId)) {
            rawTargetKbId = "";
        }
        String rawText = str(body.get("rawText"));
        boolean autoRefresh = !body.containsKey("autoRefresh") || asBool(body.get("autoRefresh"));

        if (rawText.length() < 4) {
            throw new BusinessException("请粘贴需要导入的群聊记录内容");
        }
        if (chatId.isEmpty()) {
            chatId = "group-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        }
        Map<String, Object> policy = ensurePolicyForGroup(chatId, groupName.isEmpty() ? null : groupName);
        String finalGroupName = groupName.isEmpty() ? strOr(policy.get("group_name"), defaultGroupName(chatId)) : groupName;
        String finalSensitivity = strOr(policy.get("sensitivity_level"), "INTERNAL");
        String targetKbId = (rawTargetKbId.isEmpty() || !isActiveKb(rawTargetKbId))
                ? ensureGroupKnowledgeBase(chatId, finalGroupName, finalSensitivity)
                : rawTargetKbId;
        if (!groupName.isEmpty() || !targetKbId.equals(str(policy.get("target_kb_id")))) {
            jdbc.update("UPDATE chat_capture_policy SET group_name=?, target_kb_id=?, updated_at=NOW() WHERE chat_id=?",
                    finalGroupName, targetKbId, chatId);
            if (targetKbId.startsWith("kb-grp-")) {
                syncAutoGroupKbMetadata(targetKbId, finalGroupName, finalSensitivity);
            }
            policy = ensurePolicyForGroup(chatId, null);
        }

        LocalDateTime baseTime = LocalDateTime.now(CN_ZONE);
        int insertedKey = 0;
        int filteredNoise = 0;

        String[] lines = rawText.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String sender = "群成员";
            String msgContent = line;
            Matcher m = CHAT_LINE.matcher(line);
            if (m.matches()) {
                sender = m.group(1).trim();
                msgContent = m.group(3).trim();
            }
            if (msgContent.isEmpty()) continue;
            boolean noise = isNoiseChatter(msgContent);
            String reviewStatus = noise ? "NOISE_FILTERED" : "AUTO_CAPTURED";
            String id = "cm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            LocalDateTime msgTime = baseTime.minusSeconds((long) (lines.length - i) * 5L);
            jdbc.update("""
                    INSERT INTO chat_capture_message
                      (id, chat_id, sender_name, msg_type, content, source_channel, review_status, msg_time)
                    VALUES (?, ?, ?, 'import', ?, 'manual_import', ?, ?)
                    """, id, chatId, sender, msgContent, reviewStatus, Timestamp.valueOf(msgTime));
            if (noise) filteredNoise++;
            else insertedKey++;
        }
        if (insertedKey > 0) {
            jdbc.update("UPDATE chat_capture_policy SET last_message_at=?, updated_at=NOW() WHERE chat_id=?",
                    Timestamp.valueOf(baseTime), chatId);
        }

        Map<String, Object> archiveResult = null;
        if (autoRefresh && insertedKey > 0) {
            archiveResult = refreshArchivesForGroup(chatId, null, actorUserId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chatId", chatId);
        out.put("insertedCount", insertedKey);
        out.put("filteredNoiseCount", filteredNoise);
        out.put("archiveResult", archiveResult);
        String msg = insertedKey == 0
                ? "本次粘贴的 " + filteredNoise + " 条均为水聊/寒暄，已自动清洗，未写入无效归档"
                : "已自动清洗 " + filteredNoise + " 条水聊，提取 " + insertedKey + " 条关键消息并免审核刷新日/周/月归档";
        out.put("message", msg);
        return out;
    }

    public Map<String, Object> approveCandidate(String messageId, String kbIdOverride, Long actorUserId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT m.*, COALESCE(p.group_name, m.chat_id) AS group_name,
                       COALESCE(p.target_kb_id, 'default') AS policy_kb_id
                FROM chat_capture_message m
                LEFT JOIN chat_capture_policy p ON p.chat_id = m.chat_id
                WHERE m.id = ?
                """, messageId);
        if (rows.isEmpty()) throw new BusinessException("候选消息不存在");
        Map<String, Object> m = rows.get(0);
        String kbId = (kbIdOverride != null && !kbIdOverride.isBlank()) ? kbIdOverride.trim() : strOr(m.get("policy_kb_id"), "default");
        String groupName = strOr(m.get("group_name"), str(m.get("chat_id")));
        String sender = strOr(m.get("sender_name"), strOr(m.get("sender_wecom_id"), "群成员"));
        String content = str(m.get("content"));
        String snippetTitle = content.length() > 24 ? content.substring(0, 24) + "…" : content;
        String title = "【群聊沉淀】" + groupName + " - " + snippetTitle;
        String md = "# " + title + "\n\n> 来源群聊：" + groupName + " ｜ 发言人：" + sender
                + " ｜ 时间：" + formatTs(m.get("msg_time")) + "\n\n" + content;

        Long uid = actorUserId != null ? actorUserId : resolvePrimaryAdminId();
        Map<String, Object> created = documentClient.runAsUser(uid, "ADMIN",
                () -> documentClient.importTextDocument(kbId, title, md, "群聊候选审核入库"));
        String docId = String.valueOf(created.get("id"));
        indexDocumentSafe(docId, md, kbId, title);

        jdbc.update("UPDATE chat_capture_message SET review_status='APPROVED', document_id=? WHERE id=?", docId, messageId);
        return Map.of("id", messageId, "reviewStatus", "APPROVED", "documentId", docId, "title", title);
    }

    public Map<String, Object> ignoreCandidate(String messageId) {
        jdbc.update("UPDATE chat_capture_message SET review_status='IGNORED' WHERE id=?", messageId);
        return Map.of("id", messageId, "reviewStatus", "IGNORED");
    }

    /**
     * 手动触发采集（对标 InfoHub「手动触发采集」）：
     * 回溯指定小时内的群聊消息 → 自动清洗水聊 → 关键信息默认自动通过（免审核）→ 立即刷新日/周/月唯一归档并建索。
     */
    public Map<String, Object> triggerManualCapture(Map<String, Object> body, Long actorUserId) {
        String chatId = body == null ? "" : str(body.get("chatId"));
        String targetKbId = body == null ? "" : str(body.get("targetKbId"));
        int lookbackHours = 24;
        if (body != null && body.get("lookbackHours") != null) {
            try {
                lookbackHours = Math.max(1, Math.min(720, Integer.parseInt(String.valueOf(body.get("lookbackHours")))));
            } catch (Exception ignored) { }
        }

        // 先同步一次企微会话表，确保最新对话不遗漏
        backfillExistingWeComGroups();

        if (!chatId.isEmpty() && !"ALL".equalsIgnoreCase(chatId)) {
            ensurePolicyForGroup(chatId, null);
            if (!targetKbId.isEmpty()) {
                jdbc.update("UPDATE chat_capture_policy SET target_kb_id=?, updated_at=NOW() WHERE chat_id=?", targetKbId, chatId);
            }
        }

        LocalDateTime since = LocalDateTime.now(CN_ZONE).minusHours(lookbackHours);
        List<Map<String, Object>> recent = (!chatId.isEmpty() && !"ALL".equalsIgnoreCase(chatId))
                ? jdbc.queryForList("""
                        SELECT id, content, review_status FROM chat_capture_message
                        WHERE chat_id = ? AND msg_time >= ?
                        """, chatId, Timestamp.valueOf(since))
                : jdbc.queryForList("""
                        SELECT id, content, review_status FROM chat_capture_message
                        WHERE msg_time >= ?
                        """, Timestamp.valueOf(since));

        int autoPassed = 0;
        int noiseFiltered = 0;
        for (Map<String, Object> m : recent) {
            String id = str(m.get("id"));
            String st = str(m.get("review_status"));
            if ("IGNORED".equalsIgnoreCase(st)) continue;
            if (isNoiseChatter(str(m.get("content")))) {
                if (!"NOISE_FILTERED".equalsIgnoreCase(st)) {
                    jdbc.update("UPDATE chat_capture_message SET review_status='NOISE_FILTERED' WHERE id=?", id);
                }
                noiseFiltered++;
            } else {
                if (!"AUTO_CAPTURED".equalsIgnoreCase(st) && !"APPROVED".equalsIgnoreCase(st)) {
                    jdbc.update("UPDATE chat_capture_message SET review_status='AUTO_CAPTURED' WHERE id=?", id);
                }
                autoPassed++;
            }
        }

        Map<String, Object> archiveRes = refreshArchivesForGroup(
                chatId.isEmpty() ? null : chatId, null, actorUserId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lookbackHours", lookbackHours);
        out.put("autoPassedCount", autoPassed);
        out.put("filteredNoiseCount", noiseFiltered);
        out.put("archiveResult", archiveRes);
        out.put("message", autoPassed == 0
                ? "回溯近 " + lookbackHours + " 小时未发现新的关键消息（已过滤 " + noiseFiltered + " 条水聊）"
                : "回溯近 " + lookbackHours + " 小时：已过滤 " + noiseFiltered + " 条水聊，自动通过 " + autoPassed + " 条关键消息并刷新日/周/月归档");
        return out;
    }

    // ==================== Tab 3: 群沉淀策略配置 ====================

    public List<Map<String, Object>> listPolicies() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.*,
                       COALESCE(k.name, p.target_kb_id) AS kb_name,
                       (SELECT COUNT(*) FROM chat_capture_message m WHERE m.chat_id = p.chat_id AND m.review_status NOT IN ('IGNORED', 'NOISE_FILTERED')) AS msg_count,
                       (SELECT COUNT(*) FROM chat_capture_archive a WHERE a.chat_id = p.chat_id) AS archive_count
                FROM chat_capture_policy p
                LEFT JOIN knowledge_base k ON k.id = p.target_kb_id
                ORDER BY p.updated_at DESC
                """);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chatId", r.get("chat_id"));
            item.put("groupName", r.get("group_name"));
            item.put("targetKbId", r.get("target_kb_id"));
            item.put("kbName", r.get("kb_name"));
            item.put("sensitivityLevel", r.get("sensitivity_level"));
            item.put("captureMode", r.get("capture_mode"));
            item.put("archiveDaily", asBool(r.get("archive_daily")));
            item.put("archiveWeekly", asBool(r.get("archive_weekly")));
            item.put("archiveMonthly", asBool(r.get("archive_monthly")));
            item.put("enabled", asBool(r.get("enabled")));
            item.put("messageCount", r.get("msg_count"));
            item.put("archiveCount", r.get("archive_count"));
            item.put("lastMessageAt", formatTs(r.get("last_message_at")));
            item.put("updatedAt", formatTs(r.get("updated_at")));
            out.add(item);
        }
        return out;
    }

    public Map<String, Object> savePolicy(Map<String, Object> body) {
        String chatId = str(body.get("chatId"));
        if (chatId.isEmpty()) {
            chatId = "group-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        }
        String groupName = strOr(body.get("groupName"), defaultGroupName(chatId));
        String sensitivity = strOr(body.get("sensitivityLevel"), "INTERNAL").toUpperCase(Locale.ROOT);
        String captureMode = strOr(body.get("captureMode"), "AUTO_SUMMARY").toUpperCase(Locale.ROOT);
        String rawTargetKbId = str(body.get("targetKbId"));
        String targetKbId;
        if (rawTargetKbId.isEmpty() || "__AUTO__".equalsIgnoreCase(rawTargetKbId)
                || "default".equalsIgnoreCase(rawTargetKbId) || !isActiveKb(rawTargetKbId)) {
            targetKbId = ensureGroupKnowledgeBase(chatId, groupName, sensitivity);
        } else {
            targetKbId = rawTargetKbId;
        }
        if (targetKbId.startsWith("kb-grp-")) {
            syncAutoGroupKbMetadata(targetKbId, groupName, sensitivity);
        }
        boolean daily = !body.containsKey("archiveDaily") || asBool(body.get("archiveDaily"));
        boolean weekly = !body.containsKey("archiveWeekly") || asBool(body.get("archiveWeekly"));
        boolean monthly = !body.containsKey("archiveMonthly") || asBool(body.get("archiveMonthly"));
        boolean enabled = !body.containsKey("enabled") || asBool(body.get("enabled"));

        jdbc.update("""
                INSERT INTO chat_capture_policy
                  (chat_id, group_name, target_kb_id, sensitivity_level, capture_mode,
                   archive_daily, archive_weekly, archive_monthly, enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                  group_name = VALUES(group_name),
                  target_kb_id = VALUES(target_kb_id),
                  sensitivity_level = VALUES(sensitivity_level),
                  capture_mode = VALUES(capture_mode),
                  archive_daily = VALUES(archive_daily),
                  archive_weekly = VALUES(archive_weekly),
                  archive_monthly = VALUES(archive_monthly),
                  enabled = VALUES(enabled),
                  updated_at = NOW()
                """, chatId, groupName, targetKbId, sensitivity, captureMode,
                daily ? 1 : 0, weekly ? 1 : 0, monthly ? 1 : 0, enabled ? 1 : 0);

        // 同步更新该群已有归档的标题及所属知识库，使重命名后日报/周报/月报名称立刻对齐
        try {
            jdbc.update("""
                    UPDATE chat_capture_archive
                    SET target_kb_id = ?,
                        title = CONCAT(?, ' - ',
                        CASE period_type WHEN 'MONTHLY' THEN '群聊月报' WHEN 'WEEKLY' THEN '群聊周报' ELSE '群聊日报' END,
                        '（', period_label, '）')
                    WHERE chat_id = ?
                    """, targetKbId, groupName, chatId);
            jdbc.update("""
                    UPDATE document d
                    INNER JOIN chat_capture_archive a ON a.document_id = d.id
                    SET d.knowledge_base_id = ?, d.title = a.title
                    WHERE a.chat_id = ?
                    """, targetKbId, chatId);
            jdbc.update("""
                    UPDATE document_governance g
                    INNER JOIN chat_capture_archive a ON a.document_id = g.document_id
                    SET g.knowledge_base_id = ?
                    WHERE a.chat_id = ?
                    """, targetKbId, chatId);
        } catch (Exception ignored) { }

        return Map.of("chatId", chatId, "groupName", groupName, "targetKbId", targetKbId, "enabled", enabled);
    }

    public void deletePolicy(String chatId) {
        jdbc.update("DELETE FROM chat_capture_policy WHERE chat_id=?", chatId);
    }

    // ==================== Helpers ====================

    static String buildGroupKbId(String chatId) {
        String raw = (chatId == null || chatId.isBlank()) ? "unknown" : chatId.trim();
        return "kb-grp-" + sha256HexStatic(raw).substring(0, 12);
    }

    private static String sha256HexStatic(String input) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private boolean isActiveKb(String kbId) {
        if (kbId == null || kbId.isBlank()) return false;
        try {
            Integer c = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM knowledge_base WHERE id=? AND deleted=0",
                    Integer.class, kbId.trim());
            return c != null && c > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String ensureGroupKnowledgeBase(String chatId, String groupName, String sensitivityLevel) {
        String kbId = buildGroupKbId(chatId);
        String kbName = (groupName != null && !groupName.isBlank()) ? groupName.trim() : defaultGroupName(chatId);
        String normSens = (sensitivityLevel == null || sensitivityLevel.isBlank())
                ? "INTERNAL" : sensitivityLevel.trim().toUpperCase(Locale.ROOT);
        String desc = "企微群「" + kbName + "」自动沉淀知识库（日报/周报/月报与群文件）";
        try {
            Integer existsById = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM knowledge_base WHERE id=? AND deleted=0",
                    Integer.class, kbId);
            if (existsById != null && existsById > 0) {
                return kbId;
            }
            List<String> byName = jdbc.query(
                    "SELECT id FROM knowledge_base WHERE name=? AND deleted=0 LIMIT 1",
                    (rs, n) -> rs.getString("id"), kbName);
            if (!byName.isEmpty()) {
                return byName.get(0);
            }
            Long ownerId = resolvePrimaryAdminId();
            jdbc.update("""
                    INSERT INTO knowledge_base
                      (id, name, description, kb_type, owner_user_id, visibility, sensitivity_level, review_required, deleted)
                    VALUES (?, ?, ?, 'document', ?, 'ORGANIZATION', ?, 0, 0)
                    ON DUPLICATE KEY UPDATE
                      name = VALUES(name),
                      description = VALUES(description),
                      sensitivity_level = VALUES(sensitivity_level),
                      deleted = 0,
                      updated_at = NOW()
                    """, kbId, kbName, desc, ownerId, normSens);
            log.info("[ChatCapture] 已按群聊名称自动创建专属知识库: chatId={}, kbId={}, name={}", chatId, kbId, kbName);
            return kbId;
        } catch (Exception e) {
            log.warn("[ChatCapture] 自动创建群聊专属知识库失败 chatId={}: {}", chatId, e.getMessage());
            return loadWeComDefaultKb();
        }
    }

    private void syncAutoGroupKbMetadata(String kbId, String groupName, String sensitivityLevel) {
        if (kbId == null || !kbId.startsWith("kb-grp-")) return;
        String kbName = (groupName == null || groupName.isBlank()) ? kbId : groupName.trim();
        String normSens = (sensitivityLevel == null || sensitivityLevel.isBlank())
                ? "INTERNAL" : sensitivityLevel.trim().toUpperCase(Locale.ROOT);
        String desc = "企微群「" + kbName + "」自动沉淀知识库（日报/周报/月报与群文件）";
        try {
            jdbc.update("""
                    UPDATE knowledge_base
                    SET name = ?, description = ?, sensitivity_level = ?, updated_at = NOW()
                    WHERE id = ? AND deleted = 0
                    """, kbName, desc, normSens, kbId);
        } catch (Exception ignored) { }
    }

    private void migrateLegacyGroupPoliciesToDedicatedKbs() {
        try {
            List<Map<String, Object>> policies = jdbc.queryForList("""
                    SELECT p.chat_id, p.group_name, p.target_kb_id, p.sensitivity_level
                    FROM chat_capture_policy p
                    LEFT JOIN knowledge_base k ON k.id = p.target_kb_id AND k.deleted = 0
                    WHERE p.chat_id <> 'direct'
                      AND (p.target_kb_id IS NULL OR p.target_kb_id = '' OR p.target_kb_id = 'default' OR k.id IS NULL)
                    """);
            for (Map<String, Object> p : policies) {
                String chatId = str(p.get("chat_id"));
                if (chatId.isEmpty()) continue;
                String groupName = strOr(p.get("group_name"), defaultGroupName(chatId));
                String sensitivity = strOr(p.get("sensitivity_level"), "INTERNAL");
                String newKbId = ensureGroupKnowledgeBase(chatId, groupName, sensitivity);
                jdbc.update("UPDATE chat_capture_policy SET target_kb_id=?, updated_at=NOW() WHERE chat_id=?",
                        newKbId, chatId);
                jdbc.update("UPDATE chat_capture_archive SET target_kb_id=?, updated_at=NOW() WHERE chat_id=?",
                        newKbId, chatId);
                jdbc.update("UPDATE chat_capture_attachment SET target_kb_id=? WHERE chat_id=?",
                        newKbId, chatId);
                jdbc.update("""
                        UPDATE document d
                        INNER JOIN chat_capture_archive a ON a.document_id = d.id
                        SET d.knowledge_base_id = ?
                        WHERE a.chat_id = ?
                        """, newKbId, chatId);
                jdbc.update("""
                        UPDATE document_governance g
                        INNER JOIN chat_capture_archive a ON a.document_id = g.document_id
                        SET g.knowledge_base_id = ?
                        WHERE a.chat_id = ?
                        """, newKbId, chatId);
                // Re-index existing archive docs under the new group KB ID
                List<Map<String, Object>> archDocs = jdbc.queryForList("""
                        SELECT document_id, title, summary_markdown
                        FROM chat_capture_archive
                        WHERE chat_id = ? AND document_id IS NOT NULL AND summary_markdown IS NOT NULL
                        """, chatId);
                for (Map<String, Object> ad : archDocs) {
                    indexDocumentSafe(str(ad.get("document_id")), str(ad.get("summary_markdown")),
                            newKbId, str(ad.get("title")));
                }
                log.info("[ChatCapture] 已迁移旧群归档至专属知识库: chatId={}, newKbId={}, docs={}",
                        chatId, newKbId, archDocs.size());
            }
        } catch (Exception e) {
            log.warn("[ChatCapture] 迁移旧群策略到专属知识库失败: {}", e.getMessage());
        }
    }

    private Map<String, Object> ensurePolicyForGroup(String chatId, String preferredName) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM chat_capture_policy WHERE chat_id=?", chatId);
        if (!rows.isEmpty()) {
            Map<String, Object> existing = rows.get(0);
            if (!"direct".equalsIgnoreCase(chatId)) {
                String curKb = str(existing.get("target_kb_id"));
                if (curKb.isEmpty() || "default".equalsIgnoreCase(curKb) || !isActiveKb(curKb)) {
                    String gName = strOr(existing.get("group_name"),
                            (preferredName != null && !preferredName.isBlank()) ? preferredName.trim() : defaultGroupName(chatId));
                    String newKb = ensureGroupKnowledgeBase(chatId, gName, strOr(existing.get("sensitivity_level"), "INTERNAL"));
                    jdbc.update("UPDATE chat_capture_policy SET target_kb_id=?, updated_at=NOW() WHERE chat_id=?",
                            newKb, chatId);
                    return jdbc.queryForList("SELECT * FROM chat_capture_policy WHERE chat_id=?", chatId).get(0);
                }
            }
            return existing;
        }
        String name = (preferredName != null && !preferredName.isBlank()) ? preferredName.trim() : defaultGroupName(chatId);
        String targetKb = "direct".equalsIgnoreCase(chatId)
                ? loadWeComDefaultKb()
                : ensureGroupKnowledgeBase(chatId, name, "INTERNAL");
        jdbc.update("""
                INSERT IGNORE INTO chat_capture_policy
                  (chat_id, group_name, target_kb_id, sensitivity_level, capture_mode,
                   archive_daily, archive_weekly, archive_monthly, enabled)
                VALUES (?, ?, ?, 'INTERNAL', 'AUTO_SUMMARY', 1, 1, 1, 1)
                """, chatId, name, targetKb);
        return jdbc.queryForList("SELECT * FROM chat_capture_policy WHERE chat_id=?", chatId).get(0);
    }

    private String defaultGroupName(String chatId) {
        if ("direct".equalsIgnoreCase(chatId)) return "企微机器人单聊";
        return chatId.length() > 18 ? chatId.substring(0, 15) + "..." : chatId;
    }

    private PeriodWindow resolveWindow(String periodType, LocalDate date) {
        if ("WEEKLY".equals(periodType)) {
            LocalDate mon = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate sun = mon.plusDays(6);
            int week = date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
            int year = date.get(IsoFields.WEEK_BASED_YEAR);
            String key = String.format("%04d-W%02d", year, week);
            String label = String.format("%d年第%d周 (%02d.%02d~%02d.%02d)",
                    year, week, mon.getMonthValue(), mon.getDayOfMonth(), sun.getMonthValue(), sun.getDayOfMonth());
            return new PeriodWindow(key, label, mon.atStartOfDay(), sun.plusDays(1).atStartOfDay());
        }
        if ("MONTHLY".equals(periodType)) {
            LocalDate first = date.withDayOfMonth(1);
            LocalDate next = first.plusMonths(1);
            String key = String.format("%04d-%02d", first.getYear(), first.getMonthValue());
            String label = String.format("%d年%02d月", first.getYear(), first.getMonthValue());
            return new PeriodWindow(key, label, first.atStartOfDay(), next.atStartOfDay());
        }
        // DAILY
        String key = date.toString();
        String label = String.format("%d年%02d月%02d日", date.getYear(), date.getMonthValue(), date.getDayOfMonth());
        return new PeriodWindow(key, label, date.atStartOfDay(), date.plusDays(1).atStartOfDay());
    }

    private LocalDate findLatestMessageDate(String chatId, LocalDate fallback) {
        try {
            Timestamp ts = jdbc.queryForObject(
                    "SELECT MAX(msg_time) FROM chat_capture_message WHERE chat_id=? AND review_status NOT IN ('IGNORED', 'NOISE_FILTERED')",
                    Timestamp.class, chatId);
            if (ts != null) return ts.toLocalDateTime().toLocalDate();
        } catch (Exception ignored) { }
        return fallback;
    }

    private String loadWeComDefaultKb() {
        try {
            List<String> rows = jdbc.query("""
                    SELECT w.default_kb_id FROM wecom_config w
                    INNER JOIN knowledge_base k ON k.id = w.default_kb_id AND k.deleted = 0
                    WHERE w.id=1
                    """, (rs, n) -> rs.getString(1));
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) return rows.get(0);
        } catch (Exception ignored) { }
        try {
            List<String> first = jdbc.query(
                    "SELECT id FROM knowledge_base WHERE deleted=0 ORDER BY CASE WHEN visibility='ORGANIZATION' THEN 0 ELSE 1 END, updated_at DESC LIMIT 1",
                    (rs, n) -> rs.getString("id"));
            if (!first.isEmpty()) return first.get(0);
        } catch (Exception ignored) { }
        return "";
    }

    private String loadKbSensitivity(String kbId) {
        try {
            List<String> rows = jdbc.query("SELECT sensitivity_level FROM knowledge_base WHERE id=?",
                    (rs, n) -> rs.getString("sensitivity_level"), kbId);
            if (!rows.isEmpty() && rows.get(0) != null) return rows.get(0);
        } catch (Exception ignored) { }
        return "INTERNAL";
    }

    private String resolveSenderDisplayName(String wecomUserId) {
        if (wecomUserId == null || wecomUserId.isBlank()) return "群成员";
        try {
            List<String> rows = jdbc.query("SELECT COALESCE(NULLIF(nickname,''), username) FROM `user` WHERE wecom_user_id=? LIMIT 1",
                    (rs, n) -> rs.getString(1), wecomUserId.trim());
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) return rows.get(0);
        } catch (Exception ignored) { }
        return wecomUserId.trim();
    }

    private Long resolvePrimaryAdminId() {
        try {
            List<Long> rows = jdbc.query("SELECT id FROM `user` WHERE UPPER(role)='ADMIN' AND status=1 ORDER BY id ASC LIMIT 1",
                    (rs, n) -> rs.getLong(1));
            if (!rows.isEmpty()) return rows.get(0);
        } catch (Exception ignored) { }
        return 3L;
    }

    private void indexDocumentSafe(String docId, String content, String kbId, String title) {
        if (docId == null || docId.isBlank() || content == null || content.isBlank()) return;
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("knowledgeBaseId", kbId);
            meta.put("title", title);
            meta.put("source", "chat_capture_archive");
            knowledgeBase.addDocumentWithSegment(docId, content, meta, DocumentSegmenter.StrategyType.PARENT_CHILD);
        } catch (Exception e) {
            log.warn("[ChatCapture] 归档文档建索异常 docId={}: {}", docId, e.getMessage());
        }
    }

    // ==================== 群聊图片与文件自动分拣入库（含表情包过滤 + 按群硬隔离 SHA-256 去重） ====================

    public Map<String, Object> saveGroupAttachment(Long userId, String role, String wecomUserId,
                                                   String chatId, String msgId, String mediaType,
                                                   String fileName, String contentType, byte[] bytes,
                                                   String kbOverride) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException("附件内容为空");
        }
        String safeChatId = (chatId == null || chatId.isBlank()) ? "direct" : chatId.trim();
        String safeName = (fileName == null || fileName.isBlank()) ? "群聊附件.bin" : fileName.trim();
        boolean isImage = "image".equalsIgnoreCase(mediaType)
                || safeName.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpg|jpeg|bmp|gif|webp|tif|tiff)$");
        String normType = isImage ? "image" : "file";
        String targetKbId = resolveGroupTargetKb(safeChatId, kbOverride);
        String senderName = resolveSenderDisplayName(wecomUserId);
        String contentHash = sha256Hex(bytes);

        // 1. 按群硬隔离 SHA-256 去重
        List<Map<String, Object>> dup = jdbc.queryForList("""
                SELECT id, document_id, file_name, folder_name FROM chat_capture_attachment
                WHERE chat_id=? AND content_hash=? AND status='SAVED' LIMIT 1
                """, safeChatId, contentHash);
        if (!dup.isEmpty()) {
            String existDocId = dup.get(0).get("document_id") == null ? null : String.valueOf(dup.get(0).get("document_id"));
            String existName = String.valueOf(dup.get(0).get("file_name"));
            String attId = "att-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbc.update("""
                    INSERT INTO chat_capture_attachment
                      (id, chat_id, msg_id, sender_wecom_id, sender_name, media_type, file_name, content_hash,
                       file_size, target_kb_id, folder_name, document_id, status, ocr_chars, remark)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DUPLICATE', 0, ?)
                    """, attId, safeChatId, msgId, wecomUserId, senderName, normType, safeName, contentHash,
                    (long) bytes.length, targetKbId, dup.get(0).get("folder_name"), existDocId,
                    "与本群已有文件《" + existName + "》内容一致，已自动去重");
            return Map.of(
                    "status", "DUPLICATE",
                    "attachmentId", attId,
                    "documentId", existDocId == null ? "" : existDocId,
                    "fileName", safeName,
                    "targetKbId", targetKbId,
                    "reply", "该" + (isImage ? "图片" : "文件") + "已在本群沉淀过（《" + existName + "》），已自动去重跳过。"
            );
        }

        // 2. 表情包 / 小图标尺寸过滤（宽高均 < 160px）
        Integer imgW = null;
        Integer imgH = null;
        if (isImage) {
            try {
                java.awt.image.BufferedImage bi = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                if (bi != null) {
                    imgW = bi.getWidth();
                    imgH = bi.getHeight();
                    if (imgW > 0 && imgH > 0 && imgW < 160 && imgH < 160) {
                        String attId = "att-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                        jdbc.update("""
                                INSERT INTO chat_capture_attachment
                                  (id, chat_id, msg_id, sender_wecom_id, sender_name, media_type, file_name, content_hash,
                                   file_size, img_width, img_height, target_kb_id, status, ocr_chars, remark)
                                VALUES (?, ?, ?, ?, ?, 'image', ?, ?, ?, ?, ?, ?, 'SKIPPED_SMALL', 0, '表情包或小图标(<160px)已自动跳过')
                                """, attId, safeChatId, msgId, wecomUserId, senderName, safeName, contentHash,
                                (long) bytes.length, imgW, imgH, targetKbId);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("status", "SKIPPED_SMALL");
                        out.put("attachmentId", attId);
                        out.put("fileName", safeName);
                        out.put("imgWidth", imgW);
                        out.put("imgHeight", imgH);
                        out.put("reply", "检测到小尺寸表情包/图标（" + imgW + "×" + imgH + "px），已自动跳过入库。");
                        return out;
                    }
                }
            } catch (Exception ignored) { }
        }

        // 3. 自动分拣到目标知识库下的「群聊图片」/「群聊文件」子目录并执行 OCR/解析入库
        String folderName = isImage ? "群聊图片" : "群聊文件";
        Long effUserId = userId == null ? resolvePrimaryAdminId() : userId;
        String effRole = (role == null || role.isBlank()) ? "ADMIN" : role;
        String folderId = documentClient.runAsUser(effUserId, effRole,
                () -> documentClient.ensureFolder(targetKbId, folderName));

        if (ingestService == null) {
            throw new IllegalStateException("知识沉淀服务未初始化");
        }
        Map<String, Object> ingestRes = ingestService.ingestFileBytes(
                effUserId, effRole, wecomUserId == null ? "system" : wecomUserId,
                targetKbId, folderId, contentHash, safeName, contentType, bytes);
        String docId = ingestRes.get("documentId") == null ? null : String.valueOf(ingestRes.get("documentId"));
        int ocrChars = ingestRes.get("parsedChars") instanceof Number n ? n.intValue() : 0;

        String attId = "att-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO chat_capture_attachment
                  (id, chat_id, msg_id, sender_wecom_id, sender_name, media_type, file_name, content_hash,
                   file_size, img_width, img_height, target_kb_id, folder_id, folder_name, document_id,
                   status, ocr_chars, remark)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SAVED', ?, ?)
                """, attId, safeChatId, msgId, wecomUserId, senderName, normType, safeName, contentHash,
                (long) bytes.length, imgW, imgH, targetKbId, folderId, folderName, docId, ocrChars,
                "已自动分拣至「" + folderName + "」" + (ocrChars > 0 ? "（提取 " + ocrChars + " 字）" : ""));

        String reply = String.valueOf(ingestRes.getOrDefault("reply", "已自动存入「" + folderName + "」"))
                + "\n> **归档目录**：" + folderName;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "SAVED");
        out.put("attachmentId", attId);
        out.put("documentId", docId);
        out.put("fileName", safeName);
        out.put("mediaType", normType);
        out.put("targetKbId", targetKbId);
        out.put("folderId", folderId);
        out.put("folderName", folderName);
        out.put("imgWidth", imgW);
        out.put("imgHeight", imgH);
        out.put("ocrChars", ocrChars);
        out.put("reply", reply);
        return out;
    }

    public List<Map<String, Object>> listAttachments(String chatId, String mediaType, String status) {
        StringBuilder sql = new StringBuilder("""
                SELECT a.*, COALESCE(p.group_name, a.chat_id) AS group_name,
                       COALESCE(k.name, a.target_kb_id) AS kb_name
                FROM chat_capture_attachment a
                LEFT JOIN chat_capture_policy p ON p.chat_id = a.chat_id
                LEFT JOIN knowledge_base k ON k.id = a.target_kb_id
                WHERE 1=1
                """);
        List<Object> args = new ArrayList<>();
        // 严格按 chat_id 硬隔离过滤
        if (chatId != null && !chatId.isBlank()) {
            sql.append(" AND a.chat_id=?");
            args.add(chatId.trim());
        }
        if (mediaType != null && !mediaType.isBlank()) {
            sql.append(" AND a.media_type=?");
            args.add(mediaType.trim().toLowerCase(Locale.ROOT));
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND a.status=?");
            args.add(status.trim().toUpperCase(Locale.ROOT));
        }
        sql.append(" ORDER BY a.created_at DESC LIMIT 200");
        return jdbc.query(sql.toString(), (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("chatId", rs.getString("chat_id"));
            m.put("groupName", rs.getString("group_name"));
            m.put("senderName", rs.getString("sender_name"));
            m.put("mediaType", rs.getString("media_type"));
            m.put("fileName", rs.getString("file_name"));
            m.put("contentHash", rs.getString("content_hash"));
            m.put("fileSize", rs.getLong("file_size"));
            m.put("imgWidth", rs.getObject("img_width"));
            m.put("imgHeight", rs.getObject("img_height"));
            m.put("targetKbId", rs.getString("target_kb_id"));
            m.put("kbName", rs.getString("kb_name"));
            m.put("folderId", rs.getString("folder_id"));
            m.put("folderName", rs.getString("folder_name"));
            m.put("documentId", rs.getString("document_id"));
            m.put("status", rs.getString("status"));
            m.put("ocrChars", rs.getInt("ocr_chars"));
            m.put("remark", rs.getString("remark"));
            m.put("createdAt", formatTs(rs.getTimestamp("created_at")));
            return m;
        }, args.toArray());
    }

    private String resolveGroupTargetKb(String chatId, String kbOverride) {
        if (kbOverride != null && !kbOverride.isBlank() && !"default".equalsIgnoreCase(kbOverride.trim())) {
            return kbOverride.trim();
        }
        try {
            Map<String, Object> policy = ensurePolicyForGroup(chatId, null);
            String kb = str(policy.get("target_kb_id"));
            if (!kb.isEmpty()) return kb;
        } catch (Exception ignored) { }
        return loadWeComDefaultKb();
    }

    private String sha256Hex(byte[] bytes) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(Arrays.hashCode(bytes));
        }
    }

    private String formatTs(Object ts) {
        if (ts == null) return "";
        if (ts instanceof Timestamp t) return DT_FMT.format(t.toLocalDateTime());
        if (ts instanceof LocalDateTime ldt) return DT_FMT.format(ldt);
        return String.valueOf(ts).replace('T', ' ');
    }

    private String formatShortTime(Object ts) {
        if (ts == null) return "";
        if (ts instanceof Timestamp t) return HM_FMT.format(t.toLocalDateTime());
        if (ts instanceof LocalDateTime ldt) return HM_FMT.format(ldt);
        return String.valueOf(ts);
    }

    private boolean asBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        return "1".equals(s) || "true".equals(s);
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private String strOr(Object v, String fallback) { String s = str(v); return s.isEmpty() ? fallback : s; }

    private record PeriodWindow(String key, String label, LocalDateTime start, LocalDateTime endExclusive) {}
    private record SummaryResult(String markdown, String provider) {}
}
