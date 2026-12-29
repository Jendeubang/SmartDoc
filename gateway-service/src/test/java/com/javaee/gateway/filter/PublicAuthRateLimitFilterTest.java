package com.javaee.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PublicAuthRateLimitFilterTest {

    @Test
    void blocksRequestsExceedingPerIpLimitWith429AndRetryAfter() {
        PublicAuthRateLimitFilter filter = new PublicAuthRateLimitFilter();
        filter.setLimits(2, 2, 2);

        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());

        for (int i = 0; i < 2; i++) {
            MockServerWebExchange ex = MockServerWebExchange.from(
                    MockServerHttpRequest.post("/api/users/login")
                            .header("X-Forwarded-For", "203.0.113.10")
                            .build());
            filter.filter(ex, chain).block();
            assertThat(ex.getResponse().getStatusCode()).isNull();
        }

        // Third request from the same IP should be rejected with 429
        MockServerWebExchange blocked = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/users/login")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .build());
        filter.filter(blocked, chain).block();
        assertThat(blocked.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(blocked.getResponse().getHeaders().getFirst("Retry-After")).isNotBlank();

        // Different IP is unaffected
        MockServerWebExchange otherIp = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/users/login")
                        .header("X-Forwarded-For", "203.0.113.20")
                        .build());
        filter.filter(otherIp, chain).block();
        assertThat(otherIp.getResponse().getStatusCode()).isNull();
    }
}
