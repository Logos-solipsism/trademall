package com.trademall.monitor.config;

import com.trademall.monitor.alert.AlertLevel;
import com.trademall.monitor.alert.AlertMetricKind;
import com.trademall.monitor.alert.AlertRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用真实的 application.yml 做一次绑定，证伪"yml 键名和 Java 字段对不上"这类沉默失败。
 * 不启动 Spring 上下文，不连任何外部依赖。
 */
class MonitorPropertiesBindingTest {

    private static Binder binder() throws Exception {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));
        MutablePropertySources propertySources = new MutablePropertySources();
        sources.forEach(propertySources::addLast);
        return new Binder(
                ConfigurationPropertySources.from(propertySources),
                new PropertySourcesPlaceholdersResolver(propertySources),
                null,
                null);
    }

    private static MonitorProperties bindRealYaml() throws Exception {
        return binder().bind("trademall.monitor", Bindable.of(MonitorProperties.class))
                .orElseThrow(() -> new AssertionError("application.yml 里没有可绑定的 trademall.monitor 段"));
    }

    @Test
    @DisplayName("真实 application.yml 能绑出 6 条规则，未配置的 webhook 走默认空串")
    void bindsRealApplicationYaml() throws Exception {
        MonitorProperties properties = bindRealYaml();

        assertTrue(properties.isEnabled(), "MONITOR_ENABLED 未设置时应取默认 true");
        assertEquals(30_000L, properties.getAlert().getCheckIntervalMillis());
        assertFalse(properties.getAlert().getChannels().getWecom().isEnabled(),
                "WECOM_ALERT_ENABLED 未设置时应取默认 false");
        assertEquals("", properties.getAlert().getChannels().getWecom().getWebhook());
        assertFalse(properties.getAlert().getChannels().getWecom().isActive());

        List<AlertRule> rules = properties.getAlert().getRules();
        assertEquals(6, rules.size(), "yml 里声明了 6 条规则（原 5 条 + http-p99-latency）");
        assertEquals(List.of("ai-chat-error-rate", "ai-chat-avg-latency", "mq-dlq",
                        "mq-consume-error-rate", "http-5xx-rate", "http-p99-latency"),
                rules.stream().map(AlertRule::id).toList());
    }

    @Test
    @DisplayName("每条规则的枚举/阈值/窗口字段都按 kebab-case 绑定到位")
    void bindsRuleFields() throws Exception {
        List<AlertRule> rules = bindRealYaml().getAlert().getRules();

        AlertRule errorRate = rules.get(0);
        assertEquals(AlertLevel.CRITICAL, errorRate.level());
        assertEquals(AlertMetricKind.ERROR_RATE, errorRate.kind());
        assertEquals("trademall.ai.chat", errorRate.meter());
        assertEquals(0.2d, errorRate.threshold(), 1e-9);
        assertEquals(300, errorRate.windowSeconds());
        assertEquals(600, errorRate.cooldownSeconds());
        assertEquals(10, errorRate.minSamples());
        assertNotNull(errorRate.tags());

        AlertRule latency = rules.get(1);
        assertEquals(AlertMetricKind.AVG_LATENCY_MS, latency.kind());
        assertEquals(8000d, latency.threshold(), 1e-9);
        assertEquals(5, latency.minSamples());

        AlertRule dlq = rules.get(2);
        assertEquals(AlertMetricKind.COUNT, dlq.kind());
        assertEquals("trademall.mq.dlq", dlq.meter());
        assertEquals(0d, dlq.threshold(), 1e-9);
        assertEquals(1, dlq.minSamples());
        assertEquals(300, dlq.cooldownSeconds());

        AlertRule http = rules.get(4);
        assertEquals("http.server.requests", http.meter());
        assertEquals(Map.of("outcome", "SERVER_ERROR"), http.numeratorTags(),
                "numerator-tags 必须绑成 outcome=SERVER_ERROR");
        assertEquals(0.05d, http.threshold(), 1e-9);
        assertEquals(20, http.minSamples());
        assertNull(http.percentile(), "没写 percentile 的规则应为 null（引擎按 P99 兜底）");
    }

    @Test
    @DisplayName("2e：yml 里的 percentile 能绑到 AlertRule.percentile，P99 规则各字段到位")
    void bindsPercentileField() throws Exception {
        // 绑定源就是真实的 server/src/main/resources/application.yml（走 classpath），不是测试专用 yml
        AlertRule p99 = bindRealYaml().getAlert().getRules().get(5);

        assertEquals("http-p99-latency", p99.id());
        assertEquals(AlertLevel.WARN, p99.level());
        assertEquals(AlertMetricKind.PERCENTILE_MS, p99.kind());
        assertEquals("http.server.requests", p99.meter());
        assertNotNull(p99.percentile(), "percentile 必须绑出 Double，而不是 null");
        assertEquals(0.99d, p99.percentile(), 1e-9);
        assertEquals(0.99d, p99.percentileOrDefault(), 1e-9);
        assertEquals(1500d, p99.threshold(), 1e-9);
        assertEquals(300, p99.windowSeconds());
        assertEquals(600, p99.cooldownSeconds());
        assertEquals(50, p99.minSamples());
    }

    @Test
    @DisplayName("yml 配了 distribution.percentiles：http.server.requests 与 trademall.ai.chat 都在")
    void bindsDistributionPercentiles() throws Exception {
        Binder binder = binder();

        assertEquals("0.5,0.95,0.99",
                binder.bind("management.metrics.distribution.percentiles.http.server.requests",
                        Bindable.of(String.class)).orElse(null));
        assertEquals("0.99",
                binder.bind("management.metrics.distribution.percentiles.trademall.ai.chat",
                        Bindable.of(String.class)).orElse(null));
    }

    @Test
    @DisplayName("management 段暴露 health/info/metrics，健康详情不外泄，meter 统一带 application 标签")
    void bindsManagementSection() throws Exception {
        Binder binder = binder();

        assertEquals("health,info,metrics",
                binder.bind("management.endpoints.web.exposure.include", Bindable.of(String.class)).orElse(null));
        assertEquals("never",
                binder.bind("management.endpoint.health.show-details", Bindable.of(String.class)).orElse(null));
        assertEquals("trademall-server",
                binder.bind("management.metrics.tags.application", Bindable.of(String.class)).orElse(null));
    }
}
