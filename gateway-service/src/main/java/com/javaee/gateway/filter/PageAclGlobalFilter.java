package com.javaee.gateway.filter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.config.security.InternalServiceTokenProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Enforces Page ACL policy & global module disable switches at the API gateway layer
 * (runs right after AuthGlobalFilter).
 */
@Slf4j
@Component
public class PageAclGlobalFilter implements GlobalFilter, Ordered {

    static final String REDIS_POLICY_KEY = "smartdoc:page_acl:policy";
    static final String REDIS_VERSION_KEY = "smartdoc:page_acl:version";
    static final String REDIS_USER_PREFIX = "smartdoc:page_acl:user:";
    private static final long LOCAL_POLICY_CACHE_MS = 3_000L;
    private static final Duration USER_CACHE_TTL = Duration.ofSeconds(30);

    private final ObjectMapper mapper = new ObjectMapper();
    private volatile CachedPolicy cachedPolicy;
    private LettuceConnectionFactory pageAclRedisFactory;

    @Autowired(required = false)
    private StringRedisTemplate redis;

    @Autowired(required = false)
    private WebClient.Builder webClientBuilder;

    @Autowired(required = false)
    private InternalServiceTokenProvider internalServiceTokenProvider;

    @Value("${spring.data.redis.host:localhost}")
    private String redisHost;

    @Value("${spring.data.redis.port:6379}")
    private int redisPort;

    @Value("${spring.data.redis.password:}")
    private String redisPassword;

    @Value("${spring.data.redis.database:0}")
    private int defaultRedisDatabase;

    @Value("${security.page-acl.redis-database:2}")
    private int pageAclRedisDatabase;

    @Value("${security.internal-service-token:}")
    private String internalServiceToken;

    @Value("${gateway.route.document-uri:http://document-service:8084}")
    private String documentDirectUri;

    @Value("${security.page-acl.enforce:true}")
    private boolean enforceEnabled;

