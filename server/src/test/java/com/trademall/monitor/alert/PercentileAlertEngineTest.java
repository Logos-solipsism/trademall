package com.trademall.monitor.alert;

import com.trademall.monitor.config.MonitorProperties;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PERCENTILE_MS 的端到端判定：真造 Micrometer 定时器、真读 {@code takeSnapshot().percentileValues()}，
 * 不 mock 判定器，也不 mock 快照——断言读到的就是 meter 里的真实分位值。
 *
 * <p>正因为分位不可做差，这条链路<b>没有</b>「首次 tick 只建基线」的语义：第一次 tick 就会判定。
 */
class PercentileAlertEngineTest {
    /**
     * 冷却判定依赖共享存储；单测不连 Redis，用**带状态的假实现**代替 mock。
     * <p>为什么不能用 mock 恒返回 true：那样等于"每次都能抢到发送权"，冷却永远不会生效，
     * 「冷却期内不重复告警」这条断言语义就被架空了。这里用一个进程内 Set 模拟 NX 语义：
     * 同一个 key 第一次 setIfAbsent 成功，之后直到 TTL 过期才可能再次成功——单测里不推进时钟，
     * 所以同一 key 只会成功一次，正好对应"冷却期内不再发"。
     */
    private static org.springframework.data.redis.core.StringRedisTemplate cooldownStore() {
        org.springframework.data.redis.core.StringRedisTemplate redis =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        java.util.Set<String> taken = java.util.concurrent.ConcurrentHashMap.newKeySet();
        org.mockito.Mockito.when(redis.opsForValue()).thenReturn(ops);
        org.mockito.Mockito.when(ops.setIfAbsent(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(java.time.Duration.class)))
                .thenAnswer(inv -> taken.add(inv.getArgument(0)));
        return redis;
    }


    private static final String METER = "http.server.requests";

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

    private static AlertRule p99Rule(double threshold, int minSamples) {
        return new AlertRule("http-p99-latency", AlertLevel.WARN, AlertMetricKind.PERCENTILE_MS, METER,
                Map.of(), null, threshold, 300, 600, minSamples, 0.99d);
    }

    /** 造一个发布了 0.99 分位的 timer，并记录 total 次耗时。 */
    private static Timer p99Timer(SimpleMeterRegistry registry, String uri, int count, long millis) {
        Timer timer = Timer.builder(METER)
                .tag("uri", uri)
                .publishPercentiles(0.99)
                .register(registry);
        for (int i = 0; i < count; i++) {
            timer.record(Duration.ofMillis(millis));
        }
        return timer;
    }

    /** 直接读 registry 里的真实快照，证明断言的下限来自 meter 而不是评测器的假设。 */
    private static double p99Of(SimpleMeterRegistry registry, String uri) {
        Timer timer = registry.find(METER).tag("uri", uri).timer();
        assertNotNull(timer, "timer 应该能从 registry 里按 uri 找回来");
        for (ValueAtPercentile v : timer.takeSnapshot().percentileValues()) {
            if (Math.abs(v.percentile() - 0.99d) < 1e-9) {
                return v.value(java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
        throw new AssertionError("该 timer 没有发布 0.99 分位");
    }

    @Test
    @DisplayName("2a：配置了 publishPercentiles(0.99) 的 timer，P99 超阈值时告警，observed 就是真实分位")
    void breachesWhenRealP99ExceedsThreshold() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        p99Timer(registry, "/api/slow", 60, 2_000L);
        double realP99 = p99Of(registry, "/api/slow");
        // 注意：Micrometer 的分位是桶内插值出来的，恒定 2000ms 的样本 P99 也略小于 2000，
        // 所以断言一律拿"从 meter 读回的真实值"当基准，不硬编码 2000。
        assertTrue(realP99 > 1_500d, "前提：真实 P99 已超阈值 1500ms，实际 " + realP99);

        AlertEngine engine = new AlertEngine(registry, properties(p99Rule(1_500d, 50)), List.of(recorder), cooldownStore());
        engine.tick();

        assertEquals(1, events.size(), "P99 " + realP99 + "ms 超过阈值 1500ms 应当告警");
        assertEquals(realP99, events.get(0).observed(), 1e-6, "observed 必须是 meter 里的真实 P99");
        assertEquals(1_500d, events.get(0).threshold(), 1e-9);
        assertTrue(events.get(0).detail().contains("samples=60"),
                "samples 是全部 timer 的累计 count 之和：" + events.get(0).detail());
        assertTrue(events.get(0).detail().contains("p99="), "detail 应写明分位值：" + events.get(0).detail());
    }

    @Test
    @DisplayName("2a'：多个 uri 命中时取最坏（最大）分位，而不是平均")
    void takesWorstCaseAcrossTimers() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        p99Timer(registry, "/api/fast", 50, 10L);
        p99Timer(registry, "/api/slow", 10, 3_000L);
        double slowP99 = p99Of(registry, "/api/slow");
        double fastP99 = p99Of(registry, "/api/fast");

        assertTrue(slowP99 > fastP99 * 10, "前提：慢接口分位显著高于快接口（" + slowP99 + " vs " + fastP99 + "）");

        // 阈值卡在两个分位之间：只有取"最坏"才会触发，取平均或者随便挑一个都可能不报
        double threshold = fastP99 + (slowP99 - fastP99) / 2d;
        AlertEngine engine = new AlertEngine(registry, properties(p99Rule(threshold, 20)), List.of(recorder), cooldownStore());
        engine.tick();

        assertEquals(1, events.size(), "慢接口的 P99 应该把整体拉过阈值");
        assertEquals(Math.max(slowP99, fastP99), events.get(0).observed(), 1e-6);
    }

    @Test
    @DisplayName("2b：样本数 < minSamples 时不触发，哪怕 P99 已经超标")
    void doesNotBreachBelowMinSamples() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        p99Timer(registry, "/api/slow", 49, 2_000L);
        assertTrue(p99Of(registry, "/api/slow") > 1_500d, "前提：P99 已超标");

        AlertEngine engine = new AlertEngine(registry, properties(p99Rule(1_500d, 50)), List.of(recorder), cooldownStore());
        engine.tick();

        assertTrue(events.isEmpty(), "49 个样本 < minSamples=50，不应告警");
    }

