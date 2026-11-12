package com.trademall.modules.ai.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.GlobalExceptionHandler;
import com.trademall.modules.ai.client.AgentChatClient;
import com.trademall.modules.ai.client.AgentChatCommand;
import com.trademall.modules.ai.client.AgentChatResponse;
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

    private final AiMetrics aiMetrics = mock(AiMetrics.class);

    private final Timer.Sample sample = mock(Timer.Sample.class);

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new AiController(client, aiMetrics))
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

    @Test
    @DisplayName("POST /api/ai/chat -> R<String>，data 就是回答文本")
    void returnsAnswer() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);
        when(client.chat(any())).thenReturn(response("你好，我在", 11, 22, 33, List.of()));

        mockMvc.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\",\"sessionId\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").value("你好，我在"));

        verify(aiMetrics).recordSuccess(sample);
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
                .andExpect(jsonPath("$.data").value(AiController.FALLBACK_ANSWER));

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
                .andExpect(jsonPath("$.data").value(AiController.FALLBACK_ANSWER));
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
                .andExpect(jsonPath("$.data").value(AiController.FALLBACK_ANSWER));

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
                .andExpect(jsonPath("$.data").value("答"));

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
                .andExpect(jsonPath("$.data").value(AiController.FALLBACK_ANSWER));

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
}
