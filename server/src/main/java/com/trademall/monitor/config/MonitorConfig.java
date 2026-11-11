package com.trademall.monitor.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 把 {@link MonitorProperties} 注册进容器。
 *
 * <p>刻意不放在 {@code TradeMallApplication} 上用 {@code @ConfigurationPropertiesScan}：
 * 启动类只承担 {@code @EnableScheduling}，配置注册留在监控模块内部，边界更干净。
 */
@Configuration
@EnableConfigurationProperties(MonitorProperties.class)
public class MonitorConfig {
}
