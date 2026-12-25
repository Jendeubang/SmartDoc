package com.javaee.aiservice.wecom;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/chat-capture")
public class ChatCaptureController {
    private final ChatCaptureService captureService;
    private final RequestUserContext users;

    public ChatCaptureController(ChatCaptureService captureService, RequestUserContext users) {
        this.captureService = captureService;
        this.users = users;
    }

    // ---------- Tab 1: 日/周/月自动归档 ----------

    @GetMapping("/archives")
    public Result<List<Map<String, Object>>> listArchives(
            @RequestParam(value = "chatId", required = false) String chatId,
            @RequestParam(value = "periodType", required = false) String periodType) {
        return Result.success(captureService.listArchives(chatId, periodType));
    }

    @GetMapping("/archives/{id}")
    public Result<Map<String, Object>> archiveDetail(@PathVariable("id") String id) {
        return Result.success(captureService.getArchiveDetail(id));
    }

    @PostMapping("/archives/refresh")
    public Result<Map<String, Object>> refreshArchives(@RequestBody(required = false) Map<String, Object> body) {
        String chatId = body == null || body.get("chatId") == null ? null : String.valueOf(body.get("chatId"));
        String periodType = body == null || body.get("periodType") == null ? null : String.valueOf(body.get("periodType"));
        return Result.success(captureService.refreshArchivesForGroup(chatId, periodType, currentUserIdOrNull()));
    }

    // ---------- Tab 2: 候选采集与审核 ----------

    @GetMapping("/candidates")
    public Result<List<Map<String, Object>>> listCandidates(
            @RequestParam(value = "chatId", required = false) String chatId,
            @RequestParam(value = "status", required = false) String status) {
        return Result.success(captureService.listCandidates(chatId, status));
    }

    @PostMapping("/candidates/import")
    public Result<Map<String, Object>> importTranscript(@RequestBody Map<String, Object> body) {
        return Result.success(captureService.importChatTranscript(body, currentUserIdOrNull()));
    }

    @PostMapping("/candidates/trigger")
    public Result<Map<String, Object>> triggerCapture(@RequestBody(required = false) Map<String, Object> body) {
        return Result.success(captureService.triggerManualCapture(body, currentUserIdOrNull()));
    }

    @PostMapping("/candidates/{id}/approve")
    public Result<Map<String, Object>> approveCandidate(@PathVariable("id") String id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        String kbId = body == null || body.get("targetKbId") == null ? null : String.valueOf(body.get("targetKbId"));
        return Result.success(captureService.approveCandidate(id, kbId, currentUserIdOrNull()));
    }

    @PostMapping("/candidates/{id}/ignore")
    public Result<Map<String, Object>> ignoreCandidate(@PathVariable("id") String id) {
        return Result.success(captureService.ignoreCandidate(id));
    }

    // ---------- Tab 4: 群聊图片与文件自动分拣沉淀 ----------

    @GetMapping("/attachments")
    public Result<List<Map<String, Object>>> listAttachments(
            @RequestParam(value = "chatId", required = false) String chatId,
            @RequestParam(value = "mediaType", required = false) String mediaType,
            @RequestParam(value = "status", required = false) String status) {
        return Result.success(captureService.listAttachments(chatId, mediaType, status));
    }

    @PostMapping("/attachments/upload")
    public Result<Map<String, Object>> uploadAttachment(
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file,
            @RequestParam("chatId") String chatId,
            @RequestParam(value = "mediaType", required = false) String mediaType,
            @RequestParam(value = "targetKbId", required = false) String targetKbId) throws java.io.IOException {
        Long uid = currentUserIdOrNull();
        String role = users.isAdmin() ? "ADMIN" : "USER";
        String mType = (mediaType == null || mediaType.isBlank()) ? null : mediaType.trim();
        return Result.success(captureService.saveGroupAttachment(
                uid, role, users.getCurrentUserId().orElse("admin"),
                chatId, null, mType, file.getOriginalFilename(), file.getContentType(), file.getBytes(), targetKbId));
    }

    // ---------- Tab 3: 群沉淀策略配置 ----------

    @GetMapping("/policies")
    public Result<List<Map<String, Object>>> listPolicies() {
        return Result.success(captureService.listPolicies());
    }

    @PostMapping("/policies")
    public Result<Map<String, Object>> savePolicy(@RequestBody Map<String, Object> body) {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可配置群沉淀策略");
        return Result.success(captureService.savePolicy(body));
    }

    @DeleteMapping("/policies/{chatId}")
    public Result<Void> deletePolicy(@PathVariable("chatId") String chatId) {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可删除群沉淀策略");
        captureService.deletePolicy(chatId);
        return Result.success();
    }

    private Long currentUserIdOrNull() {
        return users.getCurrentUserId().map(s -> {
            try { return Long.parseLong(s); } catch (Exception e) { return null; }
        }).orElse(null);
    }
}
