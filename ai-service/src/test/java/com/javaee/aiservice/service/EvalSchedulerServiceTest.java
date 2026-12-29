package com.javaee.aiservice.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EvalSchedulerServiceTest {

    @Test
    void detectsThresholdAndBaselineDropRegressions() {
        var passed = EvalSchedulerService.evaluateRegression(86.0, 80.0, 85.0, 3.0);
        assertThat(passed.regressed()).isFalse();
        assertThat(passed.summary()).contains("86.00%");

        var belowThreshold = EvalSchedulerService.evaluateRegression(75.0, 80.0, 76.0, 3.0);
        assertThat(belowThreshold.regressed()).isTrue();
        assertThat(belowThreshold.summary()).contains("低于阈值");

        var droppedFromBaseline = EvalSchedulerService.evaluateRegression(84.0, 80.0, 90.0, 3.0);
        assertThat(droppedFromBaseline.regressed()).isTrue();
        assertThat(droppedFromBaseline.summary()).contains("回退 6.00%");

        var firstBaseline = EvalSchedulerService.evaluateRegression(92.0, 80.0, null, 3.0);
        assertThat(firstBaseline.regressed()).isFalse();
        assertThat(firstBaseline.summary()).contains("首次基线");
    }
}
