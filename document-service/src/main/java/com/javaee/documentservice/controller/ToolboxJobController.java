package com.javaee.documentservice.controller;

import com.javaee.common.model.Result;
import com.javaee.documentservice.dto.ToolboxJobRequest;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.ToolboxJobService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/documents/toolbox")
public class ToolboxJobController {
    private final ToolboxJobService jobs; private final RequestUserContext users;
    public ToolboxJobController(ToolboxJobService jobs, RequestUserContext users) { this.jobs = jobs; this.users = users; }
    @PostMapping("/jobs") public Result<Map<String, Object>> submit(@RequestBody ToolboxJobRequest request) { return Result.success(jobs.submit(request, users.getRequiredUserId())); }
    @GetMapping("/jobs") public Result<List<Map<String, Object>>> list() { return Result.success(jobs.list(users.getRequiredUserId())); }
    @PostMapping("/jobs/{jobId}/retry") public Result<Map<String, Object>> retry(@PathVariable String jobId) { return Result.success(jobs.retry(jobId, users.getRequiredUserId())); }
    @GetMapping("/jobs/{jobId}") public Result<Map<String, Object>> status(@PathVariable String jobId) { return Result.success(jobs.snapshot(jobId, users.getRequiredUserId())); }
    @GetMapping("/jobs/{jobId}/download") public ResponseEntity<byte[]> download(@PathVariable String jobId) { Map<String, Object> job = jobs.snapshot(jobId, users.getRequiredUserId()); return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=" + job.get("fileName")).header("Content-Type", String.valueOf(job.get("contentType"))).body(jobs.output(jobId, users.getRequiredUserId())); }

    @PostMapping("/export")
    public ResponseEntity<byte[]> export(@RequestBody Map<String, String> body) throws Exception {
        users.getRequiredUserId();
        String title = body.getOrDefault("title", "SmartDoc文档");
        String content = body.getOrDefault("content", "");
        String format = body.getOrDefault("format", "docx").toLowerCase();
        byte[] fileBytes = jobs.exportContent(title, content, format);
        String safeName = title.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (safeName.isBlank()) safeName = "SmartDoc";
        String ext = "pdf".equals(format) ? ".pdf" : ".docx";
        String fileName = safeName.toLowerCase().endsWith(ext) ? safeName : safeName + ext;
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        String contentType = "pdf".equals(format)
                ? "application/pdf"
                : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"export" + ext + "\"; filename*=UTF-8''" + encoded)
                .header("Content-Type", contentType)
                .body(fileBytes);
    }
}
