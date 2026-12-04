package com.trademall.modules.trade.stream;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

/**
 * 推送端点的对外契约：{@code GET /api/order/stream} 是 {@code text/event-stream}，
 * 建立后第一帧是 {@code {"type":"connected"}}。
 *
 * <p>为什么这里要看<b>真的字节</b>（{@code data: {...}}）而不是只看对象：
 * SSE 是文本协议，帧格式写错（少了 data: 前缀、换行不对）时，前端一条消息都解不出来，
 * 而后端的一切断言都会通过。这一条只有把响应体读出来才能证明。
 */
class OrderStreamControllerTest {

    private static final Long USER = 9003L;

    /** 记下控制器建的 emitter，好在断言完之后把它关掉（不然 MockMvc 的 async 不会结束） */
    private final List<SseEmitter> created = new ArrayList<>();

    private final OrderStreamRegistry registry = new OrderStreamRegistry() {
        @Override
        protected SseEmitter newEmitter() {
            SseEmitter emitter = new SseEmitter(0L);
            created.add(emitter);
            return emitter;
        }
    };

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new OrderStreamController(registry))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @AfterEach
    void tearDown() {
        UserContext.clear();
        registry.clear();
    }

    @Test
    @DisplayName("GET /api/order/stream：响应是 text/event-stream，首帧是 data: {\"type\":\"connected\"}")
    void streamIsEventStreamAndStartsWithConnected() throws Exception {
        login();

        MvcResult result = mockMvc.perform(get("/api/order/stream"))
                .andExpect(request().asyncStarted())
                .andReturn();

        assertEquals(MediaType.TEXT_EVENT_STREAM_VALUE, result.getResponse().getContentType());
        assertEquals(1, registry.sizeOf(USER), "端点必须把这条连接登记进注册表");

        // 长连接不会自己结束：断言完把 emitter 收口，异步分派才能拿到已写出的字节
        created.get(0).complete();
        MvcResult done = mockMvc.perform(asyncDispatch(result)).andReturn();
        done.getResponse().setCharacterEncoding("UTF-8");
        String body = done.getResponse().getContentAsString().replace("\r", "");

        assertTrue(body.startsWith("data: "), "SSE 帧必须以 data: 前缀开头，否则前端解不出来：" + body);
        assertTrue(body.contains("\"type\":\"connected\""), "首帧必须是 connected：" + body);
    }

    @Test
    @DisplayName("/api/order/stream 不会和 GET /api/order/{orderNo} 抢路由：字面量优先于模板变量")
    void streamPathWinsOverOrderNoTemplate() throws Exception {
        login();
        // 两个控制器都挂在 /api/order 下：OrderController 有 {orderNo}，本控制器有字面量 stream。
        // Spring 的匹配规则是「字面量优先」，但这只有在真的把两个都注册进去之后才成立 ——
        // 单独装配一个控制器测不出来，所以这里两个一起装
        MockMvc both = MockMvcBuilders.standaloneSetup(
                new OrderStreamController(registry),
                new com.trademall.modules.order.controller.OrderController(null)
        ).build();

        MvcResult result = both.perform(get("/api/order/stream"))
                .andExpect(request().asyncStarted())
                .andReturn();

        assertEquals(MediaType.TEXT_EVENT_STREAM_VALUE, result.getResponse().getContentType(),
                "命中必须是推送端点，不能被解析成 orderNo=stream 的订单详情");
        assertEquals(1, registry.sizeOf(USER), "确实是推送端点建的连接");
        created.forEach(SseEmitter::complete);
    }

    @Test
    @DisplayName("端点上的 produces 就是 text/event-stream（改一个字，浏览器的 EventSource/流解析就失效）")
    void mappingDeclaresEventStream() throws Exception {
        GetMapping mapping = OrderStreamController.class.getMethod("stream").getAnnotation(GetMapping.class);

        assertTrue(List.of(mapping.produces()).contains(MediaType.TEXT_EVENT_STREAM_VALUE));
        assertTrue(List.of(mapping.path()).contains("/stream"));
    }

    @Test
    @DisplayName("没有登录身份时拒绝，绝不建立长连接")
    void rejectsAnonymous() {
        BizException e = assertThrows(BizException.class, () -> new OrderStreamController(registry).stream());

        assertEquals(401, e.getCode());
        assertEquals(0, registry.size(), "被拒绝的请求不能留下任何登记");
    }

    private void login() {
        UserContext.set(new UserContext.LoginUser(USER, "USER", "127.0.0.1"));
    }
}
