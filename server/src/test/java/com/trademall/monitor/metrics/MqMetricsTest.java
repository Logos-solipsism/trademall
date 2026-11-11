package com.trademall.monitor.metrics;

import com.trademall.monitor.MetricsNames;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MqMetricsTest {

    private static final String TOPIC = "trademall-resume-parse";
    private static final String GROUP = "trademall-parser-group";

    private SimpleMeterRegistry registry;
    private MqMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MqMetrics(registry);
    }

    @Test
    @DisplayName("三种消费结果各自落在 result 标签上，topic/group 一起带出")
    void recordConsumeByResult() {
        metrics.recordConsume(metrics.start(), TOPIC, GROUP, MetricsNames.RESULT_SUCCESS);
        metrics.recordConsume(metrics.start(), TOPIC, GROUP, MetricsNames.RESULT_SUCCESS);
        metrics.recordConsume(metrics.start(), TOPIC, GROUP, MetricsNames.RESULT_FAILURE);
        metrics.recordConsume(metrics.start(), TOPIC, GROUP, MetricsNames.RESULT_SKIPPED);

        assertEquals(2L, timerCount(MetricsNames.RESULT_SUCCESS));
        assertEquals(1L, timerCount(MetricsNames.RESULT_FAILURE));
        assertEquals(1L, timerCount(MetricsNames.RESULT_SKIPPED));
    }

    @Test
    @DisplayName("同一个 result 但 topic 不同时应拆成不同的 meter")
    void recordConsumeByTopic() {
        metrics.recordConsume(metrics.start(), "topic-a", GROUP, MetricsNames.RESULT_SUCCESS);
        metrics.recordConsume(metrics.start(), "topic-b", GROUP, MetricsNames.RESULT_SUCCESS);

        assertEquals(1L, registry.get(MetricsNames.MQ_CONSUME)
                .tag(MetricsNames.TAG_TOPIC, "topic-a")
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS)
                .timer().count());
        assertEquals(1L, registry.get(MetricsNames.MQ_CONSUME)
                .tag(MetricsNames.TAG_TOPIC, "topic-b")
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS)
                .timer().count());
    }

    @Test
    @DisplayName("死信按 topic 计数")
    void recordDlq() {
        metrics.recordDlq(TOPIC);
        metrics.recordDlq(TOPIC);

        assertEquals(2d, registry.get(MetricsNames.MQ_DLQ)
                .tag(MetricsNames.TAG_TOPIC, TOPIC)
                .counter().count(), 1e-9);
    }

    private long timerCount(String result) {
        return registry.get(MetricsNames.MQ_CONSUME)
                .tag(MetricsNames.TAG_TOPIC, TOPIC)
                .tag(MetricsNames.TAG_GROUP, GROUP)
                .tag(MetricsNames.TAG_RESULT, result)
                .timer()
                .count();
    }
}
