package com.javaee.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PageAclGlobalFilterTest {

    @Test
    @SuppressWarnings("unchecked")
    void blocksGloballyDisabledModuleEvenForAdminAndRoleRestrictedModuleForMember() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(PageAclGlobalFilter.REDIS_VERSION_KEY)).thenReturn("3");
        when(ops.get(PageAclGlobalFilter.REDIS_POLICY_KEY)).thenReturn("{\"globalDisabled\":[\"openapi\"]}");
        when(ops.get(PageAclGlobalFilter.REDIS_USER_PREFIX + "3:99")).thenReturn("[\"workbench\",\"knowledge\"]");

        PageAclGlobalFilter filter = new PageAclGlobalFilter();
        ReflectionTestUtils.setField(filter, "redis", redis);
        ReflectionTestUtils.setField(filter, "enforceEnabled", true);

        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());

        // Globally disabled module returns 403 even for admin
        MockServerWebExchange adminBlocked = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/ai/open-api/keys")
                        .header("X-User-Id", "1")
                        .header("X-Role", "admin")
                        .build());
        filter.filter(adminBlocked, chain).block();
        assertThat(adminBlocked.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Role-restricted module returns 403 for member
        MockServerWebExchange memberBlocked = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/ai/chat-capture/archives")
                        .header("X-User-Id", "99")
                        .header("X-Role", "user")
                        .build());
        filter.filter(memberBlocked, chain).block();
        assertThat(memberBlocked.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Self-service /page-acl/my is always exempt
        assertThat(PageAclGlobalFilter.resolvePageKey("/api/governance/page-acl/my")).isNull();
        // Public WeCom OAuth callback is exempt
        assertThat(PageAclGlobalFilter.resolvePageKey("/api/wecom/oauth/callback")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearsLocalPolicyCacheImmediatelyAfterPolicyMutation() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(PageAclGlobalFilter.REDIS_VERSION_KEY)).thenReturn("3");
        when(ops.get(PageAclGlobalFilter.REDIS_POLICY_KEY)).thenReturn("{\"globalDisabled\":[]}");

        PageAclGlobalFilter filter = new PageAclGlobalFilter();
        ReflectionTestUtils.setField(filter, "redis", redis);
        ReflectionTestUtils.setField(filter, "enforceEnabled", true);

        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());

        MockServerWebExchange updateReq = MockServerWebExchange.from(
                MockServerHttpRequest.put("/api/governance/page-acl/policy")
                        .header("X-User-Id", "1")
                        .header("X-Role", "admin")
                        .build());
        filter.filter(updateReq, chain).block();
        assertThat(updateReq.getResponse().getStatusCode()).isNull();

        when(ops.get(PageAclGlobalFilter.REDIS_VERSION_KEY)).thenReturn("4");
        when(ops.get(PageAclGlobalFilter.REDIS_POLICY_KEY)).thenReturn("{\"globalDisabled\":[\"openapi\"]}");

        MockServerWebExchange blockedReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/ai/open-api/keys")
                        .header("X-User-Id", "1")
                        .header("X-Role", "admin")
                        .build());
        filter.filter(blockedReq, chain).block();
        assertThat(blockedReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
