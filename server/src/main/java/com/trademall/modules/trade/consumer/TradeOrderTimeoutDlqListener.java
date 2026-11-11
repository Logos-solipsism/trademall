package com.trademall.modules.trade.consumer;

import com.trademall.common.mq.MqIdempotentRepository;
import com.trademall.common.mq.MqTopics;
import com.trademall.common.trace.TraceUtil;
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
 * 普通订单超时关单的死信监听器：消息阶梯重试全部耗尽后，broker 把它投到
 * {@code %DLQ%cg_trade_order_timeout}。
 *
 * <p>关单失败意味着库存可能一直没还回去（用户没付款、货却一直占着），
 * 所以必须留痕成 DEAD，等人工确认订单状态后按业务键重放。
 * markDead 自己抛异常时不吞：抬给 RocketMQ，让这条死信消息还能被再次投递。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(topic = MqTopics.DLQ_TRADE_ORDER_TIMEOUT, consumerGroup = MqTopics.DLQ_CG_TRADE_ORDER_TIMEOUT)
public class TradeOrderTimeoutDlqListener implements RocketMQListener<MessageExt> {

    private final MqIdempotentRepository idempotentRepository;
    private final MqMetrics mqMetrics;

    @Override
    public void onMessage(MessageExt message) {
        TraceUtil.start(message.getUserProperty(TraceUtil.HEADER));
        Timer.Sample sample = mqMetrics.start();
        String result = MetricsNames.RESULT_FAILURE;
        try {
            String msgId = message.getMsgId();
            log.error("普通订单超时关单消息重试次数已耗尽，进入死信：需人工核对订单状态后重放 msgId={}, key={}, body={}",
                    msgId, message.getKeys(), new String(message.getBody()));
            // 落 DEAD：进死信说明自动重试已无用，留给人工按业务键重放
            idempotentRepository.markDead(msgId, "进入死信队列，等待人工重放");
            result = MetricsNames.RESULT_SUCCESS;
        } finally {
            // 死信条数按 topic 累加，同时把这次死信消费也算进 consume
            mqMetrics.recordDlq(MqTopics.DLQ_TRADE_ORDER_TIMEOUT);
            mqMetrics.recordConsume(sample, MqTopics.DLQ_TRADE_ORDER_TIMEOUT,
                    MqTopics.DLQ_CG_TRADE_ORDER_TIMEOUT, result);
            TraceUtil.clear();
        }
    }
}
