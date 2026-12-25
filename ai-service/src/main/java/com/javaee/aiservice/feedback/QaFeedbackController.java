package com.javaee.aiservice.feedback;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/feedback")
public class QaFeedbackController {
    private final QaFeedbackService service;
    private final RequestUserContext users;

    public QaFeedbackController(QaFeedbackService service, RequestUserContext users) {
        this.service = service;
        this.users = users;
    }

    @PostMapping
    public Result<Map<String, Object>> submit(@RequestBody Map<String, Object> body) {
        return Result.success(service.submit(body, Long.valueOf(users.getRequiredUserId())));
    }

    @GetMapping("/summary")
    public Result<Map<String, Object>> summary(@RequestParam(defaultValue = "30") int days) {
        requireAdmin();
        return Result.success(service.summary(days));
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) String status,
                                                  @RequestParam(required = false) String rating,
                                                  @RequestParam(required = false) String kbId,
                                                  @RequestParam(defaultValue = "100") int limit) {
        requireAdmin();
        return Result.success(service.list(status, rating, kbId, limit));
    }

    @PutMapping("/{id}")
    public Result<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        requireAdmin();
        return Result.success(service.update(id, body, Long.valueOf(users.getRequiredUserId())));
    }

    @PostMapping("/{id}/promote-faq")
    public Result<Map<String, Object>> promoteFaq(@PathVariable String id, @RequestBody Map<String, Object> body) {
        requireAdmin();
        return Result.success(service.promoteToFaq(id, body, Long.valueOf(users.getRequiredUserId())));
    }

    private void requireAdmin() {
        if (!users.isAdmin()) throw new SecurityException("问答盲区管理仅管理员可操作");
    }
}
