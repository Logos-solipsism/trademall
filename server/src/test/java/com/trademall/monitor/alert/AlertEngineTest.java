package com.trademall.monitor.alert;

import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.config.MonitorProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 引擎的窗口语义：首次 tick 只建基线、第二次才判定、冷却期内不重复告警。
 * 直接 new 出来调 tick()，不启动 Spring、不起调度器。
 */
class AlertEngineTest {

    private final List<AlertEvent> events = new ArrayList<>();
    private final AlertChannel recorder = new AlertChannel() {
        @Override
        public String name() {
            return "recorder";
        }

        @Override
        public void send(AlertEvent event) {
            events.add(event);
        }
    };

    @Test
    @DisplayName("首次 tick 只建基线，即使指标已经超标也不告警")
    void firstTickOnlyEstablishesBaseline() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AlertEngine engine = new AlertEngine(registry, properties(rule("mq-dlq", AlertMetricKind.COUNT,
                MetricsNames.MQ_DLQ, Map.of(), null, 0d, 1, 300)), List.of(recorder));

        Counter dlq = registry.counter(MetricsNames.MQ_DLQ, MetricsNames.TAG_TOPIC, "t");
        dlq.increment();
        engine.tick();

        assertTrue(events.isEmpty(), "首次读到的累计值只能当基线");
    }

    @Test
    @DisplayName("第二次 tick 的增量超过阈值时告警一次，冷却期内不再重复")
    void secondTickBreachesAndCooldownSuppresses() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AlertEngine engine = new AlertEngine(registry, properties(rule("mq-dlq", AlertMetricKind.COUNT,
                MetricsNames.MQ_DLQ, Map.of(), null, 0d, 1, 600)), List.of(recorder));

        Counter dlq = registry.counter(MetricsNames.MQ_DLQ, MetricsNames.TAG_TOPIC, "t");
        engine.tick();

        dlq.increment();
        engine.tick();
        assertEquals(1, events.size(), "窗口内出现 1 条死信应当告警");
        assertEquals("mq-dlq", events.get(0).ruleId());
        assertEquals(1d, events.get(0).observed(), 1e-9);

        dlq.increment();
        engine.tick();
        assertEquals(1, events.size(), "600 秒冷却期内不应重复告警");
    }

    @Test
    @DisplayName("ERROR_RATE：分母按 tags 过滤、分子走默认 result=failure，比值超阈值才告警")
    void errorRateUsesTagFilteredNumerator() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AlertRule rule = new AlertRule("ai-chat-error-rate", AlertLevel.CRITICAL, AlertMetricKind.ERROR_RATE,
                MetricsNames.AI_CHAT, Map.of(), null, 0.2d, 300, 600, 5, null);
        AlertEngine engine = new AlertEngine(registry, properties(rule), List.of(recorder));

        engine.tick();

        // 窗口内 10 次成功 + 5 次失败 = 15 个样本，失败率 1/3 > 0.2
        for (int i = 0; i < 10; i++) {
            registry.timer(MetricsNames.AI_CHAT, MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS).record(
                    java.time.Duration.ofMillis(5));
        }
        for (int i = 0; i < 5; i++) {
            registry.timer(MetricsNames.AI_CHAT, MetricsNames.TAG_RESULT, MetricsNames.RESULT_FAILURE).record(
                    java.time.Duration.ofMillis(5));
        }
        engine.tick();

        assertEquals(1, events.size());
        assertEquals(1d / 3d, events.get(0).observed(), 1e-9, "分母是 15、分子是 5");
        assertEquals(0.2d, events.get(0).threshold(), 1e-9);
    }

    @Test
    @DisplayName("ERROR_RATE：显式 numerator-tags 时按它取分子（http 5xx 用 outcome=SERVER_ERROR）")
    void errorRateUsesExplicitNumeratorTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AlertRule rule = new AlertRule("http-5xx-rate", AlertLevel.WARN, AlertMetricKind.ERROR_RATE,
                "http.server.requests", Map.of(), Map.of("outcome", "SERVER_ERROR"), 0.05d, 300, 600, 4, null);
        AlertEngine engine = new AlertEngine(registry, properties(rule), List.of(recorder));

        engine.tick();

        for (int i = 0; i < 4; i++) {
            registry.timer("http.server.requests", "outcome", "SUCCESS").record(java.time.Duration.ofMillis(2));
        }
        registry.timer("http.server.requests", "outcome", "SERVER_ERROR").record(java.time.Duration.ofMillis(2));
        engine.tick();

        assertEquals(1, events.size(), "5 个样本里 1 个 5xx = 0.2 > 0.05");
        assertEquals(0.2d, events.get(0).observed(), 1e-9);
    }

    @Test
    @DisplayName("enabled=false 时整轮不判定")
    void disabledEngineDoesNothing() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MonitorProperties properties = properties(rule("mq-dlq", AlertMetricKind.COUNT,
                MetricsNames.MQ_DLQ, Map.of(), null, 0d, 1, 600));
        properties.setEnabled(false);
        AlertEngine engine = new AlertEngine(registry, properties, List.of(recorder));

        Counter dlq = registry.counter(MetricsNames.MQ_DLQ, MetricsNames.TAG_TOPIC, "t");
        engine.tick();
        dlq.increment();
        engine.tick();

        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("规则列表为空时 tick 不抛异常")
    void emptyRulesAreSafe() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AlertEngine engine = new AlertEngine(registry, new MonitorProperties(), List.of(recorder));
        engine.tick();
        assertTrue(events.isEmpty());
    }

    private static MonitorProperties properties(AlertRule rule) {
        MonitorProperties properties = new MonitorProperties();
        properties.getAlert().getRules().add(rule);
        return properties;
    }

    private static AlertRule rule(String id, AlertMetricKind kind, String meter, Map<String, String> tags,
                                  Map<String, String> numeratorTags, double threshold, int minSamples,
                                  int cooldownSeconds) {
        return new AlertRule(id, AlertLevel.CRITICAL, kind, meter, tags, numeratorTags,
                threshold, 300, cooldownSeconds, minSamples, null);
    }
}
