package com.javaee.documentservice.service;

import com.javaee.common.config.security.InternalServiceTokenProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Non-blocking async bridge that notifies ai-service's WeComNotifyService whenever a
 * controlled document transitions state (submit_review / approve / reject / expire / deactivate).
 */
@Component
public class GovernanceWeComNotifier {
    private static final Logger log = LoggerFactory.getLogger(GovernanceWeComNotifier.class);

    @Value("${ai.service.url:http://localhost:8083}")
    private String aiServiceUrl;

    @Autowired(required = false)
    private InternalServiceTokenProvider internalTokenProvider;

    private final RestTemplate restTemplate;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "gov-wecom-notify");
        t.setDaemon(true);
        return t;
    });

    public GovernanceWeComNotifier() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.restTemplate = new RestTemplate(factory);
    }

    public void notifyAsync(String action, Map<String, Object> record, Object reason) {
        if (record == null || action == null || action.isBlank()) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("documentId", record.get("documentId"));
        payload.put("title", record.get("title"));
        payload.put("docNo", record.get("docNo"));
        payload.put("docVersion", record.get("docVersion"));
        payload.put("status", record.get("status"));
        payload.put("ownerUserId", record.get("ownerUserId"));
        if (reason != null) payload.put("reason", String.valueOf(reason));

        executor.submit(() -> {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                if (internalTokenProvider != null) {
                    try {
                        headers.set("X-Internal-Service-Token", internalTokenProvider.getRequiredToken());
                    } catch (Exception ignored) { }
                }
                String url = aiServiceUrl.replaceAll("/+$", "") + "/api/internal/wecom/notify/governance";
                restTemplate.postForEntity(url, new HttpEntity<>(payload, headers), String.class);
            } catch (Exception e) {
                log.debug("文档审批企微异步通知跳过（不影响主流程）: action={}, error={}", action, e.getMessage());
            }
        });
    }
}
