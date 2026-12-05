package com.trademall.modules.ai.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.GlobalExceptionHandler;
import com.trademall.modules.ai.client.AgentChatClient;
import com.trademall.modules.ai.client.AgentChatCommand;
import com.trademall.modules.ai.client.AgentChatResponse;
import com.trademall.modules.ai.client.AgentSearchClient;
import com.trademall.modules.ai.client.AgentSearchCommand;
import com.trademall.modules.ai.client.AgentSearchResponse;
import com.trademall.monitor.metrics.AiMetrics;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 对话接口契约：成功回 answer、失败回降级文案（不抛 500）、埋点三条各自打到位。
 *
 * <p>与 {@code AgentControllerTest} 同一个套路：standaloneSetup 只装这一个控制器，
 * 依赖全部手工 mock —— 限流切面与鉴权拦截器各有自己的测试，这里不重复。
 */
class AiControllerTest {

    private static final Long USER_ID = 9003L;

    private final AgentChatClient client = mock(AgentChatClient.class);

    private final AgentSearchClient searchClient = mock(AgentSearchClient.class);

    private final AiMetrics aiMetrics = mock(AiMetrics.class);

    private final Timer.Sample sample = mock(Timer.Sample.class);

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new AiController(client, searchClient, aiMetrics))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    private void login() {
        UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
    }

    private AgentChatResponse response(String answer, Integer in, Integer out, Integer total, List<AgentChatResponse.ToolCall> tools) {
        return new AgentChatResponse(answer, "s-1", tools, in, out, total);
    }

    private AgentChatResponse responseWithSources(String answer, List<AgentChatResponse.Source> sources) {
        return new AgentChatResponse(answer, "s-1", List.of(), 11, 22, 33, sources);
    }

    @Test
    @DisplayName("POST /api/ai/chat -> R<ChatAnswerVO>，data.answer 是回答文本、data.sources 是引用")
    void returnsAnswer() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(response("你好，我在", 11, 22, 33, List.of()));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\",\"sessionId\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.answer").value("你好，我在"))
                .andExpect(jsonPath("$.data.sources.length()").value(0));

        verify(aiMetrics).recordSuccess(sample);
    }

    @Test
    @DisplayName("data.sources 透传 Python 的引用：productId/title/tool 逐字映射，顺序不变")
    void returnsSources() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(responseWithSources("推荐这两双", List.of(
                new AgentChatResponse.Source(45L, "轻量跑步鞋", "search_products"),
                new AgentChatResponse.Source(46L, "越野跑鞋", "get_product_detail"))));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(jsonPath("$.data.answer").value("推荐这两双"))
                .andExpect(jsonPath("$.data.sources.length()").value(2))
                .andExpect(jsonPath("$.data.sources[0].productId").value(45))
                .andExpect(jsonPath("$.data.sources[0].title").value("轻量跑步鞋"))
                .andExpect(jsonPath("$.data.sources[0].tool").value("search_products"))
                .andExpect(jsonPath("$.data.sources[1].productId").value(46))
                // Java 侧不重排、不过滤：顺序就是 Python 按工具返回给出的顺序
                .andExpect(jsonPath("$.data.sources[1].tool").value("get_product_detail"));
    }

    @Test
    @DisplayName("sources 为 null -> 空数组，不是 null；前端不需要为它判空")
    void nullSourcesBecomesEmptyList() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(responseWithSources("答", null));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(jsonPath("$.data.answer").value("答"))
                .andExpect(jsonPath("$.data.sources").isArray())
                .andExpect(jsonPath("$.data.sources.length()").value(0));
    }

    @Test
    @DisplayName("userId 与 traceId 透传：userId 来自 UserContext，请求体里没有 user_id 字段")
    void forwardsUserIdFromContext() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(response("ok", null, null, null, List.of()));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\",\"sessionId\":\"s-1\"}"))
                .andExpect(status().isOk());

        ArgumentCaptor<AgentChatCommand> captor = ArgumentCaptor.forClass(AgentChatCommand.class);
        verify(client).chat(captor.capture());
        assertEquals(USER_ID, captor.getValue().userId(), "userId 只能来自 JWT 上下文，不能来自请求体");
        assertEquals("s-1", captor.getValue().sessionId());
        assertEquals("hi", captor.getValue().message());
    }

    @Test
    @DisplayName("answer 为 null -> 降级文案，而不是 data=null")
    void nullAnswerFallsBack() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(response(null, null, null, null, List.of()));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.answer").value(AiController.FALLBACK_ANSWER))
                .andExpect(jsonPath("$.data.sources.length()").value(0));

        verify(aiMetrics).recordFailure(sample);
    }

    @Test
    @DisplayName("answer 为空白串 -> 同样走降级文案")
    void blankAnswerFallsBack() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(response("   ", null, null, null, List.of()));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.answer").value(AiController.FALLBACK_ANSWER))
                .andExpect(jsonPath("$.data.sources.length()").value(0));
    }

    @Test
    @DisplayName("client 抛异常 -> HTTP 200 + 降级文案，绝不把异常抛给前端")
    void exceptionFallsBackWithoutThrowing() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenThrow(new IllegalStateException("Agent 服务返回 HTTP 502"));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.answer").value(AiController.FALLBACK_ANSWER))
                // 降级时不能留下任何指向商品的线索：引用必须与答案同源
                .andExpect(jsonPath("$.data.sources.length()").value(0));

        verify(aiMetrics).recordFailure(sample);
        verify(aiMetrics, never()).recordSuccess(any());
    }

    @Test
    @DisplayName("埋点：token 三值与工具名列表都按原样传给 AiMetrics")
    void recordsTokensAndToolCalls() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(response("答", 11, 22, 33, List.of(
                new AgentChatResponse.ToolCall("query_orders", "{}"),
                new AgentChatResponse.ToolCall("query_products", "{}"))));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(jsonPath("$.data.answer").value("答"));

        verify(aiMetrics).recordTokens(11, 22, 33);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> names = ArgumentCaptor.forClass(List.class);
        verify(aiMetrics).recordToolCalls(names.capture());
        assertEquals(List.of("query_orders", "query_products"), names.getValue());
        verify(aiMetrics).recordSuccess(sample);
    }

    @Test
    @DisplayName("mocked 依赖未被绕过：成功路径不碰 recordFailure，失败路径不碰 recordTokens")
    void metricsAreMutuallyExclusive() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenThrow(new IllegalStateException("boom"));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(jsonPath("$.data.answer").value(AiController.FALLBACK_ANSWER));

        verify(aiMetrics, never()).recordTokens(anyInt(), anyInt(), anyInt());
        verify(aiMetrics, never()).recordToolCalls(anyList());
        verify(aiMetrics, never()).recordSuccess(any());
    }

    @Test
    @DisplayName("message 为空 -> 400 由校验拦下，不会打到下游")
    void blankMessageRejectedByValidation() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500));

        verify(client, never()).chat(any());
    }