    @PostConstruct
    void initPageAclRedis() {
        if (pageAclRedisDatabase == defaultRedisDatabase) {
            return;
        }
        try {
            RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(redisHost, redisPort);
            cfg.setDatabase(pageAclRedisDatabase);
            if (redisPassword != null && !redisPassword.isEmpty()) {
                cfg.setPassword(RedisPassword.of(redisPassword));
            }
            LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg);
            factory.afterPropertiesSet();
            StringRedisTemplate tpl = new StringRedisTemplate(factory);
            tpl.afterPropertiesSet();
            this.pageAclRedisFactory = factory;
            this.redis = tpl;
            log.info("Page ACL 已连接专用 Redis DB {} ({}:{})", pageAclRedisDatabase, redisHost, redisPort);
        } catch (Exception e) {
            log.warn("初始化 Page ACL 专用 Redis 连接失败，回退默认 Redis: {}", e.getMessage());
        }
    }

    @PreDestroy
    void destroyPageAclRedis() {
        if (pageAclRedisFactory != null) {
            pageAclRedisFactory.destroy();
        }
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!enforceEnabled) {
            return chain.filter(exchange);
        }
        String path = exchange.getRequest().getPath().value();
        String pageKey = resolvePageKey(path);
        if (pageKey == null) {
            return chain.filter(exchange);
        }

        PolicySnapshot policy = loadPolicy();
        if (policy.globalDisabled.contains(pageKey)) {
            return writeForbidden(exchange, "该功能模块已被管理员全局停用");
        }

        String role = exchange.getRequest().getHeaders().getFirst("X-Role");
        String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
        boolean policyMutation = "/api/governance/page-acl/policy".equalsIgnoreCase(path)
                && exchange.getRequest().getMethod() != HttpMethod.GET
                && exchange.getRequest().getMethod() != HttpMethod.HEAD;
        if (userId == null || userId.isBlank() || "admin".equalsIgnoreCase(role)) {
            Mono<Void> pass = chain.filter(exchange);
            return policyMutation ? pass.doFinally(sig -> clearLocalCache()) : pass;
        }

        Set<String> cachedAllowed = readUserAllowedFromRedis(policy.version, userId);
        if (cachedAllowed != null) {
            return cachedAllowed.contains(pageKey)
                    ? chain.filter(exchange)
                    : writeForbidden(exchange, "当前角色无权访问该功能模块");
        }

        if (documentDirectUri == null || documentDirectUri.isBlank()) {
            return chain.filter(exchange);
        }

        String authHeader = exchange.getRequest().getHeaders().getFirst("Authorization");
        String username = exchange.getRequest().getHeaders().getFirst("X-Username");
        WebClient.Builder builder = webClientBuilder != null ? webClientBuilder : WebClient.builder();
        WebClient.RequestHeadersSpec<?> spec = builder.build()
                .get()
                .uri(documentDirectUri.replaceAll("/+$", "") + "/api/governance/page-acl/my")
                .header("X-User-Id", userId)
                .header("X-Role", role == null ? "user" : role);
        if (username != null && !username.isBlank()) {
            spec = spec.header("X-Username", username);
        }
        String trustedToken = resolveInternalToken();
        if (trustedToken != null && !trustedToken.isBlank()) {
            spec = spec.header("X-Internal-Service-Token", trustedToken);
        }
        if (authHeader != null && !authHeader.isBlank()) {
            spec = spec.header("Authorization", authHeader);
        }

        return spec.retrieve()
                .bodyToMono(String.class)
                .timeout(Duration.ofSeconds(2))
                .map(this::parseAllowedPagesFromResponse)
                .doOnNext(allowed -> cacheUserAllowed(policy.version, userId, allowed))
                .flatMap(allowed -> {
                    if (allowed == null || allowed.contains(pageKey)) {
                        return chain.filter(exchange);
                    }
                    return writeForbidden(exchange, "当前角色无权访问该功能模块");
                })
                .onErrorResume(err -> {
                    log.debug("Page ACL 远程查询失败，按放行兜底: path={}, err={}", path, err.getMessage());
                    return chain.filter(exchange);
                });
    }

    public static String resolvePageKey(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        String path = rawPath.toLowerCase(Locale.ROOT);
        if (path.startsWith("/api/governance/page-acl/my")) return null;
        if (path.startsWith("/api/wecom/oauth") || path.startsWith("/api/wecom/callback")
                || path.startsWith("/api/wecom/status")) {
            return null;
        }
        if (path.startsWith("/api/ai/chat-capture")) return "chatCapture";
        if (path.startsWith("/api/ai/feedback")) return "feedback";
        if (path.startsWith("/api/ai/monitor") || path.startsWith("/api/ai/aiops")) return "monitor";
        if (path.startsWith("/api/ai/hybrid")) return "routing";
        if (path.startsWith("/api/ai/open-api")) return "openapi";
        if (path.startsWith("/api/wecom/config") || path.startsWith("/api/wecom/aibot")
                || path.startsWith("/api/wecom/sync") || path.startsWith("/api/wecom/diagnostics")
                || path.startsWith("/api/wecom/notify") || path.startsWith("/api/wecom/alerts")) {
            return "wecom";
        }
        if (path.startsWith("/api/audit")) return "audit";
        if (path.startsWith("/api/spaces")) return "spaces";
        if (path.startsWith("/api/governance")) return "governance";
        if (path.startsWith("/api/documents/toolbox") || path.startsWith("/api/ai/toolbox")) return "toolbox";
        return null;
    }

    PolicySnapshot loadPolicy() {
        long now = System.currentTimeMillis();
        CachedPolicy local = cachedPolicy;
        if (local != null && (now - local.loadedAtMs) < LOCAL_POLICY_CACHE_MS) {
            return local.snapshot;
        }
        Set<String> globalDisabled = new HashSet<>();
        String version = "0";
        if (redis != null) {
            try {
                String ver = redis.opsForValue().get(REDIS_VERSION_KEY);
                if (ver != null && !ver.isBlank()) version = ver.trim();
                String raw = redis.opsForValue().get(REDIS_POLICY_KEY);
                if (raw != null && !raw.isBlank()) {
                    Map<String, Object> parsed = mapper.readValue(raw, new TypeReference<>() {});
                    Object gd = parsed.get("globalDisabled");
                    if (gd instanceof List<?> list) {
                        for (Object o : list) {
                            if (o != null) globalDisabled.add(String.valueOf(o).trim());
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("读取 Redis Page ACL 策略失败: {}", e.getMessage());
            }
        }
        PolicySnapshot snapshot = new PolicySnapshot(version, Set.copyOf(globalDisabled));
        cachedPolicy = new CachedPolicy(snapshot, now);
        return snapshot;
    }

    void clearLocalCache() {
        cachedPolicy = null;
    }

    private Set<String> readUserAllowedFromRedis(String version, String userId) {
        if (redis == null) return null;
        try {
            String raw = redis.opsForValue().get(REDIS_USER_PREFIX + version + ":" + userId);
            if (raw == null || raw.isBlank()) return null;
            List<String> list = mapper.readValue(raw, new TypeReference<>() {});
            return new HashSet<>(list);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void cacheUserAllowed(String version, String userId, Set<String> allowed) {
        if (redis == null || allowed == null) return;
        try {
            redis.opsForValue().set(
                    REDIS_USER_PREFIX + version + ":" + userId,
                    mapper.writeValueAsString(allowed),
                    USER_CACHE_TTL);
        } catch (Exception ignored) { }
    }

    private Set<String> parseAllowedPagesFromResponse(String body) {
        try {
            JsonNode node = mapper.readTree(body).path("data").path("allowedPages");
            if (!node.isArray()) return null;
            Set<String> allowed = new HashSet<>();
            for (JsonNode item : node) {
                allowed.add(item.asText());
            }
            return allowed;
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveInternalToken() {
        if (internalServiceTokenProvider != null) {
            try {
                return internalServiceTokenProvider.getRequiredToken();
            } catch (IllegalStateException ignored) { }
        }
        return internalServiceToken == null ? null : internalServiceToken.trim();
    }

    private Mono<Void> writeForbidden(ServerWebExchange exchange, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String payload = "{\"code\":403,\"message\":\"" + message.replace("\"", "\\\"") + "\",\"data\":null}";
        DataBuffer buffer = response.bufferFactory().wrap(payload.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return -90;
    }

    record PolicySnapshot(String version, Set<String> globalDisabled) {}
    private record CachedPolicy(PolicySnapshot snapshot, long loadedAtMs) {}
}
