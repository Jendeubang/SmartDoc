package com.javaee.aiservice.preset;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.model.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Item 13: 场景助手预设 CRUD 接口。
 */
@RestController
@RequestMapping("/api/ai/presets")
public class AgentPresetController {

    private final AgentPresetService presetService;
    private final RequestUserContext users;

    public AgentPresetController(AgentPresetService presetService, RequestUserContext users) {
        this.presetService = presetService;
        this.users = users;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        return Result.success(presetService.listPresets());
    }

    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        Long userId = Long.valueOf(users.getRequiredUserId());
        return Result.success(presetService.createPreset(body, userId));
    }

    @PutMapping("/{id}")
    public Result<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        users.getRequiredUserId();
        return Result.success(presetService.updatePreset(id, body));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        users.getRequiredUserId();
        presetService.deletePreset(id);
        return Result.success();
    }
}
