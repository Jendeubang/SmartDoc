package com.javaee.aiservice.wecom;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lightweight zero-token intent classifier for WeCom bot messages (inspired by InfoHub imintent + qafeedback/wecom_hook):
 * - Separates knowledge ingestion (/沉淀, /faq), feedback/correction commands, slash commands, and chitchat before invoking RAG/LLM.
 */
@Component
public class WeComIntentRouter {
    private static final Set<String> CHITCHAT = Set.of(
            "你好", "您好", "嗨", "hi", "hello", "hey", "在吗", "在么", "早上好", "上午好", "下午好", "晚上好",
            "谢谢", "感谢", "多谢", "thanks", "thank you", "好的", "收到", "明白", "ok", "okay", "哈哈", "测试"
    );

    private static final List<String> NEGATIVE_FEEDBACK_PREFIXES = List.of(
            "反馈：", "反馈:", "点踩：", "点踩:", "纠偏：", "纠偏:", "报错：", "报错:", "/feedback ",
            "没解决：", "没解决:", "未解决：", "未解决:", "踩：", "踩:"
    );

    private static final Set<String> NEGATIVE_FEEDBACK_EXACT = Set.of(
            "没解决", "未解决", "点踩", "没用", "回答不对", "回答错误", "👎", "-1"
    );

    private static final Set<String> POSITIVE_FEEDBACK = Set.of(
            "点赞", "好评", "有帮助", "有用", "赞", "解决了", "已解决", "👍", "+1"
    );

    private static final List<String> INGEST_DOC_PREFIXES = List.of(
            "/沉淀", "/收录", "/入库", "/save", "沉淀：", "沉淀:", "收录：", "收录:"
    );

    private static final List<String> INGEST_FAQ_PREFIXES = List.of(
            "/faq", "/问答", "沉淀faq：", "沉淀faq:", "faq：", "faq:"
    );

