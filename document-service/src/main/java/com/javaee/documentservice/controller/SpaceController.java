package com.javaee.documentservice.controller;

import com.javaee.common.model.Result;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.SpaceService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/spaces")
@Tag(name = "企业空间与邀请管理", description = "基于 InfoHub 4 张空间表模型的企业空间、成员角色、邀请链接、审批与知识库挂载")
public class SpaceController {
    private final SpaceService spaces;
    private final RequestUserContext users;
    private final AuditService audit;

    public SpaceController(SpaceService spaces, RequestUserContext users, AuditService audit) {
        this.spaces = spaces;
        this.users = users;
        this.audit = audit;
    }

    /** Public endpoint for /register?invite=<code> to verify & display target enterprise space info. */
    @GetMapping("/invite/{code}")
    public Result<Map<String, Object>> previewInvite(@PathVariable String code) {
        return Result.success(spaces.previewInviteCode(code));
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        return Result.success(spaces.listSpaces(users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        Map<String, Object> created = spaces.createSpace(body, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_CREATE", "kb_space", String.valueOf(created.get("id")), Map.of("name", created.get("name")));
        return Result.success(created);
    }

    @PutMapping("/{id}")
    public Result<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> updated = spaces.updateSpace(id, body, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_UPDATE", "kb_space", id, Map.of("name", updated.get("name")));
        return Result.success(updated);
    }

    @PostMapping("/{id}/invite-code/regenerate")
    public Result<Map<String, Object>> regenerateInvite(@PathVariable String id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        Integer days = body != null && body.get("validityDays") instanceof Number n ? n.intValue() : null;
        Map<String, Object> res = spaces.regenerateInviteCode(id, days, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_INVITE_ROTATE", "kb_space", id, Map.of("validityDays", res.get("validityDays")));
        return Result.success(res);
    }

    @GetMapping("/{id}/members")
    public Result<List<Map<String, Object>>> members(@PathVariable String id) {
        return Result.success(spaces.listMembers(id, users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping("/{id}/members")
    public Result<Void> addMember(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Long targetUserId = Long.valueOf(String.valueOf(body.get("userId")));
        String role = body.get("role") == null ? "viewer" : String.valueOf(body.get("role"));
        spaces.upsertMember(id, targetUserId, role, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_MEMBER_UPSERT", "kb_space", id, Map.of("userId", targetUserId, "role", role));
        return Result.success();
    }

    @DeleteMapping("/{id}/members/{targetUserId}")
    public Result<Void> removeMember(@PathVariable String id, @PathVariable Long targetUserId) {
        spaces.removeMember(id, targetUserId, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_MEMBER_REMOVE", "kb_space", id, Map.of("userId", targetUserId));
        return Result.success();
    }

    @GetMapping("/{id}/knowledge-bases")
    public Result<List<Map<String, Object>>> sharedKnowledgeBases(@PathVariable String id) {
        return Result.success(spaces.listSharedKnowledgeBases(id, users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping("/{id}/knowledge-bases")
    public Result<Map<String, Object>> shareKb(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String kbId = String.valueOf(body.get("knowledgeBaseId"));
        String permission = body.get("permission") == null ? "viewer" : String.valueOf(body.get("permission"));
        Map<String, Object> res = spaces.shareKnowledgeBase(id, kbId, permission, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_KB_SHARE", "kb_space", id, res);
        return Result.success(res);
    }

    @DeleteMapping("/{id}/knowledge-bases/{kbId}")
    public Result<Void> unshareKb(@PathVariable String id, @PathVariable String kbId) {
        spaces.unshareKnowledgeBase(id, kbId, users.getRequiredUserId(), users.isAdmin());
        audit.log("SPACE_KB_UNSHARE", "kb_space", id, Map.of("knowledgeBaseId", kbId));
        return Result.success();
    }

    @GetMapping("/{id}/join-requests")
    public Result<List<Map<String, Object>>> joinRequests(@PathVariable String id) {
        return Result.success(spaces.listJoinRequests(id, users.getRequiredUserId(), users.isAdmin()));
    }

    @PostMapping("/{id}/join-requests/{requestId}/review")
    public Result<Map<String, Object>> reviewJoinRequest(@PathVariable String id,
                                                         @PathVariable String requestId,
                                                         @RequestBody Map<String, Object> body) {
        boolean approve = Boolean.TRUE.equals(body.get("approve"));
        String role = body.get("role") == null ? null : String.valueOf(body.get("role"));
        String message = body.get("reviewMessage") == null ? null : String.valueOf(body.get("reviewMessage"));
        Map<String, Object> res = spaces.reviewJoinRequest(id, requestId, approve, role, message,
                users.getRequiredUserId(), users.isAdmin());
        audit.log(approve ? "SPACE_JOIN_APPROVE" : "SPACE_JOIN_REJECT", "kb_space", id, res);
        return Result.success(res);
    }
}
