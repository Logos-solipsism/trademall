package com.trademall.monitor.alert;

import com.trademall.monitor.config.MonitorProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 企业微信渠道的三条硬约束：没配置就不发、配好了按群机器人协议发、发失败不抛。
 * 用 MockRestServiceServer 而不是真实网络，断言"有没有发生请求"这件事本身。
 */
class WeComWebhookAlertChannelTest {

    private static final String WEBHOOK = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=test-key";

    @Test
    @DisplayName("webhook 为空时不发任何请求")
    void blankWebhookSendsNothing() {
        MonitorProperties properties = properties(true, "");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        WeComWebhookAlertChannel channel = new WeComWebhookAlertChannel(properties, builder);

        channel.send(event());

        // 没有 expect 的情况下，一旦真的发生请求，verify 会直接失败
        server.verify();
    }

    @Test
    @DisplayName("enabled=false 时即使 webhook 配好了也不发请求")
    void disabledSendsNothing() {
        MonitorProperties properties = properties(false, WEBHOOK);
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        WeComWebhookAlertChannel channel = new WeComWebhookAlertChannel(properties, builder);

        channel.send(event());

        server.verify();
    }

    @Test
    @DisplayName("启用后按群机器人协议 POST markdown 消息")
    void activeChannelPostsMarkdown() {
        MonitorProperties properties = properties(true, WEBHOOK);
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(WEBHOOK))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.msgtype").value("markdown"))
                .andExpect(jsonPath("$.markdown.content").isString())
                .andRespond(withSuccess("{\"errcode\":0}", MediaType.APPLICATION_JSON));
        WeComWebhookAlertChannel channel = new WeComWebhookAlertChannel(properties, builder);

        channel.send(event());

        server.verify();
    }

    @Test
    @DisplayName("发送失败只记日志，不把异常抛给调用方")
    void sendFailureIsSwallowed() {
        MonitorProperties properties = properties(true, WEBHOOK);
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(WEBHOOK))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        WeComWebhookAlertChannel channel = new WeComWebhookAlertChannel(properties, builder);

        assertDoesNotThrow(() -> channel.send(event()));
        server.verify();
    }

    @Test
    @DisplayName("isActive 只有开关打开且 webhook 非空才是 true")
    void isActiveReflectsConfig() {
        RestClient.Builder builder = RestClient.builder();

        org.junit.jupiter.api.Assertions.assertFalse(
                new WeComWebhookAlertChannel(properties(true, ""), builder).isActive());
        org.junit.jupiter.api.Assertions.assertFalse(
                new WeComWebhookAlertChannel(properties(false, WEBHOOK), builder).isActive());
        org.junit.jupiter.api.Assertions.assertTrue(
                new WeComWebhookAlertChannel(properties(true, WEBHOOK), builder).isActive());
    }

    private static MonitorProperties properties(boolean enabled, String webhook) {
        MonitorProperties properties = new MonitorProperties();
        properties.getAlert().getChannels().getWecom().setEnabled(enabled);
        properties.getAlert().getChannels().getWecom().setWebhook(webhook);
        return properties;
    }

    private static AlertEvent event() {
        return new AlertEvent("ai-chat-error-rate", AlertLevel.CRITICAL, "ERROR_RATE trademall.ai.chat",
                "window=300s samples=40 failures=12", 0.3d, 0.2d, Instant.parse("2026-01-01T00:00:00Z"));
    }
}
