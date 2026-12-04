package com.trademall.modules.ai.feedback;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.exception.GlobalExceptionHandler;
import com.trademall.common.limiter.SlidingWindowAspect;
import com.trademall.common.limiter.SlidingWindowLimit;
import com.trademall.common.limiter.SlidingWindowLimiter;
import com.trademall.common.blacklist.BlacklistService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 隐式反馈上报接口 {@code POST /api/ai/feedback/implicit} 的契约。
 *
 * <p>钉四件事：
 * <ol>
 *   <li>正常路径：合法报文 -> code=0，且四个必填/上下文字段原样落到 {@link ImplicitFeedbackSignal}；</li>
 *   <li>字段校验：缺 sessionId / 缺 signalType / signalType 不在枚举内 / 负数耗时，一律拦在落地之前；</li>
 *   <li>限流：{@code @SlidingWindowLimit} 真的挂在这个方法上，额度正确，429 时业务体不执行；</li>
 *   <li>静默：落地环节抛异常也必须回 code=0，不能让埋点把聊天搞挂。</li>
 * </ol>
 */
class ImplicitFeedbackControllerTest {

    private static final Long USER_ID = 9003L;

    private final ImplicitFeedbackService service = mock(ImplicitFeedbackService.class);

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new ImplicitFeedbackController(service))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    private void login() {
        UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
    }

    private static final String VALID_BODY = """
            {"traceId":"t-abc","sessionId":"s-1","signalType":"quick_close",
             "ts":1700000000000,"answerChars":42,"elapsedMs":1800,"firstTokenMs":900,"detail":"page_hide"}
            """;

    @Test
    @DisplayName("正常路径：合法报文 -> code=0，字段原样落到信号对象")
    void acceptsValidSignal() throws Exception {
        login();

        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        ArgumentCaptor<ImplicitFeedbackSignal> captor = ArgumentCaptor.forClass(ImplicitFeedbackSignal.class);
        verify(service).record(captor.capture());
        ImplicitFeedbackSignal signal = captor.getValue();
        assertEquals("t-abc", signal.traceId());
        assertEquals("s-1", signal.sessionId());
        assertEquals(ImplicitFeedbackSignal.QUICK_CLOSE, signal.signalType());
        assertEquals(1700000000000L, signal.ts());
        assertEquals(42, signal.answerChars());
        assertEquals(1800L, signal.elapsedMs());
        assertEquals(900L, signal.firstTokenMs());
        assertEquals("page_hide", signal.detail());
    }

    @Test
    @DisplayName("四种信号类型都收：regenerated / interrupted / quick_close / rewrite")
    void acceptsAllSignalTypes() throws Exception {
        login();
        for (String type : ImplicitFeedbackSignal.TYPES) {
            mockMvc.perform(post("/api/ai/feedback/implicit")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sessionId\":\"s-1\",\"signalType\":\"" + type + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
        }
        verify(service, org.mockito.Mockito.times(4)).record(any());
    }

    @Test
    @DisplayName("ts 缺省 -> 服务端补当前时间，信号不因为少一个字段被丢")
    void defaultsTsWhenAbsent() throws Exception {
        login();
        long before = System.currentTimeMillis();

        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"s-1\",\"signalType\":\"interrupted\"}"))
                .andExpect(jsonPath("$.code").value(0));

        ArgumentCaptor<ImplicitFeedbackSignal> captor = ArgumentCaptor.forClass(ImplicitFeedbackSignal.class);
        verify(service).record(captor.capture());
        assertTrue(captor.getValue().ts() >= before, "缺省 ts 必须由服务端补，不能是 0");
        assertNull(captor.getValue().answerChars());
        assertNull(captor.getValue().firstTokenMs());
    }

    @Test
    @DisplayName("sessionId 为空 -> 校验拦下，不会落地")
    void blankSessionIdRejected() throws Exception {
        login();
        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"signalType\":\"interrupted\"}"))
                .andExpect(jsonPath("$.code").value(500));
        verify(service, never()).record(any());
    }

    @Test
    @DisplayName("signalType 为空 -> 校验拦下，不会落地")
    void blankSignalTypeRejected() throws Exception {
        login();
        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"s-1\"}"))
                .andExpect(jsonPath("$.code").value(500));
        verify(service, never()).record(any());
    }

    @Test
    @DisplayName("signalType 不在枚举内 -> 校验拦下（拼错的类型会污染看板）")
    void unknownSignalTypeRejected() throws Exception {
        login();
        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"s-1\",\"signalType\":\"dislike\"}"))
                .andExpect(jsonPath("$.code").value(500));
        verify(service, never()).record(any());
    }

    @Test
    @DisplayName("负数耗时 / 超长 sessionId -> 校验拦下（埋点里的负数一定是前端算错了）")
    void negativeNumbersAndOversizeRejected() throws Exception {
        login();
        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"s-1\",\"signalType\":\"interrupted\",\"elapsedMs\":-1}"))
                .andExpect(jsonPath("$.code").value(500));

        String longSession = "s-" + "x".repeat(100);
        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"" + longSession + "\",\"signalType\":\"interrupted\"}"))
                .andExpect(jsonPath("$.code").value(500));

        verify(service, never()).record(any());
    }

    @Test
    @DisplayName("落地环节抛异常 -> 仍然回 code=0（上报是旁路，绝不让埋点把聊天搞挂）")
    void swallowsServiceFailure() throws Exception {
        login();
        org.mockito.Mockito.doThrow(new IllegalStateException("日志/指标挂了"))
                .when(service).record(any());

        mockMvc.perform(post("/api/ai/feedback/implicit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    // ---------- 限流 ----------

    /** 从注解本身读额度：改控制器上的数字时这条测试不会静默失效。 */
    private SlidingWindowLimit limitOnController() throws NoSuchMethodException {
        Method method = ImplicitFeedbackController.class
                .getMethod("implicit", ImplicitFeedbackController.ImplicitFeedbackRequest.class);
        SlidingWindowLimit limit = method.getAnnotation(SlidingWindowLimit.class);
        assertNotNull(limit, "上报接口必须挂 @SlidingWindowLimit");
        return limit;
    }

    @Test
    @DisplayName("限流注解：按用户维度、60 秒 60 条")
    void limitAnnotationIsUserScoped() throws NoSuchMethodException {
        SlidingWindowLimit limit = limitOnController();
        assertEquals("ai_feedback", limit.key());
        assertEquals(SlidingWindowLimit.Dimension.USER, limit.dimension());
        assertEquals(60, limit.windowSeconds());
        assertEquals(ImplicitFeedbackController.FEEDBACK_MAX_PER_MINUTE, limit.maxRequests());
    }

    @Test
    @DisplayName("限流生效：额度用尽后切面抛 429，业务方法不会被调用")
    void limiterRejectsBeyondQuota() throws Throwable {
        UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
        SlidingWindowLimiter limiter = mock(SlidingWindowLimiter.class);
        // 前 60 次放行，第 61 次拒绝——正好是注解里的额度
        when(limiter.tryAcquire(anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(true);
        SlidingWindowAspect aspect = new SlidingWindowAspect(limiter, mock(BlacklistService.class));

        ImplicitFeedbackController target = new ImplicitFeedbackController(service);
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        // 控制器没有接口，必须走 CGLIB 代理，否则 JDK 动态代理拿不到目标方法上的注解
        factory.setProxyTargetClass(true);
        factory.addAspect(aspect);
        ImplicitFeedbackController proxy = factory.getProxy();

        ImplicitFeedbackController.ImplicitFeedbackRequest request =
                new ImplicitFeedbackController.ImplicitFeedbackRequest(
                        "t-1", "s-1", ImplicitFeedbackSignal.INTERRUPTED, null, 10, 100L, 50L, "user_stop");

        for (int i = 0; i < ImplicitFeedbackController.FEEDBACK_MAX_PER_MINUTE; i++) {
            proxy.implicit(request);
        }
        verify(limiter, org.mockito.Mockito.times(ImplicitFeedbackController.FEEDBACK_MAX_PER_MINUTE))
                .tryAcquire(eq("rate:ai_feedback:USER:" + USER_ID), eq(60), eq(60), anyString());

        when(limiter.tryAcquire(anyString(), anyInt(), anyInt(), anyString())).thenReturn(false);
        BizException error = assertThrows(BizException.class, () -> proxy.implicit(request));
        assertEquals(429, error.getCode());
        assertTrue(error.getMessage().contains("频繁"), error.getMessage());
    }
}
