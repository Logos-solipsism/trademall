package com.trademall.monitor.config;

import com.trademall.monitor.alert.AlertChannel;
import com.trademall.monitor.alert.AlertEngine;
import com.trademall.monitor.alert.LogAlertChannel;
import com.trademall.monitor.alert.WeComWebhookAlertChannel;
import com.trademall.monitor.metrics.AiMetrics;
import com.trademall.monitor.metrics.MqMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 只装载监控模块自身的 bean，不起整个 Spring Boot 应用（不连 MySQL / Redis / RocketMQ）。
 * 断言"配置类真的把属性注册进容器""引擎能拿到全部渠道"这两件事没有沉默失败。
 */
class MonitorWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(io.micrometer.core.instrument.MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(RestClient.Builder.class, RestClient::builder)
            // AlertEngine 的冷却判定依赖共享存储（多实例防重复告警），
            // 这里只验证装配，不验证 Redis 行为，给一个 mock 即可（不连真实 Redis）。
            .withBean(org.springframework.data.redis.core.StringRedisTemplate.class,
                    () -> org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class))
            .withUserConfiguration(MonitorConfig.class, AiMetrics.class, MqMetrics.class,
                    AlertEngine.class, LogAlertChannel.class, WeComWebhookAlertChannel.class);

    @Test
    @DisplayName("MonitorConfig 把 MonitorProperties 注册成 bean，引擎与两个指标类都能装配")
    void wiringRegistersBeans() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(MonitorProperties.class);
            assertThat(context).hasSingleBean(AlertEngine.class);
            assertThat(context).hasSingleBean(AiMetrics.class);
            assertThat(context).hasSingleBean(MqMetrics.class);
            assertThat(context).hasSingleBean(LogAlertChannel.class);
            assertThat(context).hasSingleBean(WeComWebhookAlertChannel.class);
        });
    }

    @Test
    @DisplayName("两个渠道都作为 AlertChannel 注入给引擎；默认配置下 wecom 不活跃")
    void engineSeesBothChannels() {
        runner.run(context -> {
            assertThat(context).getBeans(AlertChannel.class).hasSize(2);
            assertThat(context.getBean(WeComWebhookAlertChannel.class).isActive()).isFalse();
            assertThat(context.getBean(MonitorProperties.class).getAlert().getRules()).isEmpty();
        });
    }

    @Test
    @DisplayName("配置项可通过环境变量前缀覆盖：关闭开关后属性绑定为 false")
    void propertiesOverrideFromEnvironment() {
        runner.withPropertyValues("trademall.monitor.enabled=false")
                .run(context -> assertThat(context.getBean(MonitorProperties.class).isEnabled()).isFalse());
    }

    @Test
    @DisplayName("只加载真实配置类、不手工补 RestClient.Builder 时，WeComWebhookAlertChannel 仍能装配")
    void weComChannelWiresWithoutManualRestClientBuilder() {
        new ApplicationContextRunner()
                .withUserConfiguration(MonitorConfig.class, WeComWebhookAlertChannel.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RestClient.Builder.class);
                    assertThat(context).hasSingleBean(WeComWebhookAlertChannel.class);
                });
    }
}
