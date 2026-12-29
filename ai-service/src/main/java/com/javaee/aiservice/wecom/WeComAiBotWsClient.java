package com.javaee.aiservice.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enterprise WeChat AI Bot WebSocket Long-Connection Client (wss://openws.work.weixin.qq.com).
 *
 * Zero-domain, zero-trusted-IP, zero-ICP real-time bot bridge:
 * - Authenticates via aibot_subscribe (bot_id + secret)
 * - Maintains 30s ping heartbeat & exponential-backoff auto-reconnect
 * - Serializes per-req_id streaming replies via WeCom ACK wait (prevents dropped finish frames)
 * - Zero-latency single-frame reply for greetings/commands/feedback; live token streaming for RAG Q&A
 * - Handles text / voice / image / file / mixed / quote & AES-256-CBC media decryption
 */
@Service
public class WeComAiBotWsClient {
    private static final Logger log = LoggerFactory.getLogger(WeComAiBotWsClient.class);
    private static final String DEFAULT_WS_URL = "wss://openws.work.weixin.qq.com";
    private static final String MSG_DEDUPE_PREFIX = "wecom:aibot:msgid:";
    private static final long STREAM_PUSH_INTERVAL_MS = 450L;
    private static final long ACK_WAIT_TIMEOUT_MS = 2500L;
    private static final DateTimeFormatter CN_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private static final Pattern CD_UTF8 = Pattern.compile("filename\\*\\s*=\\s*UTF-8''([^;\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CD_PLAIN = Pattern.compile("filename\\s*=\\s*\"?([^\";]+)\"?", Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final WeComBotService botService;
    private final WeComIntentRouter intentRouter;
    private final ChatCaptureService chatCaptureService;
    private final ObjectMapper mapper;
    private final String wsUrl;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "wecom-aibot-ws-sched");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService workerPool = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "wecom-aibot-worker");
        t.setDaemon(true);
        return t;
    });

    private final Object lifecycleLock = new Object();
    private final Object sendLock = new Object();
    private final ConcurrentHashMap<String, CompletableFuture<Integer>> pendingAcks = new ConcurrentHashMap<>();
    private final AtomicLong connectionGen = new AtomicLong(0);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private final AtomicLong receivedCount = new AtomicLong(0);

    private volatile WebSocket activeSocket;
    private volatile ScheduledFuture<?> heartbeatFuture;
    private volatile ScheduledFuture<?> reconnectFuture;

    private volatile boolean desiredEnabled = false;
    private volatile String activeBotId = "";
    private volatile String activeSecret = "";
    private volatile String pendingSubscribeReqId = "";

    private volatile String state = "DISABLED";
    private volatile String lastError = "";
    private volatile Instant connectedAt;
    private volatile Instant lastHeartbeatAt;
    private volatile Instant lastMessageAt;

    public WeComAiBotWsClient(JdbcTemplate jdbc,
                              StringRedisTemplate redis,
                              WeComBotService botService,
                              WeComIntentRouter intentRouter,
                              ChatCaptureService chatCaptureService,
                              ObjectMapper mapper,
                              @Value("${wecom.aibot.ws-url:" + DEFAULT_WS_URL + "}") String wsUrl) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.botService = botService;
        this.intentRouter = intentRouter;
        this.chatCaptureService = chatCaptureService;
        this.mapper = mapper;
        this.wsUrl = (wsUrl == null || wsUrl.isBlank()) ? DEFAULT_WS_URL : wsUrl.trim();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        ensureAiBotColumns();
        scheduler.schedule(() -> {
            try {
                reconnectNow();
            } catch (Exception e) {
                log.warn("[WeComAiBotWS] 启动自动连接检查异常: {}", e.getMessage());
            }
        }, 2, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        disconnectInternal("服务关闭", "DISCONNECTED");
        scheduler.shutdownNow();
        workerPool.shutdownNow();
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> cfg = loadAiBotConfig();
        boolean cfgEnabled = asBool(cfg.get("aibot_enabled"));
        String cfgBotId = str(cfg.get("aibot_id"));
        boolean secretConfigured = !str(cfg.get("aibot_secret")).isEmpty();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfgEnabled);
        out.put("botId", cfgBotId);
        out.put("secretConfigured", secretConfigured);
        out.put("wsUrl", wsUrl);
        out.put("state", state);
        out.put("connected", "CONNECTED".equals(state));
        out.put("connectedAt", connectedAt == null ? null : CN_FMT.format(connectedAt));
        out.put("lastHeartbeatAt", lastHeartbeatAt == null ? null : CN_FMT.format(lastHeartbeatAt));
        out.put("lastMessageAt", lastMessageAt == null ? null : CN_FMT.format(lastMessageAt));
        out.put("receivedCount", receivedCount.get());
        out.put("lastError", lastError);
        return out;
    }

    public Map<String, Object> reconnectNow() {
        ensureAiBotColumns();
        Map<String, Object> cfg = loadAiBotConfig();
        boolean enabled = asBool(cfg.get("aibot_enabled"));
        String botId = str(cfg.get("aibot_id"));
        String secret = str(cfg.get("aibot_secret"));

        synchronized (lifecycleLock) {
            cancelScheduledTasks();
            failAllPendingAcks();
            closeSocketQuietly(activeSocket);
            activeSocket = null;
            reconnectAttempts.set(0);

            if (!enabled) {
                desiredEnabled = false;
                activeBotId = botId;
                activeSecret = "";
                state = "DISABLED";
                lastError = "";
                connectedAt = null;
                return getStatus();
            }
            if (botId.isEmpty() || secret.isEmpty()) {
                desiredEnabled = false;
                activeBotId = botId;
                activeSecret = "";
                state = "DISCONNECTED";
                lastError = "请先填写智能机器人的 Bot ID 与 Secret";
                connectedAt = null;
                return getStatus();
            }
            desiredEnabled = true;
            activeBotId = botId;
            activeSecret = secret;
            connectLocked();
        }
        return getStatus();
    }

    public Map<String, Object> disconnectNow() {
        disconnectInternal("管理员手动断开连接", "DISCONNECTED");
        return getStatus();
    }

    private void disconnectInternal(String reason, String targetState) {
        synchronized (lifecycleLock) {
            desiredEnabled = false;
            connectionGen.incrementAndGet();
            cancelScheduledTasks();
            failAllPendingAcks();
            closeSocketQuietly(activeSocket);
            activeSocket = null;
            state = targetState;
            connectedAt = null;
            if (reason != null && !reason.isBlank() && !"DISCONNECTED".equals(targetState)) {
                lastError = reason;
            }
        }
    }

    private void failAllPendingAcks() {
        pendingAcks.forEach((k, f) -> f.complete(-1));
        pendingAcks.clear();
    }

    private void connectLocked() {
        long gen = connectionGen.incrementAndGet();
        state = "CONNECTING";
        lastError = "";
        connectedAt = null;
        log.info("[WeComAiBotWS] 正在建立企微智能机器人长连接 (gen={}, botId={}) -> {}", gen, activeBotId, wsUrl);

        httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .buildAsync(URI.create(wsUrl), new BotSocketListener(gen))
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        if (gen != connectionGen.get()) return;
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        String msg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
                        log.warn("[WeComAiBotWS] 长连接建连失败 (gen={}): {}", gen, msg);
                        state = "ERROR";
                        lastError = "连接企微网关失败: " + msg;
                        scheduleReconnect(gen);
                        return;
                    }
                    synchronized (lifecycleLock) {
                        if (gen != connectionGen.get() || !desiredEnabled) {
                            closeSocketQuietly(ws);
                            return;
                        }
                        activeSocket = ws;
                        state = "AUTHENTICATING";
                    }
                    sendSubscribe(ws, gen);
                });
    }

    private void sendSubscribe(WebSocket ws, long gen) {
        String reqId = "sub-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        pendingSubscribeReqId = reqId;
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("cmd", "aibot_subscribe");
        frame.put("headers", Map.of("req_id", reqId));
        frame.put("body", Map.of("bot_id", activeBotId, "secret", activeSecret));
        if (!sendJson(ws, frame)) {
            if (gen == connectionGen.get()) {
                state = "ERROR";
                lastError = "发送订阅认证帧失败";
                scheduleReconnect(gen);
            }
        }
    }

    private void startHeartbeat(WebSocket ws, long gen) {
        synchronized (lifecycleLock) {
            if (heartbeatFuture != null) {
                heartbeatFuture.cancel(false);
            }
            heartbeatFuture = scheduler.scheduleAtFixedRate(() -> {
                if (gen != connectionGen.get() || activeSocket != ws || !"CONNECTED".equals(state)) {
                    return;
                }
                Map<String, Object> ping = new LinkedHashMap<>();
                ping.put("cmd", "ping");
                ping.put("headers", Map.of("req_id", "ping-" + System.currentTimeMillis()));
                if (sendJson(ws, ping)) {
                    lastHeartbeatAt = Instant.now();
                } else {
                    log.warn("[WeComAiBotWS] 心跳发送失败，触发重连 (gen={})", gen);
                    scheduleReconnect(gen);
                }
            }, 30, 30, TimeUnit.SECONDS);
        }
    }

    private void scheduleReconnect(long failedGen) {
        synchronized (lifecycleLock) {
            if (!desiredEnabled || failedGen != connectionGen.get() || "AUTH_FAILED".equals(state)) {
                return;
            }
            cancelScheduledTasks();
            failAllPendingAcks();
            closeSocketQuietly(activeSocket);
            activeSocket = null;
            int attempt = reconnectAttempts.incrementAndGet();
            long delaySec = Math.min(30L, 3L * (1L << Math.min(attempt - 1, 4)));
            log.info("[WeComAiBotWS] 将在 {} 秒后第 {} 次重连企微智能机器人长连接", delaySec, attempt);
            reconnectFuture = scheduler.schedule(() -> {
                synchronized (lifecycleLock) {
                    if (desiredEnabled && failedGen == connectionGen.get()) {
                        connectLocked();
                    }
                }
            }, delaySec, TimeUnit.SECONDS);
        }
    }

    private void cancelScheduledTasks() {
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
            heartbeatFuture = null;
        }
        if (reconnectFuture != null) {
            reconnectFuture.cancel(false);
            reconnectFuture = null;
        }
    }

    private void closeSocketQuietly(WebSocket ws) {
        if (ws == null) return;
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
        } catch (Exception ignored) {
            try {
                ws.abort();
            } catch (Exception ignored2) { }
        }
    }

    private boolean sendJson(WebSocket ws, Map<String, Object> payload) {
        if (ws == null) return false;
        try {
            String json = mapper.writeValueAsString(payload);
            synchronized (sendLock) {
                ws.sendText(json, true).get(10, TimeUnit.SECONDS);
            }
            return true;
        } catch (Exception e) {
            log.warn("[WeComAiBotWS] 发送 WebSocket 帧失败: {}", e.getMessage());
            return false;
        }
    }

    private void handleIncomingText(WebSocket ws, long gen, String rawJson) {
        if (gen != connectionGen.get()) return;
        try {
            JsonNode root = mapper.readTree(rawJson);
            String cmd = root.path("cmd").asText("");
            String reqId = root.path("headers").path("req_id").asText("");

            if (cmd.isEmpty()) {
                int errcode = root.path("errcode").asInt(0);
                String errmsg = root.path("errmsg").asText("");
                if (reqId.equals(pendingSubscribeReqId) || "AUTHENTICATING".equals(state)) {
                    if (errcode == 0) {
                        reconnectAttempts.set(0);
                        state = "CONNECTED";
                        connectedAt = Instant.now();
                        lastHeartbeatAt = Instant.now();
                        lastError = "";
                        log.info("[WeComAiBotWS] 智能机器人长连接订阅成功 (botId={})", activeBotId);
                        startHeartbeat(ws, gen);
                    } else {
                        state = "AUTH_FAILED";
                        lastError = "Bot ID 或 Secret 校验失败 (errcode=" + errcode + ", errmsg=" + errmsg + ")";
                        log.error("[WeComAiBotWS] 智能机器人订阅失败: {}", lastError);
                        closeSocketQuietly(ws);
                    }
                    return;
                }
                if (reqId.startsWith("ping-")) {
                    lastHeartbeatAt = Instant.now();
                    return;
                }
                // Resolve pending reply ACK so next stream frame for this req_id proceeds immediately
                if (!reqId.isEmpty()) {
                    CompletableFuture<Integer> ack = pendingAcks.remove(reqId);
                    if (ack != null) {
                        ack.complete(errcode);
                    }
                }
                if (errcode != 0) {
                    log.warn("[WeComAiBotWS] 收到错误回执 req_id={}, errcode={}, errmsg={}", reqId, errcode, errmsg);
                }
                return;
            }

            if ("pong".equalsIgnoreCase(cmd)) {
                lastHeartbeatAt = Instant.now();
                return;
            }

            if ("aibot_event_callback".equals(cmd)) {
                workerPool.submit(() -> handleEventCallback(ws, reqId, root.path("body")));
                return;
            }

            if ("aibot_msg_callback".equals(cmd)) {
                handleMsgCallback(ws, reqId, root.path("body"));
                return;
            }

            log.debug("[WeComAiBotWS] 忽略未处理的命令帧: cmd={}", cmd);
        } catch (Exception e) {
            log.warn("[WeComAiBotWS] 解析下行消息异常: {}", e.getMessage());
        }
    }

    private void handleEventCallback(WebSocket ws, String reqId, JsonNode body) {
        String eventType = body.path("event").path("eventtype").asText("");
        if (eventType.isEmpty()) {
            eventType = body.path("eventtype").asText("");
        }
        if ("enter_chat".equalsIgnoreCase(eventType) && !reqId.isEmpty()) {
            Map<String, Object> welcome = new LinkedHashMap<>();
            welcome.put("cmd", "aibot_respond_welcome_msg");
            welcome.put("headers", Map.of("req_id", reqId));
            welcome.put("body", Map.of(
                    "msgtype", "text",
                    "text", Map.of("content",
                            "您好！我是企业知识助手。\n"
                                    + "直接提问即可查询公司制度与业务资料；发送 `/沉淀`、`/faq` 或转发文件/图片即可存入知识库。发 `/help` 查看说明。")
            ));
            sendJson(ws, welcome);
        }
    }

    private void handleMsgCallback(WebSocket ws, String reqId, JsonNode body) {
        if (reqId.isEmpty() || body == null || body.isMissingNode()) return;
        String msgId = body.path("msgid").asText("");
        if (!msgId.isEmpty() && isDuplicate(msgId)) {
            return;
        }
        receivedCount.incrementAndGet();
        lastMessageAt = Instant.now();

        String userId = body.path("from").path("userid").asText("").trim();
        String chatId = body.path("chatid").asText("").trim();
        if (chatId.isEmpty()) chatId = body.path("chat_id").asText("").trim();
        if (chatId.isEmpty()) chatId = "direct";
        String msgType = body.path("msgtype").asText("text").trim().toLowerCase(Locale.ROOT);
        String streamId = "s-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        final String finalChatId = chatId;
        final long startMs = System.currentTimeMillis();

        // Always execute on workerPool so the WebSocket reader thread never blocks waiting for ACKs!
        workerPool.submit(() -> {
            try {
                // 自动采集到「群聊沉淀」流水线（自动登记群策略 + 增量维护日/周/月幂等归档）
                captureIncomingMessageSafe(finalChatId, msgId, userId, msgType, body);

                if (userId.isEmpty()) {
                    sendStreamFrameAndAwaitAck(ws, reqId, streamId, "未能识别当前企微用户身份，请重试。", true);
                    return;
                }

                // Fast-path detection: greetings, /help, /kbs, /clear, feedback reply in ONE single frame (<30ms)
                boolean fastPath = isFastPathMessage(msgType, body);
                if (!fastPath) {
                    String thinkingHint = ("file".equals(msgType) || "image".equals(msgType))
                            ? "正在接收并解析文件，自动存入知识库…"
                            : "正在查阅公司资料…";
                    sendStreamFrameAndAwaitAck(ws, reqId, streamId, thinkingHint, false);
                }

                final AtomicLong lastPushMs = new AtomicLong(System.currentTimeMillis());
                Consumer<String> onPartial = fastPath ? null : (cumulative -> {
                    if (cumulative == null || cumulative.isBlank()) return;
                    long now = System.currentTimeMillis();
                    if (now - lastPushMs.get() >= STREAM_PUSH_INTERVAL_MS) {
                        lastPushMs.set(now);
                        sendStreamFrameAndAwaitAck(ws, reqId, streamId, cumulative, false);
                    }
                });

                String reply = dispatchMessage(userId, finalChatId, msgType, body, onPartial);
                if (reply == null || reply.isBlank()) {
                    reply = "已完成处理。";
                }
                sendStreamFrameAndAwaitAck(ws, reqId, streamId, reply, true);
                log.info("[WeComAiBotWS] 回复完成 user={}, msgType={}, fastPath={}, duration={}ms",
                        userId, msgType, fastPath, System.currentTimeMillis() - startMs);
            } catch (Exception e) {
                log.error("[WeComAiBotWS] 处理消息异常 user={}, msgType={}, err={}", userId, msgType, e.getMessage());
                sendStreamFrameAndAwaitAck(ws, reqId, streamId,
                        "处理消息时出现异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                        true);
            }
        });
    }

    private void captureIncomingMessageSafe(String chatId, String msgId, String userId, String msgType, JsonNode body) {
        if (chatCaptureService == null) return;
        try {
            StringBuilder text = new StringBuilder();
            if ("text".equals(msgType)) {
                text.append(body.path("text").path("content").asText(""));
            } else if ("voice".equals(msgType)) {
                text.append(body.path("voice").path("content").asText(""));
            } else if ("file".equals(msgType)) {
                String fn = body.path("file").path("filename").asText(body.path("file").path("name").asText("群文件"));
                text.append("[转发文件] ").append(fn);
            } else if ("image".equals(msgType)) {
                text.append("[转发图片]");
            } else if ("mixed".equals(msgType)) {
                JsonNode items = body.path("mixed").path("msg_item");
                if (items.isArray()) {
                    for (JsonNode item : items) {
                        if ("text".equalsIgnoreCase(item.path("msgtype").asText(""))) {
                            if (text.length() > 0) text.append("\n");
                            text.append(item.path("text").path("content").asText(""));
                        }
                    }
                }
            }
            JsonNode quote = body.path("quote");
            if (quote != null && !quote.isMissingNode() && !quote.isNull()
                    && "text".equalsIgnoreCase(quote.path("msgtype").asText(""))) {
                String qt = quote.path("text").path("content").asText("").trim();
                if (!qt.isEmpty()) {
                    text.append("\n[引用消息] ").append(qt);
                }
            }
            if (text.length() > 0) {
                String groupName = body.path("chatname").asText("").trim();
                if (groupName.isEmpty()) groupName = body.path("chat_name").asText("").trim();
                if (groupName.isEmpty()) groupName = body.path("group_name").asText("").trim();
                if (groupName.isEmpty()) groupName = body.path("chat").path("name").asText("").trim();
                chatCaptureService.recordIncomingWeComMessage(
                        chatId, msgId, userId, msgType, text.toString(),
                        groupName.isEmpty() ? null : groupName);
            }
        } catch (Exception ignored) { }
    }

    private boolean isFastPathMessage(String msgType, JsonNode body) {
        if (!"text".equals(msgType) && !"voice".equals(msgType)) {
            return false;
        }
        JsonNode quote = body.path("quote");
        if (quote != null && !quote.isMissingNode() && !quote.isNull()) {
            return false;
        }
        String raw = "voice".equals(msgType)
                ? body.path("voice").path("content").asText("")
                : body.path("text").path("content").asText("");
        WeComIntentRouter.IntentResult intent = intentRouter.classify(raw);
        return intent.type() == WeComIntentRouter.IntentType.CHITCHAT
                || intent.type() == WeComIntentRouter.IntentType.COMMAND
                || intent.type() == WeComIntentRouter.IntentType.FEEDBACK_POSITIVE
                || intent.type() == WeComIntentRouter.IntentType.FEEDBACK_NEGATIVE;
    }

    private String dispatchMessage(String userId, String chatId, String msgType, JsonNode body,
                                   Consumer<String> onPartial) throws Exception {
        JsonNode quote = body.path("quote");

        if ("text".equals(msgType) || "voice".equals(msgType)) {
            String text = "voice".equals(msgType)
                    ? body.path("voice").path("content").asText("")
                    : body.path("text").path("content").asText("");
            text = WeComIntentRouter.stripMention(text);

            if (quote != null && !quote.isMissingNode() && !quote.isNull()) {
                String qType = quote.path("msgtype").asText("").toLowerCase(Locale.ROOT);
                if ("text".equals(qType)) {
                    String qText = quote.path("text").path("content").asText("").trim();
                    if (!qText.isEmpty()) {
                        String lower = text.toLowerCase(Locale.ROOT);
                        if (lower.startsWith("/沉淀") || lower.startsWith("/收录")
                                || lower.startsWith("/入库") || lower.startsWith("/save")
                                || lower.startsWith("沉淀:") || lower.startsWith("沉淀：")) {
                            text = text + "\n" + qText;
                        } else {
                            text = "【引用群聊内容】\n" + qText + "\n\n【提问】\n" + text;
                        }
                    }
                } else if (("file".equals(qType) || "image".equals(qType))
                        && (text.contains("沉淀") || text.contains("入库") || text.contains("收录"))) {
                    return ingestEncryptedMediaNode(userId, chatId, qType, quote.path(qType));
                }
            }

            Map<String, Object> res = botService.processMessageStreaming(userId, chatId, text, null, false, onPartial);
            return String.valueOf(res.getOrDefault("reply", "已完成处理。"));
        }

        if ("image".equals(msgType) || "file".equals(msgType)) {
            return ingestEncryptedMediaNode(userId, chatId, msgType, body.path(msgType));
        }

        if ("mixed".equals(msgType)) {
            JsonNode items = body.path("mixed").path("msg_item");
            List<String> replies = new ArrayList<>();
            StringBuilder textBuf = new StringBuilder();
            if (items.isArray()) {
                for (JsonNode item : items) {
                    String iType = item.path("msgtype").asText("").toLowerCase(Locale.ROOT);
                    if ("text".equals(iType)) {
                        String t = item.path("text").path("content").asText("").trim();
                        if (!t.isEmpty()) {
                            if (textBuf.length() > 0) textBuf.append("\n");
                            textBuf.append(t);
                        }
                    } else if ("image".equals(iType) || "file".equals(iType)) {
                        replies.add(ingestEncryptedMediaNode(userId, chatId, iType, item.path(iType)));
                    }
                }
            }
            String cleaned = WeComIntentRouter.stripMention(textBuf.toString());
            if (!cleaned.isEmpty() && (replies.isEmpty() || cleaned.length() >= 4)) {
                Map<String, Object> res = botService.processMessageStreaming(userId, chatId, cleaned, null, false, onPartial);
                Object r = res.get("reply");
                if (r != null && !String.valueOf(r).isBlank()) {
                    replies.add(String.valueOf(r));
                }
            }
            return replies.isEmpty() ? "未检测到可处理的文本或附件内容。" : String.join("\n\n---\n\n", replies);
        }

        return "暂不支持该消息类型（" + msgType + "），请发送文字、语音、图片或文件。";
    }

    private String ingestEncryptedMediaNode(String userId, String chatId, String msgType, JsonNode mediaNode) throws Exception {
        String url = mediaNode.path("url").asText("").trim();
        String aesKey = mediaNode.path("aeskey").asText("").trim();
        String hintName = mediaNode.path("filename").asText("").trim();
        if (hintName.isEmpty()) hintName = mediaNode.path("name").asText("").trim();
        if (url.isEmpty()) {
            return "未能获取到企业微信附件下载地址，请重新发送该文件或图片。";
        }
        DownloadedMedia downloaded = downloadAndDecrypt(url, aesKey, msgType, hintName);
        Map<String, Object> res = botService.processUploadedFile(
                userId, chatId, null, downloaded.fileName(), downloaded.contentType(), downloaded.bytes(), false);
        return String.valueOf(res.getOrDefault("reply", "文件已处理完成。"));
    }

    private DownloadedMedia downloadAndDecrypt(String url, String aesKey, String msgType, String hintName) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("下载企微附件失败 (HTTP " + resp.statusCode() + ")");
        }
        byte[] raw = resp.body();
        byte[] plain = (aesKey != null && !aesKey.isBlank()) ? decryptMediaAes(raw, aesKey) : raw;
        String contentType = resp.headers().firstValue("Content-Type").orElse("application/octet-stream");
        String disposition = resp.headers().firstValue("Content-Disposition").orElse("");
        String fileName = resolveFileName(hintName, disposition, contentType, msgType);
        if ("image".equals(msgType) && contentType.contains("octet-stream")) {
            contentType = detectImageMime(plain, fileName);
        }
        return new DownloadedMedia(fileName, contentType, plain);
    }

    private byte[] decryptMediaAes(byte[] cipherBytes, String aesKeyBase64) throws Exception {
        String trimmed = aesKeyBase64.trim();
        if (trimmed.length() == 43) {
            trimmed = trimmed + "=";
        }
        byte[] key = Base64.getDecoder().decode(trimmed);
        byte[] iv = Arrays.copyOfRange(key, 0, 16);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] decrypted = cipher.doFinal(cipherBytes);
        return pkcs7Unpad(decrypted);
    }

    private byte[] pkcs7Unpad(byte[] data) {
        if (data == null || data.length == 0) return data;
        int pad = data[data.length - 1] & 0xFF;
        if (pad < 1 || pad > 32 || pad > data.length) {
            return data;
        }
        for (int i = data.length - pad; i < data.length; i++) {
            if ((data[i] & 0xFF) != pad) {
                return data;
            }
        }
        return Arrays.copyOfRange(data, 0, data.length - pad);
    }

    private String resolveFileName(String hintName, String disposition, String contentType, String msgType) {
        if (hintName != null && !hintName.isBlank()) return hintName;
        if (disposition != null && !disposition.isBlank()) {
            Matcher m1 = CD_UTF8.matcher(disposition);
            if (m1.find()) {
                try {
                    return URLDecoder.decode(m1.group(1), StandardCharsets.UTF_8);
                } catch (Exception ignored) { }
            }
            Matcher m2 = CD_PLAIN.matcher(disposition);
            if (m2.find()) {
                return m2.group(1).trim();
            }
        }
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        String ext = "image".equals(msgType) ? ".jpg" : ".bin";
        if (ct.contains("png")) ext = ".png";
        else if (ct.contains("jpeg") || ct.contains("jpg")) ext = ".jpg";
        else if (ct.contains("webp")) ext = ".webp";
        else if (ct.contains("pdf")) ext = ".pdf";
        else if (ct.contains("wordprocessingml")) ext = ".docx";
        else if (ct.contains("msword")) ext = ".doc";
        else if (ct.contains("markdown")) ext = ".md";
        else if (ct.contains("text/plain")) ext = ".txt";
        return ("image".equals(msgType) ? "企微图片_" : "企微文件_") + System.currentTimeMillis() + ext;
    }

    private String detectImageMime(byte[] bytes, String fileName) {
        if (bytes != null && bytes.length >= 4) {
            if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
                return "image/png";
            }
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
                return "image/jpeg";
            }
        }
        if (fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".png")) return "image/png";
        return "image/jpeg";
    }

    /**
     * Sends an aibot_respond_msg stream frame and waits for WeCom's ACK for this req_id before returning.
     * Official WeCom WebSocket protocol requires serializing frames that share the same req_id; sending
     * a second frame before the first is ACKed causes WeCom to drop the second frame!
     */
    private void sendStreamFrameAndAwaitAck(WebSocket ws, String reqId, String streamId, String content, boolean finish) {
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("id", streamId);
        stream.put("finish", finish);
        stream.put("content", content == null ? "" : content);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msgtype", "stream");
        body.put("stream", stream);

        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("cmd", "aibot_respond_msg");
        frame.put("headers", Map.of("req_id", reqId));
        frame.put("body", body);

        CompletableFuture<Integer> ackFuture = new CompletableFuture<>();
        pendingAcks.put(reqId, ackFuture);
        try {
            if (!sendJson(ws, frame)) {
                pendingAcks.remove(reqId, ackFuture);
                return;
            }
            ackFuture.get(ACK_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            pendingAcks.remove(reqId, ackFuture);
        }
    }

    private boolean isDuplicate(String msgId) {
        try {
            Boolean set = redis.opsForValue().setIfAbsent(MSG_DEDUPE_PREFIX + msgId, "1", Duration.ofMinutes(10));
            return Boolean.FALSE.equals(set);
        } catch (Exception ignored) {
            return false;
        }
    }

    private void ensureAiBotColumns() {
        ensureColumn("aibot_enabled", "ALTER TABLE wecom_config ADD COLUMN aibot_enabled TINYINT(1) NOT NULL DEFAULT 0");
        ensureColumn("aibot_id", "ALTER TABLE wecom_config ADD COLUMN aibot_id VARCHAR(128) NULL");
        ensureColumn("aibot_secret", "ALTER TABLE wecom_config ADD COLUMN aibot_secret VARCHAR(255) NULL");
    }

    private void ensureColumn(String column, String alterSql) {
        try {
            Integer exists = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wecom_config' AND COLUMN_NAME = ?
                    """, Integer.class, column);
            if (exists == null || exists == 0) {
                jdbc.execute(alterSql);
            }
        } catch (Exception ignored) { }
    }

    private Map<String, Object> loadAiBotConfig() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT aibot_enabled, aibot_id, aibot_secret FROM wecom_config WHERE id = 1");
            if (!rows.isEmpty()) return rows.get(0);
        } catch (Exception ignored) { }
        return Map.of();
    }

    private boolean asBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        return "1".equals(s) || "true".equals(s);
    }

    private String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private record DownloadedMedia(String fileName, String contentType, byte[] bytes) {}

    private class BotSocketListener implements WebSocket.Listener {
        private final long gen;
        private final StringBuilder textBuffer = new StringBuilder();

        BotSocketListener(long gen) {
            this.gen = gen;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            textBuffer.append(data);
            if (last) {
                String payload = textBuffer.toString();
                textBuffer.setLength(0);
                handleIncomingText(webSocket, gen, payload);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            webSocket.sendPong(message);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (gen == connectionGen.get()) {
                log.warn("[WeComAiBotWS] 长连接被关闭 (gen={}, code={}, reason={})", gen, statusCode, reason);
                failAllPendingAcks();
                if (!"AUTH_FAILED".equals(state)) {
                    state = "DISCONNECTED";
                    if (reason != null && !reason.isBlank()) {
                        lastError = "连接已断开 (" + statusCode + "): " + reason;
                    }
                    scheduleReconnect(gen);
                }
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (gen == connectionGen.get()) {
                String msg = error != null && error.getMessage() != null ? error.getMessage() : "网络异常";
                log.warn("[WeComAiBotWS] 长连接通信异常 (gen={}): {}", gen, msg);
                failAllPendingAcks();
                if (!"AUTH_FAILED".equals(state)) {
                    state = "ERROR";
                    lastError = "长连接通信异常: " + msg;
                    scheduleReconnect(gen);
                }
            }
        }
    }
}
