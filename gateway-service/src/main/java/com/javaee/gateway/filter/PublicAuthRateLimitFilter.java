package com.javaee.gateway.filter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-IP sliding-window rate limiter for public authentication endpoints
 * (modeled on InfoHub internal/middleware/auth_public_ratelimit.go).
 */
@Component
public class PublicAuthRateLimitFilter implements GlobalFilter, Ordered {

    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_TRACKED_KEYS = 10_000;

    @Value("${security.auth-rate-limit.enabled:true}")
    private boolean enabled = true;

    @Value("${security.auth-rate-limit.login-per-min:30}")
    private int loginPerMin = 30;

    @Value("${security.auth-rate-limit.register-per-min:15}")
    private int registerPerMin = 15;

    @Value("${security.auth-rate-limit.password-per-min:10}")
    private int passwordPerMin = 10;

    private final ConcurrentHashMap<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!enabled) {
            return chain.filter(exchange);
        }
        ServerHttpRequest request = exchange.getRequest();
        if (request.getMethod() != HttpMethod.POST) {
            return chain.filter(exchange);
        }
        String path = request.getPath().value();
        int limit = limitForPath(path);
        if (limit <= 0) {
            return chain.filter(exchange);
        }

        String ip = resolveClientIp(request);
        String key = path + "|" + ip;
        long retryAfterSec = tryConsume(key, limit, System.currentTimeMillis());
        if (retryAfterSec > 0) {
            return writeTooManyRequests(exchange, retryAfterSec);
        }
        return chain.filter(exchange);
    }

    int limitForPath(String path) {
        if ("/api/users/login".equals(path)) return loginPerMin;
        if ("/api/users/register".equals(path)) return registerPerMin;
        if ("/api/users/password/forgot".equals(path) || "/api/users/password/reset".equals(path)) {
            return passwordPerMin;
        }
        return 0;
    }

    long tryConsume(String key, int limit, long nowMs) {
        if (buckets.size() > MAX_TRACKED_KEYS) {
            long cutoff = nowMs - WINDOW_MS;
            buckets.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    while (!e.getValue().isEmpty() && e.getValue().peekFirst() <= cutoff) {
                        e.getValue().pollFirst();
                    }
                    return e.getValue().isEmpty();
                }
            });
        }
        Deque<Long> deque = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (deque) {
            long cutoff = nowMs - WINDOW_MS;
            while (!deque.isEmpty() && deque.peekFirst() <= cutoff) {
                deque.pollFirst();
            }
            if (deque.size() >= limit) {
                long oldest = deque.peekFirst();
                long waitMs = Math.max(1000L, WINDOW_MS - (nowMs - oldest));
                return (waitMs + 999L) / 1000L;
            }
            deque.addLast(nowMs);
            return 0L;
        }
    }

    private String resolveClientIp(ServerHttpRequest request) {
        String xff = request.getHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) return first;
        }
        String realIp = request.getHeaders().getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        InetSocketAddress addr = request.getRemoteAddress();
        if (addr != null && addr.getAddress() != null) {
            return addr.getAddress().getHostAddress();
        }
        return "unknown";
    }

    private Mono<Void> writeTooManyRequests(ServerWebExchange exchange, long retryAfterSec) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set("Retry-After", String.valueOf(retryAfterSec));
        String body = "{\"code\":429,\"message\":\"请求过于频繁，请稍后再试\",\"data\":null}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return -110;
    }

    void setLimits(int login, int register, int password) {
        this.loginPerMin = login;
        this.registerPerMin = register;
        this.passwordPerMin = password;
    }
}
