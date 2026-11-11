package com.trademall.modules.trade.consumer;

import com.trademall.common.mq.MqIdempotentRepository;
import com.trademall.common.mq.MqTopics;
import com.trademall.common.trace.TraceUtil;
import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.metrics.MqMetrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 普通订单关单的死信监听器：进死信意味着库存很可能一直没还回去，必须留痕成 DEAD 等人工重放。
 *
 * <p>两条硬要求：一条死信消息同时记 dlq 与 consume 两个指标（否则告警只看得到"有死信"，
 * 看不出死信有没有被处理）；markDead 自己失败时必须照抛，让 RocketMQ 还能再投一次。
 */
class TradeOrderTimeoutDlqListenerTest {

    private final MqIdempotentRepository idempotentRepository = mock(MqIdempotentRepository.class);
    private final MqMetrics mqMetrics = mock(MqMetrics.class);

    private Timer.Sample sample;

    @BeforeEach
    void setUp() {
        sample = Timer.start(new SimpleMeterRegistry());
        when(mqMetrics.start()).thenReturn(sample);
    }

    @Test
    @DisplayName("死信消息：记一条 dlq + 一条 consume(success)，并把消息标记 DEAD")
    void recordsBothMetricsAndMarksDead() {
        listener().onMessage(message("d-1"));

        verify(mqMetrics, times(1)).recordDlq(MqTopics.DLQ_TRADE_ORDER_TIMEOUT);
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.DLQ_TRADE_ORDER_TIMEOUT,
                MqTopics.DLQ_CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_SUCCESS);
        verify(idempotentRepository, times(1)).markDead("d-1", "进入死信队列，等待人工重放");
    }

    @Test
    @DisplayName("markDead 抛异常：照抛不吞，但 dlq / consume 两条指标仍然记账")
    void rethrowsWhenMarkDeadFails() {
        doThrow(new IllegalStateException("幂等表不可用")).when(idempotentRepository)
                .markDead(anyString(), anyString());

        MessageExt message = message("d-2");

        assertThrows(IllegalStateException.class, () -> listener().onMessage(message));
        verify(mqMetrics, times(1)).recordDlq(MqTopics.DLQ_TRADE_ORDER_TIMEOUT);
        // 标记失败说明这条死信还没被真正接管，consume 必须落 failure 才能触发告警
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.DLQ_TRADE_ORDER_TIMEOUT,
                MqTopics.DLQ_CG_TRADE_ORDER_TIMEOUT, MetricsNames.RESULT_FAILURE);
        verify(idempotentRepository, times(1)).markDead(eq("d-2"), anyString());
    }

    @Test
    @DisplayName("死信消费结束后清 trace，不污染下一次消费的日志")
    void clearsTraceContext() {
        listener().onMessage(message("d-3"));

        org.junit.jupiter.api.Assertions.assertTrue(TraceUtil.current() == null || TraceUtil.current().isEmpty());
    }

    private TradeOrderTimeoutDlqListener listener() {
        return new TradeOrderTimeoutDlqListener(idempotentRepository, mqMetrics);
    }

    private static MessageExt message(String msgId) {
        MessageExt message = new MessageExt();
        message.setMsgId(msgId);
        message.setKeys("key-" + msgId);
        message.setBody("{\"orderNo\":\"TR-1\"}".getBytes(StandardCharsets.UTF_8));
        message.putUserProperty(TraceUtil.HEADER, "t");
        return message;
    }
}