    public IntentResult classify(String rawText) {
        String text = stripMention(rawText);
        if (text.isEmpty()) {
            return new IntentResult(IntentType.CHITCHAT, "", null, "您好！直接发送问题即可查询公司资料，或发 `/help` 查看群聊沉淀与文件入库指令。");
        }
        String lower = text.toLowerCase(Locale.ROOT);

        // 1. Help & session slash commands
        if ("/help".equals(lower) || "帮助".equals(text) || "使用说明".equals(text)) {
            return new IntentResult(IntentType.COMMAND, "help", null,
                    "**SmartDoc 企业知识助手使用指南**\n"
                            + "- **直接提问**：自动检索你有权限的知识库与文件夹\n"
                            + "- **`/沉淀 [标题] | 内容`**（或直接 `/沉淀 群聊记录...`）：AI 自动去噪并整理为结构化文档入库\n"
                            + "- **`/faq 问题 | 答案`**：直接沉淀为高频 FAQ（后续零幻觉直出）\n"
                            + "- **直接转发文件或图片**：支持 Word / PDF / TXT / 图片截图，自动解析 OCR 并入库建索\n"
                            + "- **`/kbs`** 或 `我的知识库`：查看我有权限访问的知识库列表\n"
                            + "- **`/kb <知识库ID>`**：切换当前默认问答与沉淀的目标知识库\n"
                            + "- **`/clear`**：清空当前会话上下文\n"
                            + "- **`有帮助` / `没解决` / `反馈：<原因>`**：快速反馈与登记知识盲区");
        }
        if ("/kbs".equals(lower) || "/spaces".equals(lower) || "我的知识库".equals(text) || "知识库列表".equals(text) || "我的空间".equals(text)) {
            return new IntentResult(IntentType.COMMAND, "list_kbs", null, null);
        }
        if ("/clear".equals(lower) || "清空上下文".equals(text) || "重置对话".equals(text)) {
            return new IntentResult(IntentType.COMMAND, "clear", null, "已清空当前对话上下文，您可以开始新的提问。");
        }
        if (lower.startsWith("/kb ")) {
            String targetKb = text.substring(4).trim();
            return new IntentResult(IntentType.COMMAND, "switch_kb", targetKb, null);
        }

        // 2. Knowledge ingestion commands (/faq before /沉淀 to avoid prefix ambiguity)
        for (String prefix : INGEST_FAQ_PREFIXES) {
            if (matchesCommandPrefix(lower, prefix)) {
                String body = text.substring(prefix.length()).trim();
                return new IntentResult(IntentType.INGEST_FAQ, body, null, null);
            }
        }
        for (String prefix : INGEST_DOC_PREFIXES) {
            if (matchesCommandPrefix(lower, prefix)) {
                String body = text.substring(prefix.length()).trim();
                String title = null;
                String content = body;
                // Optional "标题 | 正文" syntax on first line
                int pipeIdx = findHeaderPipe(body);
                if (pipeIdx > 0 && pipeIdx <= 80) {
                    title = body.substring(0, pipeIdx).trim();
                    content = body.substring(pipeIdx + 1).trim();
                }
                return new IntentResult(IntentType.INGEST_DOC, content, title, null);
            }
        }

        // 3. QA feedback / correction commands (zero-token fast path)
        for (String prefix : NEGATIVE_FEEDBACK_PREFIXES) {
            if (lower.startsWith(prefix.toLowerCase(Locale.ROOT))) {
                String payload = text.substring(prefix.length()).trim();
                return new IntentResult(IntentType.FEEDBACK_NEGATIVE, payload, null, null);
            }
        }
        if (NEGATIVE_FEEDBACK_EXACT.contains(lower)) {
            return new IntentResult(IntentType.FEEDBACK_NEGATIVE, "企微端快速反馈：当前回答未解决员工问题", null, null);
        }
        if (POSITIVE_FEEDBACK.contains(lower)) {
            return new IntentResult(IntentType.FEEDBACK_POSITIVE, "", null, null);
        }

        // 4. Pure chitchat / greeting / identity / arithmetic fast-path (avoid wasting RAG + LLM tokens)
        String fastReply = com.javaee.aiservice.service.KbChatService.trySmallTalkReply(text);
        if (fastReply != null) {
            return new IntentResult(IntentType.CHITCHAT, text, null, fastReply);
        }
        String normalized = lower.replaceAll("[!！?？。.,，~～\\s]+", "");
        if (CHITCHAT.contains(normalized)) {
            return new IntentResult(IntentType.CHITCHAT, text, null,
                    "您好！我是企业知识助手，制度查询、流程标准或业务资料都可以直接问我。需要把群聊结论或文件存入知识库，发 `/help` 查看快捷指令。");
        }

        return new IntentResult(IntentType.RAG_QUERY, text, null, null);
    }

    private boolean matchesCommandPrefix(String lower, String prefix) {
        String lp = prefix.toLowerCase(Locale.ROOT);
        if (!lower.startsWith(lp)) return false;
        if (lp.endsWith("：") || lp.endsWith(":")) return true;
        if (lower.length() == lp.length()) return true;
        char next = lower.charAt(lp.length());
        return Character.isWhitespace(next) || next == ':' || next == '：' || next == '\n' || next == '\r';
    }

    private int findHeaderPipe(String body) {
        if (body == null || body.isEmpty()) return -1;
        int nl = body.indexOf('\n');
        String firstLine = nl >= 0 ? body.substring(0, nl) : body;
        int p1 = firstLine.indexOf('|');
        int p2 = firstLine.indexOf('｜');
        if (p1 > 0 && p2 > 0) return Math.min(p1, p2);
        return Math.max(p1, p2);
    }

    public static String stripMention(String raw) {
        if (raw == null) return "";
        // Remove WeCom group @mention prefix like "@小邦\u2005问题内容" (WeCom uses U+2005 four-per-em space!)
        return raw.replaceFirst("^[\\s\\u2005\\u00A0\\u3000\\u200B]*@[^\\s\\u2005\\u00A0\\u3000\\u200B]+[\\s\\u2005\\u00A0\\u3000\\u200B]*", "").trim();
    }

    public enum IntentType {
        RAG_QUERY,
        CHITCHAT,
        COMMAND,
        INGEST_DOC,
        INGEST_FAQ,
        FEEDBACK_POSITIVE,
        FEEDBACK_NEGATIVE
    }

    public record IntentResult(IntentType type, String payload, String argument, String instantReply) {}
}
