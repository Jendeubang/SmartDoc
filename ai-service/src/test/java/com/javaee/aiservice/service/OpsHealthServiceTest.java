package com.javaee.aiservice.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OpsHealthServiceTest {

    @Test
    void handlesEmptySingleAndHundredTracePercentiles() {
        Map<String, Object> empty = OpsHealthService.calculateSlaStats(List.of(), 0, 7);
        assertThat(empty.get("totalTraces")).isEqualTo(0);
        assertThat(empty.get("errorRate")).isEqualTo(0.0);
        assertThat(empty.get("p50Ms")).isEqualTo(0L);
        assertThat(empty.get("p95Ms")).isEqualTo(0L);
        assertThat(empty.get("p99Ms")).isEqualTo(0L);

        Map<String, Object> single = OpsHealthService.calculateSlaStats(List.of(240L), 1, 7);
        assertThat(single.get("errorRate")).isEqualTo(100.0);
        assertThat(single.get("p50Ms")).isEqualTo(240L);
        assertThat(single.get("p95Ms")).isEqualTo(240L);

        List<Long> hundred = new ArrayList<>();
        for (long i = 1; i <= 100; i++) hundred.add(i * 10L);
        Map<String, Object> stats = OpsHealthService.calculateSlaStats(hundred, 5, 30);
        assertThat(stats.get("totalTraces")).isEqualTo(100);
        assertThat(stats.get("errorRate")).isEqualTo(5.0);
        assertThat(stats.get("p50Ms")).isEqualTo(500L);
        assertThat(stats.get("p95Ms")).isEqualTo(950L);
        assertThat(stats.get("p99Ms")).isEqualTo(990L);
    }
}
