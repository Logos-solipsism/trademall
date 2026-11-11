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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * 普通订单超时关单消费者：消费延迟消息，把到点仍未支付的订单关掉并回补库存。
 *
 * <p>结构照抄抢购链路的 {@code OrderTimeoutConsumer}（trace → 埋点 → 幂等 → 业务 → 记账），
 * 但 topic / 消费组 / 业务表都是普通交易这一条线自己的 —— 两条业务线的关单互不相干，
 * 共用一个 topic 只会让消费组扩容时互相抢消息。
 *
 * <p>关单本身也走条件更新（只允许从 PENDING_PAY 出发），所以不会误关已支付的订单；
 * 与抢购链路一致：<b>不做手工 ack</b>，异常照旧抛给 RocketMQ 走阶梯重试。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(topic = MqTopics.TRADE_ORDER_TIMEOUT, consumerGroup = MqTopics.CG_TRADE_ORDER_TIMEOUT,
        consumeThreadMax = 32)
public class TradeOrderTimeoutConsumer implements RocketMQListener<MessageExt> {

    private final ObjectMapper objectMapper;
    private final MqIdempotentRepository idempotentRepository;
    private final TradeOrderService tradeOrderService;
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
            mqMetrics.recordConsume(sample, MqTopics.TRADE_ORDER_TIMEOUT, MqTopics.CG_TRADE_ORDER_TIMEOUT, result);
            TraceUtil.clear();
        }
    }

    private String handle(MessageExt message) {
        String msgId = message.getMsgId();
        if (!idempotentRepository.tryAcquire(msgId, MqTopics.TRADE_ORDER_TIMEOUT, message.getKeys())) {
            return MetricsNames.RESULT_SKIPPED;
        }
        try {
            MqEvents.OrderTimeoutEvent event = objectMapper.readValue(message.getBody(),
                    MqEvents.OrderTimeoutEvent.class);
            tradeOrderService.timeoutOrder(event.orderNo());
            idempotentRepository.markSuccess(msgId);
            return MetricsNames.RESULT_SUCCESS;
        } catch (Exception e) {
            idempotentRepository.markFailed(msgId, e.getMessage());
            throw new RuntimeException(e);
        }
    }
}
