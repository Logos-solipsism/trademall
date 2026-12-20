package com.trademall.monitor.metrics;

import com.trademall.monitor.MetricsNames;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

    @Test
    @DisplayName("时钟异常时计时返回空，且仍可调用消费埋点")
    void startIgnoresClockFailure() {
        Clock clock = mock(Clock.class);
        when(clock.monotonicTime()).thenThrow(new IllegalStateException("clock unavailable"));
        MqMetrics brokenMetrics = new MqMetrics(new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock));
        Timer.Sample sample = brokenMetrics.start();
        assertNull(sample);
        assertDoesNotThrow(() -> brokenMetrics.recordConsume(sample, TOPIC, GROUP, MetricsNames.RESULT_FAILURE));
    }

    @Test
    @DisplayName("计时器和死信计数器注册失败不外抛")
    void recordingIgnoresRegistrationFailure() {
        MeterFilter filter = mock(MeterFilter.class);
        when(filter.map(any(Meter.Id.class))).thenThrow(new IllegalStateException("registry unavailable"));
        registry.config().meterFilter(filter);
        Timer.Sample sample = metrics.start();
        assertNotNull(sample);
        assertDoesNotThrow(() -> metrics.recordConsume(sample, TOPIC, GROUP, MetricsNames.RESULT_SUCCESS));
        assertDoesNotThrow(() -> metrics.recordDlq(TOPIC));
        verify(filter).map(argThat(id -> MetricsNames.MQ_CONSUME.equals(id.getName())));
        verify(filter).map(argThat(id -> MetricsNames.MQ_DLQ.equals(id.getName())));
    }

    @Test
    @DisplayName("计时结束失败不外抛")
    void recordingIgnoresStopFailure() {
        Timer.Sample sample = mock(Timer.Sample.class);
        when(sample.stop(any(Timer.class))).thenThrow(new IllegalStateException("clock unavailable"));
        assertDoesNotThrow(() -> metrics.recordConsume(sample, TOPIC, GROUP, MetricsNames.RESULT_SUCCESS));
        verify(sample).stop(any(Timer.class));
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
