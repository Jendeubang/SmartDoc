package com.javaee.aiservice.faq;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/faq")
@Tag(name = "FAQ 问答专库", description = "标准问、相似问、负例问、批量导入与高置信零幻觉直出")
public class FaqLibraryController {
    private final FaqLibraryService faq;
    private final RequestUserContext users;

    public FaqLibraryController(FaqLibraryService faq, RequestUserContext users) {
        this.faq = faq;
        this.users = users;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(defaultValue = "default") String knowledgeBaseId,
                                                  @RequestParam(required = false, defaultValue = "") String keyword) {
        return Result.success(faq.list(knowledgeBaseId, keyword));
    }

    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return Result.success(faq.create(body, Long.valueOf(users.getRequiredUserId())));
    }

    @PutMapping("/{id}")
    public Result<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return Result.success(faq.update(id, body));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        faq.delete(id);
        return Result.success();
    }

    @PostMapping("/import")
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> batchImport(@RequestBody Map<String, Object> body) {
        String kbId = body.get("knowledgeBaseId") == null ? "default" : String.valueOf(body.get("knowledgeBaseId"));
        List<Map<String, Object>> items = body.get("items") instanceof List<?> list
                ? (List<Map<String, Object>>) list : List.of();
        return Result.success(faq.batchImport(kbId, items, Long.valueOf(users.getRequiredUserId())));
    }
}
