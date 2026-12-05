package com.trademall.modules.ai.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.GlobalExceptionHandler;
import com.trademall.modules.ai.client.AgentChatClient;
import com.trademall.modules.ai.client.AgentSearchClient;
import com.trademall.monitor.metrics.AiMetrics;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 流式对话端点 /api/ai/chat/stream 的契约。
 *
 * <p>这里钉的是**转发层**该负责的事，不是 SSE 协议本身（那是 Python 侧的事）：
 * <ol>
 *   <li>控制器真的把下游的 delta 推出去，而不是攒完再发；</li>
 *   <li>下游失败时推 <b>error</b> 事件再结束——已经吐出去的字不会消失，也不会抛 500；</li>
 *   <li>老的 /api/ai/chat 契约一个字节都没变（那条路径不在这个文件里测，见 AiControllerTest）。</li>
 * </ol>
 */
class AiControllerStreamTest {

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

    /**
     * 等 worker 线程把 SseEmitter complete 掉。
     *
     * <p>控制器把下游读放在了单独的线程里（阻塞 IO 不能占 Tomcat 线程），
     * 所以 request().asyncStarted() 之后还要等它跑完——直接 asyncDispatch 会撞上
     * 「Async result was not set」。轮询比固定 sleep 稳：不依赖机器快慢。
     */
    private void awaitAsyncResult(MvcResult result) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (result.getRequest().getAsyncContext().getTimeout() >= 0
                    && isCompleted(result)) {
                return;
            }
            Thread.sleep(10);
        }
    }

    private boolean isCompleted(MvcResult result) {
        try {
            result.getRequest().getAsyncContext();
            // SseEmitter 完成后返回的响应已经带了内容；用「能否取到已写字节」近似判断
            return result.getResponse().getContentAsString().length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    @DisplayName("/chat/stream 把下游 delta 逐帧推出去，最后推 done 并 complete")
    void relaysDeltasAndDone() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        // 下游：吐两段文本，然后 done
        doAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            Consumer<com.trademall.modules.ai.client.AgentChatResponse> onDone = inv.getArgument(2);
            onDelta.accept("你好，");
            onDelta.accept("我在。");
            // done 帧现在带 usage 与 tool_calls，与同步路径埋点口径一致
            onDone.accept(new com.trademall.modules.ai.client.AgentChatResponse(
                    null, "s-42", java.util.List.of(), 11, 22, 33));
            return null;
        }).when(client).chatStream(any(), any(), any());

        MvcResult result = mockMvc.perform(post("/api/ai/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\",\"sessionId\":null}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        // 等 worker 线程把 emitter 跑完再 dispatch；不等会撞上「async result 还没 set」。
        awaitAsyncResult(result);

        String body = mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertTrue(body.contains("你好，"), body);
        assertTrue(body.contains("我在。"), body);
        assertTrue(body.contains("\"type\":\"delta\""), body);
        assertTrue(body.contains("\"type\":\"done\""), body);
        assertTrue(body.contains("s-42"), body);
        verify(aiMetrics).recordSuccess(sample);
    }

    @Test
    @DisplayName("done 帧带 sources，delta 帧结构不动")
    void doneFrameCarriesSources() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        doAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            Consumer<com.trademall.modules.ai.client.AgentChatResponse> onDone = inv.getArgument(2);
            onDelta.accept("推荐这两双");
            onDone.accept(new com.trademall.modules.ai.client.AgentChatResponse(
                    null, "s-7", java.util.List.of(), 11, 22, 33,
                    java.util.List.of(
                            new com.trademall.modules.ai.client.AgentChatResponse.Source(
                                    45L, "轻量跑步鞋", "search_products"),
                            new com.trademall.modules.ai.client.AgentChatResponse.Source(
                                    46L, "越野跑鞋", "get_product_detail"))));
            return null;
        }).when(client).chatStream(any(), any(), any());

        MvcResult result = mockMvc.perform(post("/api/ai/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        awaitAsyncResult(result);

        String body = mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertTrue(body.contains("\"sources\""), "done 帧必须带 sources，否则浏览器这条路径拿不到引用: " + body);
        assertTrue(body.contains("\"productId\":45"), body);
        assertTrue(body.contains("轻量跑步鞋"), body);
        assertTrue(body.contains("\"tool\":\"search_products\""), body);

        // delta 帧的既有结构一个字节都不动：只有 type 与 text 两个字段
        String deltaFrame = body.lines()
                .filter(line -> line.startsWith("data:"))
                .filter(line -> line.contains("\"type\":\"delta\""))
                .findFirst()
                .orElseThrow();
        assertTrue(!deltaFrame.contains("sources"), "delta 帧不该带 sources：一帧只该有一件事: " + deltaFrame);
    }

    @Test
    @DisplayName("下游抛错时推 error 事件而不是 500，已经吐出的字不消失")
    void emitsErrorFrameOnFailure() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        doAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            onDelta.accept("先给一半");
            throw new IllegalStateException("Agent 服务流式返回 HTTP 502");
        }).when(client).chatStream(any(), any(), any());

        MvcResult result = mockMvc.perform(post("/api/ai/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        awaitAsyncResult(result);

        String body = mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        // 已经推出去的部分必须还在——这正是流式降级与同步降级的本质区别
        assertTrue(body.contains("先给一半"), body);
        assertTrue(body.contains("\"type\":\"error\""), body);
        assertTrue(body.contains(AiController.FALLBACK_ANSWER), body);
        verify(aiMetrics).recordFailure(sample);
    }

    @Test
    @DisplayName("userId 来自 UserContext，不是请求体")
    void forwardsUserIdFromContext() throws Exception {
        login();
        when(aiMetrics.start()).thenReturn(sample);

        AtomicReference<Long> seen = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        doAnswer(inv -> {
            var command = (com.trademall.modules.ai.client.AgentChatCommand) inv.getArgument(0);
            seen.set(command.userId());
            Consumer<com.trademall.modules.ai.client.AgentChatResponse> onDone = inv.getArgument(2);
            onDone.accept(new com.trademall.modules.ai.client.AgentChatResponse(
                    null, "s-1", java.util.List.of(), null, null, null));
            latch.countDown();
            return null;
        }).when(client).chatStream(any(), any(), any());

        MvcResult result = mockMvc.perform(post("/api/ai/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        awaitAsyncResult(result);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertTrue(latch.await(2, TimeUnit.SECONDS));
        assertTrue(USER_ID.equals(seen.get()), String.valueOf(seen.get()));
    }
}
