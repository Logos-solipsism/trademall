package com.trademall.modules.mq.consumer;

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
 * 缓存删除补偿死信监听器：删缓存消息重试全部耗尽后，broker 把消息投到 %DLQ%cg_cache_evict。
 *
 * <p>这里放弃重试不代表数据一致：缓存里可能还留着旧值，DEAD 留痕就是提醒人工
 * 按 cacheKey 手动删一次（或等它的物理 TTL 过期）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(topic = MqTopics.DLQ_CACHE_EVICT, consumerGroup = MqTopics.DLQ_CG_CACHE_EVICT)
public class CacheEvictDlqListener implements RocketMQListener<MessageExt> {

    private final MqIdempotentRepository idempotentRepository;
    private final MqMetrics mqMetrics;

    @Override
    public void onMessage(MessageExt message) {
        TraceUtil.start(message.getUserProperty(TraceUtil.HEADER));
        Timer.Sample sample = mqMetrics.start();
        String result = MetricsNames.RESULT_FAILURE;
        try {
            String msgId = message.getMsgId();
            log.error("缓存删除补偿消息重试次数已耗尽，进入死信：cacheKey 见消息体，需人工删一次缓存 msgId={}, key={}, body={}", msgId, message.getKeys(), new String(message.getBody()));
            // 落 DEAD：进死信说明自动重试已无用，留给人工按业务键重放
            idempotentRepository.markDead(msgId, "进入死信队列，等待人工重放");
            result = MetricsNames.RESULT_SUCCESS;
        } finally {
            // 死信条数按 topic 累加，同时把这次死信消费也算进 consume
            mqMetrics.recordDlq(MqTopics.DLQ_CACHE_EVICT);
            mqMetrics.recordConsume(sample, MqTopics.DLQ_CACHE_EVICT, MqTopics.DLQ_CG_CACHE_EVICT, result);
            TraceUtil.clear();
        }
    }
}
