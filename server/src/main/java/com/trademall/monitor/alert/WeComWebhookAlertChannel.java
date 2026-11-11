package com.trademall.monitor.alert;

import com.trademall.monitor.config.MonitorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 企业微信群机器人渠道：POST {@code {"msgtype":"markdown","markdown":{"content":"..."}}}。
 *
 * <p>刻意把 {@code enabled=false} 或 webhook 为空视为"整条渠道不存在"：不构造请求、不发网络调用。
 * 发送失败只 log.warn —— 告警渠道故障不能反过来拖垮业务线程。
 */
@Component
public class WeComWebhookAlertChannel implements AlertChannel, ActiveChannel {

    private static final Logger log = LoggerFactory.getLogger(WeComWebhookAlertChannel.class);
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final MonitorProperties properties;
    private final RestClient.Builder restClientBuilder;
    private volatile RestClient restClient;

    public WeComWebhookAlertChannel(MonitorProperties properties, RestClient.Builder restClientBuilder) {
        this.properties = properties;
        this.restClientBuilder = restClientBuilder;
    }

    @Override
    public String name() {
        return "wecom";
    }

    @Override
    public boolean isActive() {
        return properties != null && properties.getAlert().getChannels().getWecom().isActive();
    }

    @Override
    public void send(AlertEvent event) {
        if (event == null || !isActive()) {
            return;
        }
        String webhook = properties.getAlert().getChannels().getWecom().getWebhook();
        try {
            Map<String, Object> markdown = new LinkedHashMap<>();
            markdown.put("content", render(event));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msgtype", "markdown");
            body.put("markdown", markdown);

            client().post()
                    .uri(webhook)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RuntimeException e) {
            log.warn("ALERT wecom send failed ruleId={} error={}", event.ruleId(), e.toString());
        }
    }

    private RestClient client() {
        RestClient current = restClient;
        if (current == null) {
            synchronized (this) {
                current = restClient;
                if (current == null) {
                    current = restClientBuilder.build();
                    restClient = current;
                }
            }
        }
        return current;
    }

    private static String render(AlertEvent event) {
        String level = event.level() == AlertLevel.CRITICAL ? "CRITICAL" : "WARN";
        String emoji = event.level() == AlertLevel.CRITICAL ? "<font color=\"warning\">" : "<font color=\"comment\">";
        StringBuilder sb = new StringBuilder(160);
        sb.append("### ").append(emoji).append(level).append("</font> TradeMall 告警\n");
        sb.append("> 规则：**").append(event.ruleId()).append("**\n");
        sb.append("> 指标：").append(event.title()).append("\n");
        sb.append("> 观测值：**").append(format(event.observed())).append("**（阈值 ").append(format(event.threshold())).append("）\n");
        if (event.detail() != null && !event.detail().isBlank()) {
            sb.append("> 详情：").append(event.detail()).append("\n");
        }
        sb.append("> 时间：").append(event.occurredAt() == null ? "-" : TIME_FORMAT.format(event.occurredAt()));
        return sb.toString();
    }

    private static String format(double value) {
        return String.format(java.util.Locale.ROOT, "%.4f", value);
    }
}
