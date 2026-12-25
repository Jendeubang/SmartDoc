package com.javaee.aiservice.wecom;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/ai/wecom")
public class WeComBotController {
    private final WeComBotService bot;
    private final WeComAiBotWsClient aiBotWsClient;
    private final RequestUserContext users;

    public WeComBotController(WeComBotService bot, WeComAiBotWsClient aiBotWsClient, RequestUserContext users) {
        this.bot = bot;
        this.aiBotWsClient = aiBotWsClient;
        this.users = users;
    }

    /**
     * WeCom AI Bot WebSocket Long-Connection status & control (no domain or trusted IP required).
     */
    @GetMapping("/aibot/status")
    public Result<Map<String, Object>> aiBotStatus() {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可查看智能机器人长连接状态");
        return Result.success(aiBotWsClient.getStatus());
    }

    @PostMapping("/aibot/reconnect")
    public Result<Map<String, Object>> aiBotReconnect() {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可控制智能机器人长连接");
        return Result.success(aiBotWsClient.reconnectNow());
    }

    @PostMapping("/aibot/disconnect")
    public Result<Map<String, Object>> aiBotDisconnect() {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可断开智能机器人长连接");
        return Result.success(aiBotWsClient.disconnectNow());
    }

    /**
     * WeCom callback URL verification endpoint (returns plaintext echostr after SHA-1 & AES check).
     */
    @GetMapping(value = "/callback", produces = MediaType.TEXT_PLAIN_VALUE)
    public String verify(@RequestParam("msg_signature") String msgSignature,
                         @RequestParam("timestamp") String timestamp,
                         @RequestParam("nonce") String nonce,
                         @RequestParam("echostr") String echoStr) {
        return bot.verifyCallbackUrl(msgSignature, timestamp, nonce, echoStr);
    }

    /**
     * WeCom encrypted callback message endpoint (returns "success" immediately and replies asynchronously).
     */
    @PostMapping(value = "/callback", consumes = {MediaType.APPLICATION_XML_VALUE, MediaType.TEXT_XML_VALUE, MediaType.TEXT_PLAIN_VALUE, MediaType.ALL_VALUE},
            produces = MediaType.TEXT_PLAIN_VALUE)
    public String receive(@RequestParam("msg_signature") String msgSignature,
                          @RequestParam("timestamp") String timestamp,
                          @RequestParam("nonce") String nonce,
                          @RequestBody String xmlBody) {
        return bot.handleEncryptedCallback(msgSignature, timestamp, nonce, xmlBody);
    }

    /**
     * Admin simulator: test WeCom employee Q&A, offboarding 403 block, intent routing, and feedback commands locally.
     */
    @PostMapping("/bot/simulate")
    public Result<Map<String, Object>> simulate(@RequestBody Map<String, Object> body) {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可执行企微机器人仿真测试");
        String wecomUserId = body.get("wecomUserId") == null ? "" : String.valueOf(body.get("wecomUserId")).trim();
        String chatId = body.get("chatId") == null ? "direct" : String.valueOf(body.get("chatId")).trim();
        String message = body.get("message") == null ? "" : String.valueOf(body.get("message")).trim();
        String kbId = body.get("knowledgeBaseId") == null ? null : String.valueOf(body.get("knowledgeBaseId")).trim();
        boolean sendToWeCom = Boolean.TRUE.equals(body.get("sendToWeCom"));
        return Result.success(bot.processMessage(wecomUserId, chatId, message, kbId, sendToWeCom));
    }

    /**
     * Admin simulator: test WeCom forwarded file/image automatic ingestion (upload -> parse/OCR -> RAG index).
     */
    @PostMapping(value = "/bot/simulate-file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, Object>> simulateFile(@RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                                    @RequestParam("wecomUserId") String wecomUserId,
                                                    @RequestParam(value = "knowledgeBaseId", required = false) String kbId,
                                                    @RequestParam(value = "sendToWeCom", defaultValue = "false") boolean sendToWeCom) throws Exception {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可执行企微文件转发仿真测试");
        return Result.success(bot.processUploadedFile(
                wecomUserId.trim(), "direct", kbId,
                file.getOriginalFilename(), file.getContentType(), file.getBytes(), sendToWeCom));
    }
}
