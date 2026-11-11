package com.trademall.modules.trade.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trademall.common.mq.MqEvents;
import com.trademall.common.mq.MqIdempotentRepository;
import com.trademall.common.mq.MqTopics;
import com.trademall.common.trace.TraceUtil;
import com.trademall.modules.trade.service.TradeOrderService;
import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.metrics.MqMetrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 普通订单超时关单消费者：关单语义（只关 PENDING_PAY）+ 埋点的 result 标签。
 *
 * <p>关单与回补库存的数据库语义由 {@code TradeOrderServiceTest} 覆盖（条件更新 1 行才回补）；
 * 这里盯的是消费这一层：重复消息要被幂等表拦下、已支付/已取消要能安全跳过、
 * 真异常必须照旧抛出走阶梯重试而不是被埋点吞掉。
 */
class TradeOrderTimeoutConsumerTest {

    private final ObjectMapper objectMapper = mock(ObjectMapper.class);
    private final MqIdempotentRepository idempotentRepository = mock(MqIdempotentRepository.class);
    private final TradeOrderService tradeOrderService = mock(TradeOrderService.class);
    private final MqMetrics mqMetrics = mock(MqMetrics.class);

    private Timer.Sample sample;

    @BeforeEach
    void setUp() {
        sample = Timer.start(new SimpleMeterRegistry());
        when(mqMetrics.start()).thenReturn(sample);
        when(idempotentRepository.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("待支付订单关单成功：result 记为 success，消息标记成功")
    void closesPendingOrder() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TR-1"));
        when(tradeOrderService.timeoutOrder("TR-1")).thenReturn(true);

        consumer().onMessage(message("m-1"));

        verify(tradeOrderService, times(1)).timeoutOrder("TR-1");
        verify(idempotentRepository, times(1)).markSuccess("m-1");
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT,
                MqTopics.CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_SUCCESS);
    }

    @Test
    @DisplayName("已支付的订单：关单方法返回 false，消费者照样算成功 —— 这是终态，不需要重试")
    void skipsPaidOrderWithoutTouchingStock() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TR-2"));
        // service 内部：条件更新 0 行 → 不回补库存 → 返回 false
        when(tradeOrderService.timeoutOrder("TR-2")).thenReturn(false);

        consumer().onMessage(message("m-2"));

        verify(tradeOrderService, times(1)).timeoutOrder("TR-2");
        verify(idempotentRepository, times(1)).markSuccess("m-2");
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT,
                MqTopics.CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_SUCCESS);
    }

    @Test
    @DisplayName("已取消的订单：同样跳过，不抛异常也不进失败计数")
    void skipsCancelledOrder() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TR-3"));
        when(tradeOrderService.timeoutOrder("TR-3")).thenReturn(false);

        consumer().onMessage(message("m-3"));

        verify(mqMetrics, never()).recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT,
                MqTopics.CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_FAILURE);
    }

    @Test
    @DisplayName("重复消息：幂等表拦下，记 skipped，不碰业务")
    void skipsDuplicateMessage() {
        when(idempotentRepository.tryAcquire(anyString(), anyString(), any())).thenReturn(false);

        consumer().onMessage(message("m-4"));

        verify(tradeOrderService, never()).timeoutOrder(anyString());
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT,
                MqTopics.CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_SKIPPED);
    }

    @Test
    @DisplayName("业务异常：异常照旧抛给 RocketMQ 走阶梯重试，result 记 failure")
    void failureIsRethrownAndCounted() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TR-5"));
        when(tradeOrderService.timeoutOrder("TR-5")).thenThrow(new IllegalStateException("数据库不可用"));

        MessageExt message = message("m-5");

        assertThrows(RuntimeException.class, () -> consumer().onMessage(message));
        verify(idempotentRepository, times(1)).markFailed(eq("m-5"), anyString());
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT,
                MqTopics.CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_FAILURE);
    }

    @Test
    @DisplayName("消息体解析失败：同样抛异常并记 failure，不静默丢消息")
    void parseFailureIsRethrown() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenThrow(new IllegalArgumentException("无法解析"));

        assertThrows(RuntimeException.class, () -> consumer().onMessage(message("m-6")));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT,
                MqTopics.CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_FAILURE);
        verify(idempotentRepository, never()).markSuccess(anyString());
    }

    @Test
    @DisplayName("幂等键用 msgId + 本链路自己的 topic：与抢购链路互不干扰")
    void idempotencyIsScopedToTradeTopic() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TR-7"));
        when(tradeOrderService.timeoutOrder("TR-7")).thenReturn(true);

        consumer().onMessage(message("m-7"));

        verify(idempotentRepository, times(1)).tryAcquire("m-7", MqTopics.TRADE_ORDER_TIMEOUT, "key-m-7");
    }

    @Test
    @DisplayName("trace 上下文用完即清：不把上一个消息的 traceId 漏给下一个请求线程")
    void clearsTraceContext() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TR-8"));
        when(tradeOrderService.timeoutOrder("TR-8")).thenReturn(true);

        consumer().onMessage(message("m-8"));

        assertTrue(TraceUtil.current() == null || TraceUtil.current().isEmpty(),
                "消费结束后 MDC 里不应残留 traceId：" + TraceUtil.current());
    }

    private TradeOrderTimeoutConsumer consumer() {
        return new TradeOrderTimeoutConsumer(objectMapper, idempotentRepository, tradeOrderService, mqMetrics);
    }

    private static MessageExt message(String msgId) {
        MessageExt message = new MessageExt();
        message.setMsgId(msgId);
        message.setKeys("key-" + msgId);
        message.setBody("{\"orderNo\":\"TR-1\"}".getBytes(StandardCharsets.UTF_8));
        message.putUserProperty(TraceUtil.HEADER, "t");
        message.setReconsumeTimes(0);
        return message;
    }
}