    @Test
    @DisplayName("2c：P99 低于阈值不告警；恰好等于阈值也不告警（严格大于）")
    void doesNotBreachAtOrBelowThreshold() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        p99Timer(registry, "/api/ok", 60, 1_000L);
        double realP99 = p99Of(registry, "/api/ok");

        AlertEngine above = new AlertEngine(registry, properties(p99Rule(realP99 + 1d, 50)), List.of(recorder), cooldownStore());
        above.tick();
        assertTrue(events.isEmpty(), "阈值比真实 P99 高 1ms，不应告警");

        // 边界：阈值恰好等于真实 P99
        AlertEngine boundary = new AlertEngine(registry, properties(p99Rule(realP99, 50)), List.of(recorder), cooldownStore());
        boundary.tick();
        assertTrue(events.isEmpty(), "恰好等于阈值不触发，实际 P99=" + realP99);

        // 反向确认：阈值比真实 P99 低 1ms 就一定告警，证明上面不是"永远不报"
        AlertEngine below = new AlertEngine(registry, properties(p99Rule(realP99 - 1d, 50)), List.of(recorder), cooldownStore());
        below.tick();
        assertEquals(1, events.size(), "阈值比真实 P99 低 1ms 应当告警");
    }

    @Test
    @DisplayName("2d：没配 publishPercentiles 时引擎不抛异常也不告警（fail-safe）")
    void noPercentilePublishedIsFailSafe() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Timer plain = registry.timer(METER, "uri", "/api/plain"); // 未发布任何分位
        for (int i = 0; i < 100; i++) {
            plain.record(Duration.ofMillis(5_000L));
        }
        assertEquals(0, plain.takeSnapshot().percentileValues().length, "前提：该 timer 不含任何分位数据");
        assertTrue(plain.count() >= 50, "前提：样本数已过门槛，排除'因为样本不足才不报'");

        AlertEngine engine = new AlertEngine(registry, properties(p99Rule(1_500d, 50)), List.of(recorder), cooldownStore());
        assertDoesNotThrow(engine::tick, "百分位缺失不能抛异常");
        assertTrue(events.isEmpty(), "没有任何分位数据时一律不告警");
    }

    @Test
    @DisplayName("2d'：meter 完全不存在时也不抛异常、不告警")
    void missingMeterIsFailSafe() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AlertEngine engine = new AlertEngine(registry, properties(p99Rule(1_500d, 50)), List.of(recorder), cooldownStore());
        assertDoesNotThrow(engine::tick);
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("percentile 为 null 时按 P99 处理，与显式写 0.99 行为一致")
    void nullPercentileFallsBackToP99() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        p99Timer(registry, "/api/slow", 60, 2_000L);
        double realP99 = p99Of(registry, "/api/slow");

        AlertRule nullPercentile = new AlertRule("http-p99-latency", AlertLevel.WARN,
                AlertMetricKind.PERCENTILE_MS, METER, Map.of(), null, 1_500d, 300, 600, 50, null);
        assertEquals(0.99d, nullPercentile.percentileOrDefault(), 1e-9);

        AlertEngine engine = new AlertEngine(registry, properties(nullPercentile), List.of(recorder), cooldownStore());
        engine.tick();

        assertEquals(1, events.size());
        assertEquals(realP99, events.get(0).observed(), 1e-6);
    }

    @Test
    @DisplayName("冷却是按规则生效的：P99 持续超标，冷却期内只告警一次")
    void cooldownSuppressesRepeatedPercentileAlerts() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        p99Timer(registry, "/api/slow", 60, 2_000L);

        AlertEngine engine = new AlertEngine(registry, properties(p99Rule(1_500d, 50)), List.of(recorder), cooldownStore());
        engine.tick();
        engine.tick();
        assertEquals(1, events.size(), "600 秒冷却期内第二次 tick 不应重复告警");
    }

    private static MonitorProperties properties(AlertRule rule) {
        MonitorProperties properties = new MonitorProperties();
        properties.getAlert().getRules().add(rule);
        return properties;
    }
}
