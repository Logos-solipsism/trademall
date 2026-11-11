package com.trademall.modules.mq.consumer;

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

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 死信监听器：进 DLQ 的消息必须先在幂等表落 DEAD，再计入 dlq 计数器与 consume 指标。
 *
 * <p>三个监听器结构相同，但 topic / group 是各自的常量，绑错了消息就会被标 DEAD 到错误的
 * 消费组下、人工重放时找不到，所以逐个断言常量而不是只断言"调用了一次"。
 */
class DlqListenerMetricsTest {

    private final MqIdempotentRepository idempotentRepository = mock(MqIdempotentRepository.class);
    private final MqMetrics mqMetrics = mock(MqMetrics.class);

    private Timer.Sample sample;

    @BeforeEach
    void setUp() {
        sample = Timer.start(new SimpleMeterRegistry());
        when(mqMetrics.start()).thenReturn(sample);
    }

    @Test
    @DisplayName("抢购下单死信：计数落在 %DLQ%cg_order_create，消息标 DEAD")
    void orderCreateDlq() {
        new OrderCreateDlqListener(idempotentRepository, mqMetrics).onMessage(message("dlq-1"));

        verify(mqMetrics, times(1)).recordDlq(MqTopics.DLQ_ORDER_CREATE);
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.DLQ_ORDER_CREATE,
                MqTopics.DLQ_CG_ORDER_CREATE, MetricsNames.RESULT_SUCCESS);
        verify(idempotentRepository, times(1)).markDead("dlq-1", "进入死信队列，等待人工重放");
    }

    @Test
    @DisplayName("超时关单死信：计数落在 %DLQ%cg_order_timeout，消息标 DEAD")
    void orderTimeoutDlq() {
        new OrderTimeoutDlqListener(idempotentRepository, mqMetrics).onMessage(message("dlq-2"));

        verify(mqMetrics, times(1)).recordDlq(MqTopics.DLQ_ORDER_TIMEOUT);
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.DLQ_ORDER_TIMEOUT,
                MqTopics.DLQ_CG_ORDER_TIMEOUT, MetricsNames.RESULT_SUCCESS);
        verify(idempotentRepository, times(1)).markDead("dlq-2", "进入死信队列，等待人工重放");
    }

    @Test
    @DisplayName("缓存补偿死信：计数落在 %DLQ%cg_cache_evict，消息标 DEAD")
    void cacheEvictDlq() {
        new CacheEvictDlqListener(idempotentRepository, mqMetrics).onMessage(message("dlq-3"));

        verify(mqMetrics, times(1)).recordDlq(MqTopics.DLQ_CACHE_EVICT);
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.DLQ_CACHE_EVICT,
                MqTopics.DLQ_CG_CACHE_EVICT, MetricsNames.RESULT_SUCCESS);
        verify(idempotentRepository, times(1)).markDead("dlq-3", "进入死信队列，等待人工重放");
    }

    @Test
    @DisplayName("落 DEAD 抛异常时仍然先记死信条数，异常不吞")
    void markDeadFailureStillCountsDlq() {
        org.mockito.Mockito.doThrow(new IllegalStateException("数据库不可用"))
                .when(idempotentRepository).markDead(anyString(), anyString());

        MessageExt message = message("dlq-4");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new OrderCreateDlqListener(idempotentRepository, mqMetrics).onMessage(message));

        verify(mqMetrics, times(1)).recordDlq(MqTopics.DLQ_ORDER_CREATE);
        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.DLQ_ORDER_CREATE,
                MqTopics.DLQ_CG_ORDER_CREATE, MetricsNames.RESULT_FAILURE);
    }

    private static MessageExt message(String msgId) {
        MessageExt message = new MessageExt();
        message.setMsgId(msgId);
        message.setKeys("order:" + msgId);
        message.setBody(("{\"orderNo\":\"" + msgId + "\"}").getBytes(StandardCharsets.UTF_8));
        message.putUserProperty(TraceUtil.HEADER, "t");
        message.setReconsumeTimes(5);
        return message;
    }
}
