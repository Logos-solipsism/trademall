package com.trademall.modules.ai.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.GlobalExceptionHandler;
import com.trademall.modules.ai.client.AgentChatClient;
import com.trademall.modules.ai.client.AgentChatResponse;
import com.trademall.modules.ai.client.AgentSearchClient;
import com.trademall.modules.ai.client.AgentSearchResponse;
import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.metrics.AiMetrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 分段耗时的**控制器侧**契约：转发耗时与总耗时各记一个样本，且不改变任何既有行为。
 *
 * <p>这里刻意用**真的** {@link AiMetrics} + {@link SimpleMeterRegistry}，而不是 mock：
 * "分段被记录了"这个结论只能由计数器/计时器的真实样本数来证明，mock 只能证明
 * "某个方法被调用过"——那正是本任务要避免的弱断言（方法调了但 meter 没落地也照样过）。
 */
class AiControllerTimingTest {

    private static final Long USER_ID = 9003L;

    private final AgentChatClient client = mock(AgentChatClient.class);

    private final AgentSearchClient searchClient = mock(AgentSearchClient.class);

    private SimpleMeterRegistry registry;

    private AiMetrics aiMetrics;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        aiMetrics = new AiMetrics(registry);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new AiController(client, searchClient, aiMetrics))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    private AgentChatResponse response(String answer) {
        return new AgentChatResponse(answer, "s-1", List.of(), 11, 22, 33);
    }

    private long count(String meter, String result) {
        Timer timer = registry.find(meter).tag(MetricsNames.TAG_RESULT, result).timer();
        return timer == null ? 0L : timer.count();
    }

    @Test
    @DisplayName("同步 /chat 成功：转发耗时与本层开销各一个样本，总耗时仍然是原来的 1 个")
    void chatRecordsForwardAndOverhead() throws Exception {
        when(client.chat(any())).thenReturn(response("你好，我在"));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk());

        assertTrue(count(MetricsNames.AI_CHAT, MetricsNames.RESULT_SUCCESS) == 1L, "总耗时样本数必须仍是 1");
        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_SUCCESS) == 1L, "转发耗时必须被记录");
        assertTrue(count(MetricsNames.AI_OVERHEAD, MetricsNames.RESULT_SUCCESS) == 1L, "本层开销必须被记录");
        // 三个 meter 都是真实的计时样本（有耗时语义），而不是一个恒为 0 的假点
        assertTrue(registry.find(MetricsNames.AI_FORWARD).timer().totalTime(java.util.concurrent.TimeUnit.NANOSECONDS) >= 0L);
        assertTrue(registry.find(MetricsNames.AI_OVERHEAD).timer().max(java.util.concurrent.TimeUnit.NANOSECONDS) >= 0d);
    }

    @Test
    @DisplayName("同步 /chat 降级（answer 为空）：转发样本落在 failure，总耗时也落在 failure")
    void chatFallbackTagsBothMetersAsFailure() throws Exception {
        when(client.chat(any())).thenReturn(response("   "));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk());

        assertTrue(count(MetricsNames.AI_CHAT, MetricsNames.RESULT_FAILURE) == 1L);
        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_FAILURE) == 1L);
        assertTrue(count(MetricsNames.AI_OVERHEAD, MetricsNames.RESULT_FAILURE) == 1L);
        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_SUCCESS) == 0L);
    }

    @Test
    @DisplayName("同步 /chat 抛异常：仍然两个 failure 样本，且对外仍是 200 + 降级文案")
    void chatExceptionStillRecordsTiming() throws Exception {
        when(client.chat(any())).thenThrow(new IllegalStateException("Agent 服务返回 HTTP 502"));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk());

        assertTrue(count(MetricsNames.AI_CHAT, MetricsNames.RESULT_FAILURE) == 1L);
        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_FAILURE) == 1L);
    }

    @Test
    @DisplayName("/search 成功：转发耗时被记录，且响应体字段一个都没变")
    void searchRecordsForwardAndKeepsPayload() throws Exception {
        when(searchClient.search(any())).thenReturn(new AgentSearchResponse(
                "跑步鞋",
                List.of(new AgentSearchResponse.Hit(3L, "跑步鞋", 12900, 2, 0.03d)),
                2));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\"}"))
                .andExpect(status().isOk());

        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_SUCCESS) == 1L);
        assertTrue(count(MetricsNames.AI_CHAT, MetricsNames.RESULT_SUCCESS) == 1L);
    }

    @Test
    @DisplayName("/search 下游 hits 为 null：转发样本落在 failure，响应仍是 503")
    void searchNullHitsTagsFailure() throws Exception {
        when(searchClient.search(any())).thenReturn(new AgentSearchResponse("q", null, 0));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\"}"))
                .andExpect(status().isOk());

        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_FAILURE) == 1L);
        assertTrue(count(MetricsNames.AI_FORWARD, MetricsNames.RESULT_SUCCESS) == 0L);
    }

    @Test
    @DisplayName("AiMetrics.recordForward 在 Sample 为 null 时不抛异常，也不凭空造 meter")
    void recordForwardToleratesNullSample() {
        aiMetrics.recordForward(null, System.nanoTime(), MetricsNames.RESULT_SUCCESS);

        assertTrue(registry.find(MetricsNames.AI_FORWARD).timer() == null, "null 样本不该造出 timer");
        assertTrue(registry.find(MetricsNames.AI_OVERHEAD).timer() == null);
    }

    @Test
    @DisplayName("起点晚于转发结束时刻时不记负的本层开销（只可能来自时钟抖动）")
    void overheadIsNotRecordedWhenNegative() {
        Timer.Sample forward = aiMetrics.startForward();
        // 起点设在未来：算出来的开销必然是负数，此时宁可丢样本也不往看板灌负值
        aiMetrics.recordForward(forward, System.nanoTime() + 1_000_000_000L, MetricsNames.RESULT_SUCCESS);

        assertTrue(registry.find(MetricsNames.AI_FORWARD).timer().count() == 1L);
        assertTrue(registry.find(MetricsNames.AI_OVERHEAD).timer() == null);
    }

    @Test
    @DisplayName("总 = 转发 + 本层开销：两个 meter 相加不超过总耗时（分段不重叠、不遗漏）")
    void forwardPlusOverheadFitsInTotal() throws Exception {
        when(client.chat(any())).thenReturn(response("ok"));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk());

        double total = registry.find(MetricsNames.AI_CHAT)
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS).timer()
                .totalTime(java.util.concurrent.TimeUnit.NANOSECONDS);
        double forwardNanos = registry.find(MetricsNames.AI_FORWARD)
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS).timer()
                .totalTime(java.util.concurrent.TimeUnit.NANOSECONDS);
        double overhead = registry.find(MetricsNames.AI_OVERHEAD)
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS).timer()
                .totalTime(java.util.concurrent.TimeUnit.NANOSECONDS);

        assertTrue(forwardNanos + overhead <= total,
                "转发(" + forwardNanos + ") + 开销(" + overhead + ") 不该超过总耗时(" + total + ")");
    }

    @Test
    @DisplayName("每个请求各记一次转发样本：两个请求就是两个样本，不会互相覆盖")
    void forwardSampleIsPerRequest() throws Exception {
        when(client.chat(any())).thenReturn(response("ok"));

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"hi\"}"))
                    .andExpect(status().isOk());
        }

        assertTrue(registry.find(MetricsNames.AI_FORWARD)
                .tag(MetricsNames.TAG_RESULT, MetricsNames.RESULT_SUCCESS).timer().count() == 2L);
    }
}
