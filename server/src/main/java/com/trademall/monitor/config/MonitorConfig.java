package com.trademall.monitor.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * 把 {@link MonitorProperties} 注册进容器。
 *
 * <p>刻意不放在 {@code TradeMallApplication} 上用 {@code @ConfigurationPropertiesScan}：
 * 启动类只承担 {@code @EnableScheduling}，配置注册留在监控模块内部，边界更干净。
 */
@Configuration
@EnableConfigurationProperties(MonitorProperties.class)
public class MonitorConfig {

    /**
     * 显式提供 {@link RestClient.Builder}。
     *
     * <p>Boot 4 把自动配置拆成了独立模块，{@code RestClient.Builder} 的自动配置在
     * {@code spring-boot-restclient} 里；本工程的 {@code spring-boot-starter-web} 并不传递引入它，
     * 所以容器里没有这个 bean。{@link com.trademall.monitor.alert.WeComWebhookAlertChannel}
     * 仍按构造注入依赖它，且 {@code MonitorWiringTest} 此前用 {@code withBean} 手工补了实例，
     * 掩盖了真实启动时的缺失。
     *
     * <p>这里用 {@code RestClient.builder()} 提供默认 builder，而不是新增 pom 依赖或让渠道类自己
     * new：前者会破坏 {@code mvn -o} 离线构建，后者会把 HTTP 客户端的装配细节埋回业务组件里。
     */
    @Bean
    public RestClient.Builder restClientBuilder() {
        return RestClient.builder();
    }
}
