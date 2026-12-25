package com.javaee.aiservice.controller;

import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.KbChatService;
import com.javaee.common.model.Result;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/kb-chat")
public class KbChatController {
    private final KbChatService chat;
    private final RequestUserContext users;

    public KbChatController(KbChatService chat, RequestUserContext users) {
        this.chat = chat;
        this.users = users;
    }

    @GetMapping("/conversations")
    public Result<List<Map<String, Object>>> conversations() {
        return Result.success(chat.listConversations(Long.valueOf(users.getRequiredUserId())));
    }

    @PostMapping("/conversations")
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return Result.success(chat.createConversation(Long.valueOf(users.getRequiredUserId()), body));
    }

    @GetMapping("/conversations/{id}/messages")
    public Result<List<Map<String, Object>>> messages(@PathVariable String id) {
        return Result.success(chat.messages(id, Long.valueOf(users.getRequiredUserId())));
    }

    @DeleteMapping("/conversations/{id}")
    public Result<Void> delete(@PathVariable String id) {
        chat.deleteConversation(id, Long.valueOf(users.getRequiredUserId()));
        return Result.success();
    }

    @PostMapping("/ask")
    public Result<Map<String, Object>> ask(@RequestBody Map<String, Object> body) {
        return Result.success(chat.ask(body, Long.valueOf(users.getRequiredUserId())));
    }

    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter askStream(@RequestBody Map<String, Object> body) {
        return chat.askStream(body, Long.valueOf(users.getRequiredUserId()));
    }
}
