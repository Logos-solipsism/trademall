package com.trademall.monitor.alert;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlertRuleEvaluatorTest {

    private static AlertRule rule(AlertMetricKind kind, double threshold, int minSamples) {
        return new AlertRule("r-" + kind, AlertLevel.WARN, kind, "trademall.ai.chat",
                Map.of(), null, threshold, 300, 600, minSamples, null);
    }

    private static AlertRuleEvaluator.WindowSnapshot window(double count, double totalTimeMillis) {
        return new AlertRuleEvaluator.WindowSnapshot(count, totalTimeMillis, 0d);
    }

    // ---------- ERROR_RATE ----------

    @Test
    @DisplayName("ERROR_RATE：0 样本不触发（不拿 0/0 当 100%）")
    void errorRateZeroSamples() {
        AlertRule r = rule(AlertMetricKind.ERROR_RATE, 0.2, 1);
        assertFalse(AlertRuleEvaluator.breaches(r, window(0, 0)));
        assertEquals(0d, AlertRuleEvaluator.observedValue(r, window(0, 0)), 1e-9);
    }

    @Test
    @DisplayName("ERROR_RATE：样本数不足 minSamples 不触发，哪怕全是失败")
    void errorRateBelowMinSamples() {
        AlertRule r = rule(AlertMetricKind.ERROR_RATE, 0.2, 10);
        // 9 个样本全失败：错误率 100% 但样本不足
        assertFalse(AlertRuleEvaluator.breaches(r, window(9, 9)));
    }

    @Test
    @DisplayName("ERROR_RATE：恰好等于阈值不触发，超过阈值才触发")
    void errorRateBoundary() {
        AlertRule r = rule(AlertMetricKind.ERROR_RATE, 0.2, 10);
        // 10 个样本 2 个失败 = 0.2，恰好等于阈值
        assertFalse(AlertRuleEvaluator.breaches(r, window(10, 2)));
        assertEquals(0.2d, AlertRuleEvaluator.observedValue(r, window(10, 2)), 1e-9);

        // 10 个样本 3 个失败 = 0.3
        assertTrue(AlertRuleEvaluator.breaches(r, window(10, 3)));
        assertEquals(0.3d, AlertRuleEvaluator.observedValue(r, window(10, 3)), 1e-9);
    }

    @Test
    @DisplayName("ERROR_RATE：分子是失败数、分母是总样本数，不是 elapsed 时间")
    void errorRateNumeratorDenominator() {
        AlertRule r = rule(AlertMetricKind.ERROR_RATE, 0.5, 10);
        // 20 个样本 5 个失败 = 0.25
        assertFalse(AlertRuleEvaluator.breaches(r, window(20, 5)));
        // 20 个样本 11 个失败 = 0.55
        assertTrue(AlertRuleEvaluator.breaches(r, window(20, 11)));
    }

    // ---------- COUNT ----------

    @Test
    @DisplayName("COUNT：0 不触发，等于阈值不触发，超过阈值触发")
    void countBoundary() {
        // 死信规则：threshold=0、minSamples=1
        AlertRule r = rule(AlertMetricKind.COUNT, 0d, 1);
        assertFalse(AlertRuleEvaluator.breaches(r, window(0, 0)));
        assertEquals(0d, AlertRuleEvaluator.observedValue(r, window(0, 0)), 1e-9);

        assertTrue(AlertRuleEvaluator.breaches(r, window(1, 0)));
        assertEquals(1d, AlertRuleEvaluator.observedValue(r, window(1, 0)), 1e-9);

        AlertRule r5 = rule(AlertMetricKind.COUNT, 5d, 1);
        assertFalse(AlertRuleEvaluator.breaches(r5, window(5, 0)), "恰好等于阈值不触发");
        assertTrue(AlertRuleEvaluator.breaches(r5, window(6, 0)));
    }

    @Test
    @DisplayName("COUNT：样本数低于 minSamples 不触发")
    void countBelowMinSamples() {
        AlertRule r = rule(AlertMetricKind.COUNT, 0d, 5);
        assertFalse(AlertRuleEvaluator.breaches(r, window(4, 0)));
        assertTrue(AlertRuleEvaluator.breaches(r, window(5, 0)));
    }

    // ---------- AVG_LATENCY_MS ----------

    @Test
    @DisplayName("AVG_LATENCY_MS：0 样本不触发，除法不会炸")
    void avgLatencyZeroSamples() {
        AlertRule r = rule(AlertMetricKind.AVG_LATENCY_MS, 8000d, 5);
        assertFalse(AlertRuleEvaluator.breaches(r, window(0, 0)));
        assertEquals(0d, AlertRuleEvaluator.observedValue(r, window(0, 0)), 1e-9);
    }

    @Test
    @DisplayName("AVG_LATENCY_MS：样本不足不触发，恰好等于阈值不触发，超过触发")
    void avgLatencyBoundary() {
        AlertRule r = rule(AlertMetricKind.AVG_LATENCY_MS, 8000d, 5);
        // 4 次各 10 秒：平均值超标但样本不足
        assertFalse(AlertRuleEvaluator.breaches(r, window(4, 40_000d)));

        // 5 次共 40000ms：平均值恰好 8000ms
        assertFalse(AlertRuleEvaluator.breaches(r, window(5, 40_000d)));
        assertEquals(8000d, AlertRuleEvaluator.observedValue(r, window(5, 40_000d)), 1e-9);

        // 5 次共 40001ms
        assertTrue(AlertRuleEvaluator.breaches(r, window(5, 40_001d)));
    }

    // ---------- PERCENTILE_MS ----------

    @Test
    @DisplayName("PERCENTILE_MS：观测值取 maxMillis，严格大于阈值才触发")
    void percentileBreaches() {
        AlertRule r = new AlertRule("r-p99", AlertLevel.WARN, AlertMetricKind.PERCENTILE_MS,
                "http.server.requests", Map.of(), null, 1500d, 300, 600, 50, 0.99d);

        // 样本不足：49 个样本、P99 3000ms 也不触发
        assertFalse(AlertRuleEvaluator.breaches(r, new AlertRuleEvaluator.WindowSnapshot(49, 0d, 3000d)));

        // 恰好等于阈值不触发
        assertFalse(AlertRuleEvaluator.breaches(r, new AlertRuleEvaluator.WindowSnapshot(50, 0d, 1500d)));
        assertEquals(1500d, AlertRuleEvaluator.observedValue(r, new AlertRuleEvaluator.WindowSnapshot(50, 0d, 1500d)), 1e-9);

        // 超过阈值触发，观测值就是 maxMillis
        AlertRuleEvaluator.WindowSnapshot over = new AlertRuleEvaluator.WindowSnapshot(50, 0d, 1500.5d);
        assertTrue(AlertRuleEvaluator.breaches(r, over));
        assertEquals(1500.5d, AlertRuleEvaluator.observedValue(r, over), 1e-9);

        // 0 样本不触发
        assertFalse(AlertRuleEvaluator.breaches(r, new AlertRuleEvaluator.WindowSnapshot(0, 0d, 9999d)));
        assertEquals(0d, AlertRuleEvaluator.observedValue(r, new AlertRuleEvaluator.WindowSnapshot(0, 0d, 9999d)), 1e-9);
    }

    @Test
    @DisplayName("AlertRule.percentile：不写时按 0.99 兜底，写了就取写的值")
    void percentileDefaultsToP99() {
        AlertRule noPercentile = new AlertRule("r", AlertLevel.WARN, AlertMetricKind.PERCENTILE_MS,
                "http.server.requests", Map.of(), null, 1500d, 300, 600, 50, null);
        assertEquals(0.99d, noPercentile.percentileOrDefault(), 1e-9);

        AlertRule explicit = new AlertRule("r", AlertLevel.WARN, AlertMetricKind.PERCENTILE_MS,
                "http.server.requests", Map.of(), null, 1500d, 300, 600, 50, 0.95d);
        assertEquals(0.95d, explicit.percentileOrDefault(), 1e-9);
    }

    // ---------- 防御性 ----------

    @Test
    @DisplayName("规则或快照为 null 时一律不触发")
    void nullSafety() {
        assertFalse(AlertRuleEvaluator.breaches(null, window(100, 100)));
        assertFalse(AlertRuleEvaluator.breaches(rule(AlertMetricKind.COUNT, 0d, 1), null));
        assertEquals(0d, AlertRuleEvaluator.observedValue(null, window(1, 1)), 1e-9);
    }
}
