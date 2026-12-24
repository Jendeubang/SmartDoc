package com.javaee.documentservice.controller;

import com.javaee.common.model.Result;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/audit")
public class AuditController {
    private final AuditService audit;
    private final RequestUserContext users;

    public AuditController(AuditService audit, RequestUserContext users) {
        this.audit = audit;
        this.users = users;
    }

    @GetMapping("/logs")
    public Result<Map<String, Object>> logs(@RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) String action,
                                            @RequestParam(required = false) String outcome,
                                            @RequestParam(required = false) String from,
                                            @RequestParam(required = false) String to,
                                            @RequestParam(defaultValue = "1") int page,
                                            @RequestParam(defaultValue = "20") int size) {
        if (!users.isAdmin()) throw new SecurityException("审计日志仅管理员可查看");
        return Result.success(audit.page(keyword, action, outcome, from, to, page, size));
    }
}
