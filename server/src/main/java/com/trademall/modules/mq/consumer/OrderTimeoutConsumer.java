package com.trademall.modules.mq.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trademall.common.mq.MqEvents;
import com.trademall.common.mq.MqIdempotentRepository;
import com.trademall.common.mq.MqTopics;
import com.trademall.common.trace.TraceIdFilter;
import com.trademall.common.trace.TraceUtil;
import com.trademall.modules.order.service.OrderService;
import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.metrics.MqMetrics;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * 超时关单消费者：消费延迟消息，把到点仍未支付的订单关掉并回滚库存。
 * 关单本身也走乐观锁（只允许从 PENDING_PAY 出发），所以不会误关已支付的订单。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(topic = MqTopics.ORDER_TIMEOUT, consumerGroup = MqTopics.CG_ORDER_TIMEOUT,
        consumeThreadMax = 32)
public class OrderTimeoutConsumer implements RocketMQListener<MessageExt> {

    private final ObjectMapper objectMapper;
    private final MqIdempotentRepository idempotentRepository;
    private final OrderService orderService;
    private final MqMetrics mqMetrics;

    @Override
    public void onMessage(MessageExt message) {
        TraceUtil.start(message.getUserProperty(TraceUtil.HEADER));
        Timer.Sample sample = mqMetrics.start();
        // 先按 failure 兜底：抛异常时不会在 consume 指标里留下假的 success
        String result = MetricsNames.RESULT_FAILURE;
        try {
            result = handle(message);
        } finally {
            // 埋点必须在 clear 之前，否则 traceId 已不在 MDC 里
            mqMetrics.recordConsume(sample, MqTopics.ORDER_TIMEOUT, MqTopics.CG_ORDER_TIMEOUT, result);
            TraceUtil.clear();
        }
    }

    private String handle(MessageExt message) {
        String msgId = message.getMsgId();
        if (!idempotentRepository.tryAcquire(msgId, MqTopics.ORDER_TIMEOUT, message.getKeys())) {
            return MetricsNames.RESULT_SKIPPED;
        }
        try {
            MqEvents.OrderTimeoutEvent event = objectMapper.readValue(message.getBody(), MqEvents.OrderTimeoutEvent.class);
            orderService.timeoutOrder(event.orderNo());
            idempotentRepository.markSuccess(msgId);
            return MetricsNames.RESULT_SUCCESS;
        } catch (Exception e) {
            idempotentRepository.markFailed(msgId, e.getMessage());
            throw new RuntimeException(e);
        }
    }
}
