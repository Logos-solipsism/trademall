package com.trademall.monitor.metrics;

import com.trademall.monitor.MetricsNames;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class AiMetricsTest {

    private SimpleMeterRegistry registry;
    private AiMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new AiMetrics(registry);
    }

    @Test
    @DisplayName("成功与失败分别落到 result=success / result=failure 的同一个 timer 上")
    void recordResultTags() {
        metrics.recordSuccess(metrics.start());
        metrics.recordSuccess(metrics.start());
        metrics.recordFailure(metrics.start());

        Timer success = registry.get(MetricsNames.AI_CHAT)
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS)
                .timer();
        Timer failure = registry.get(MetricsNames.AI_CHAT)
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_FAILURE)
                .timer();

        assertEquals(2L, success.count(), "成功样本数应累加两次");
        assertEquals(1L, failure.count(), "失败样本数应累加一次");
    }

    @Test
    @DisplayName("input/output/total 三个 type 各记一条 counter")
    void recordTokensByType() {
        metrics.recordTokens(10, 20, 30);

        assertEquals(10d, tokenCounter(MetricsNames.TOKEN_INPUT), 1e-9);
        assertEquals(20d, tokenCounter(MetricsNames.TOKEN_OUTPUT), 1e-9);
        assertEquals(30d, tokenCounter(MetricsNames.TOKEN_TOTAL), 1e-9);
    }

    @Test
    @DisplayName("total 为 null 时用 input+output 兜底")
    void recordTokensFallsBackToInputPlusOutput() {
        metrics.recordTokens(10, 20, null);

        assertEquals(30d, tokenCounter(MetricsNames.TOKEN_TOTAL), 1e-9);
    }

    @Test
    @DisplayName("三项都为 null 时不抛异常也不登记任何 type")
    void recordNullTokens() {
        assertDoesNotThrow(() -> metrics.recordTokens(null, null, null));
        assertEquals(0, registry.find(MetricsNames.AI_TOKENS).counters().size(), "null 不应凭空造出 counter");
    }

    @Test
    @DisplayName("工具调用按工具名分别累加")
    void recordToolCallsByName() {
        metrics.recordToolCalls(List.of("parseResume", "parseResume", "scoreCandidate"));

        assertEquals(2d, toolCounter("parseResume"), 1e-9);
        assertEquals(1d, toolCounter("scoreCandidate"), 1e-9);
    }

    @Test
    @DisplayName("工具调用列表为 null 时不抛异常")
    void recordNullToolCalls() {
        assertDoesNotThrow(() -> metrics.recordToolCalls(null));
        assertEquals(0, registry.find(MetricsNames.AI_TOOL_CALLS).counters().size(), "null 不应凭空造出 counter");
    }

    @Test
    @DisplayName("工具名为空或空白时记到 unknown，避免丢样本")
    void blankToolNameFallsBackToUnknown() {
        metrics.recordToolCalls(java.util.Arrays.asList("  ", null, "parseResume"));

        assertEquals(2d, toolCounter("unknown"), 1e-9);
        assertEquals(1d, toolCounter("parseResume"), 1e-9);
    }

    private double tokenCounter(String type) {
        return registry.get(MetricsNames.AI_TOKENS).tag(MetricsNames.TAG_TYPE, type).counter().count();
    }

    private double toolCounter(String tool) {
        return registry.get(MetricsNames.AI_TOOL_CALLS).tag(MetricsNames.TAG_TOOL, tool).counter().count();
    }
}