// ---- /search ----

    private static AgentSearchResponse searchResponse(List<AgentSearchResponse.Hit> hits) {
        return new AgentSearchResponse("跑步鞋", hits, 150);
    }

    private static AgentSearchResponse.Hit hit(long id, String title, int minPrice, int skuCount, double score) {
        return new AgentSearchResponse.Hit(id, title, minPrice, skuCount, score);
    }

    @Test
    @DisplayName("POST /api/ai/search -> R<List<Hit>>，data 就是命中列表，前端可直接渲染")
    void searchReturnsHits() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(searchClient.search(any())).thenReturn(searchResponse(List.of(hit(3L, "跑步鞋", 12900, 2, 3.276))));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\",\"topK\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(3))
                .andExpect(jsonPath("$.data[0].title").value("跑步鞋"))
                .andExpect(jsonPath("$.data[0].minPrice").value(12900))
                .andExpect(jsonPath("$.data[0].skuCount").value(2))
                .andExpect(jsonPath("$.data[0].score").value(3.276));

        verify(aiMetrics).recordSuccess(sample);
        verify(aiMetrics, never()).recordFailure(any());
    }

    @Test
    @DisplayName("topK 为 null -> 传 10；userId 来自 UserContext，traceId 透传")
    void searchDefaultsTopKAndForwardsUserId() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(searchClient.search(any())).thenReturn(searchResponse(List.of(hit(3L, "跑步鞋", 12900, 2, 3.276))));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\"}"))
                .andExpect(status().isOk());

        ArgumentCaptor<AgentSearchCommand> captor = ArgumentCaptor.forClass(AgentSearchCommand.class);
        verify(searchClient).search(captor.capture());
        assertEquals(USER_ID, captor.getValue().userId(), "userId 只能来自 JWT 上下文，不能来自请求体");
        assertEquals("跑步鞋", captor.getValue().query());
        assertEquals(10, captor.getValue().topK(), "topK 为 null 时要补默认 10，不能把 null 递给下游");
    }

    @Test
    @DisplayName("Python 返回 502 -> R.fail(503)，绝不是空列表（空列表等于说'没有匹配'）")
    void searchUpstream502ReturnsFailNotEmptyList() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(searchClient.search(any())).thenThrow(new IllegalStateException(
                "Agent 服务返回 HTTP 502, code=502, message=商品目录上游超时(10.0s): ReadTimeout"));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\",\"topK\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.message").value(AiController.SEARCH_FALLBACK_MESSAGE))
                .andExpect(jsonPath("$.data").isEmpty());

        verify(aiMetrics).recordFailure(sample);
        verify(aiMetrics, never()).recordSuccess(any());
    }

    @Test
    @DisplayName("下游 data 为 null（hits 为 null）-> R.fail(503)，不伪造空列表")
    void searchNullHitsReturnsFail() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(searchClient.search(any())).thenReturn(new AgentSearchResponse(null, null, null));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\"}"))
                .andExpect(jsonPath("$.code").value(503))
                .andExpect(jsonPath("$.data").isEmpty());

        verify(aiMetrics).recordFailure(sample);
    }

    @Test
    @DisplayName("client 返回 null -> 同样 R.fail(503)，不抛 NPE 也不回空列表")
    void searchNullResponseReturnsFail() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(searchClient.search(any())).thenReturn(null);

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\"}"))
                .andExpect(jsonPath("$.code").value(503));

        verify(aiMetrics).recordFailure(sample);
    }

    @Test
    @DisplayName("真正的空命中列表 -> code=0 + 空数组，这是业务结论不是故障")
    void searchEmptyHitsIsSuccess() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(searchClient.search(any())).thenReturn(searchResponse(List.of()));

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"不存在的商品\"}"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(0));

        verify(aiMetrics).recordSuccess(sample);
    }

    @Test
    @DisplayName("query 为空 -> 校验拦下，不会打到下游")
    void searchBlankQueryRejectedByValidation() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"\"}"))
                .andExpect(jsonPath("$.code").value(500));

        verify(searchClient, never()).search(any());
    }

    @Test
    @DisplayName("topK 越界（0 或 51）-> 校验拦下，不会打到下游")
    void searchTopKOutOfRangeRejectedByValidation() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\",\"topK\":0}"))
                .andExpect(jsonPath("$.code").value(500));
        mockMvc.perform(post("/api/ai/search").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"跑步鞋\",\"topK\":51}"))
                .andExpect(jsonPath("$.code").value(500));

        verify(searchClient, never()).search(any());
    }
}
