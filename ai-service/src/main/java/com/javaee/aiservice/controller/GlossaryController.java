package com.javaee.aiservice.controller;

import com.javaee.aiservice.rag.GlossaryStoreService;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/ai/glossary")
public class GlossaryController {

    private final GlossaryStoreService glossary;
    private final RequestUserContext users;

    public GlossaryController(GlossaryStoreService glossary, RequestUserContext users) {
        this.glossary = glossary;
        this.users = users;
    }

    @GetMapping
    public Result<Map<String, Object>> list() {
        return Result.success(glossary.listTerms());
    }

    @PostMapping
    public Result<Map<String, Object>> save(@RequestBody Map<String, Object> body) {
        requireAdmin();
        Long uid = users.getCurrentUserId().map(s -> {
            try { return Long.parseLong(s); } catch (Exception e) { return null; }
        }).orElse(null);
        return Result.success(glossary.saveTerm(body, uid));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        requireAdmin();
        glossary.deleteTerm(id);
        return Result.success();
    }

    private void requireAdmin() {
        if (!users.isAdmin()) {
            throw new BusinessException(403, "仅管理员可维护术语词典");
        }
    }
}
