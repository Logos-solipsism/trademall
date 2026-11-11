package com.trademall.modules.mq.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trademall.common.mq.MqEvents;
import com.trademall.common.mq.MqIdempotentRepository;
import com.trademall.common.mq.MqProducer;
import com.trademall.common.mq.MqTopics;
import com.trademall.common.cache.RedisCacheClient;
import com.trademall.common.trace.TraceUtil;
import com.trademall.modules.cache.mapper.CacheSyncTaskMapper;
import com.trademall.modules.order.exception.PriceChangedException;
import com.trademall.modules.order.service.OrderService;
import com.trademall.modules.seckill.service.OrderStateNotifier;
import com.trademall.modules.seckill.service.SeckillStockService;
import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.metrics.MqMetrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 消费者埋点：每个分支落在 result 标签上的值必须与设计一致。
 *
 * <p>这里断言的是"记账"，不是业务：抢购、关单、删缓存的正确性由各自的 service 测试覆盖。
 * 之所以要钉死 skipped / failure 的区分：EXISTING 告警规则 mq-consume-error-rate 只把
 * result=failure 算进分子，把终态业务失败误记成 failure 会凭空造出告警。
 */
class MqConsumerMetricsTest {

    private final ObjectMapper objectMapper = mock(ObjectMapper.class);
    private final MqIdempotentRepository idempotentRepository = mock(MqIdempotentRepository.class);
    private final OrderService orderService = mock(OrderService.class);
    private final SeckillStockService stockService = mock(SeckillStockService.class);
    private final OrderStateNotifier stateNotifier = mock(OrderStateNotifier.class);
    private final MqProducer mqProducer = mock(MqProducer.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final RedisCacheClient cacheClient = mock(RedisCacheClient.class);
    private final CacheSyncTaskMapper cacheSyncTaskMapper = mock(CacheSyncTaskMapper.class);
    private final MqMetrics mqMetrics = mock(MqMetrics.class);

    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private Timer.Sample sample;

    @BeforeEach
    void setUp() {
        sample = Timer.start(new SimpleMeterRegistry());
        when(mqMetrics.start()).thenReturn(sample);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(Boolean.TRUE);
        when(idempotentRepository.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("抢购下单成功：result 记为 success")
    void orderCreateSuccess() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderCreateEvent.class)))
                .thenReturn(new MqEvents.OrderCreateEvent("TM1", 1L, 2L, 3L, 100));
        when(orderService.createOrder(anyString(), any(), any(), any(), any()))
                .thenReturn(new com.trademall.modules.order.entity.SeckillOrder());
        when(orderService.timeoutSeconds()).thenReturn(30);

        newOrderCreateConsumer().onMessage(message("m-1", "{\"orderNo\":\"TM1\"}"));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_CREATE,
                MqTopics.CG_ORDER_CREATE, MetricsNames.RESULT_SUCCESS);
        verify(stateNotifier, times(1)).markSucceeded("TM1");
    }

    @Test
    @DisplayName("抢购下单重复消息：幂等表拦下，记为 skipped 且不再碰业务")
    void orderCreateDuplicate() {
        when(idempotentRepository.tryAcquire(anyString(), anyString(), any())).thenReturn(false);

        newOrderCreateConsumer().onMessage(message("m-2", "{}"));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_CREATE,
                MqTopics.CG_ORDER_CREATE, MetricsNames.RESULT_SKIPPED);
        verify(orderService, never()).createOrder(anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("抢购下单被唯一索引拦下（order == null）：终态，记为 skipped 且标记成功")
    void orderCreateWithoutOrder() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderCreateEvent.class)))
                .thenReturn(new MqEvents.OrderCreateEvent("TM2", 1L, 2L, 3L, 100));
        when(orderService.createOrder(anyString(), any(), any(), any(), any())).thenReturn(null);

        newOrderCreateConsumer().onMessage(message("m-3", "{}"));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_CREATE,
                MqTopics.CG_ORDER_CREATE, MetricsNames.RESULT_SKIPPED);
        verify(idempotentRepository, times(1)).markSuccess("m-3");
    }

    @Test
    @DisplayName("下单时价格已变化：终态，记为 skipped 而不是失败")
    void orderCreatePriceChanged() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderCreateEvent.class)))
                .thenReturn(new MqEvents.OrderCreateEvent("TM3", 1L, 2L, 3L, 100));
        when(orderService.createOrder(anyString(), any(), any(), any(), any()))
                .thenThrow(new PriceChangedException(100, 200));

        newOrderCreateConsumer().onMessage(message("m-4", "{}"));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_CREATE,
                MqTopics.CG_ORDER_CREATE, MetricsNames.RESULT_SKIPPED);
        verify(stateNotifier, times(1)).markFailed(eq("TM3"), anyString());
    }

    @Test
    @DisplayName("抢购下单遇到可重试异常：异常照旧抛出，result 落 failure")
    void orderCreateFailure() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderCreateEvent.class)))
                .thenReturn(new MqEvents.OrderCreateEvent("TM4", 1L, 2L, 3L, 100));
        when(orderService.createOrder(anyString(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("库存扣减失败"));

        MessageExt message = message("m-5", "{}");
        assertThrows(RuntimeException.class, () -> newOrderCreateConsumer().onMessage(message));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_CREATE,
                MqTopics.CG_ORDER_CREATE, MetricsNames.RESULT_FAILURE);
        // 异常仍要抛给 RocketMQ 做阶梯重试：重试语义不许被埋点改掉
        verify(idempotentRepository, times(1)).markFailed(eq("m-5"), anyString());
    }

    @Test
    @DisplayName("超时关单成功：result 记为 success")
    void orderTimeoutSuccess() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TM5"));

        newOrderTimeoutConsumer().onMessage(message("m-6", "{}"));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_TIMEOUT,
                MqTopics.CG_ORDER_TIMEOUT, MetricsNames.RESULT_SUCCESS);
        verify(orderService, times(1)).timeoutOrder("TM5");
    }

    @Test
    @DisplayName("超时关单异常：异常照旧抛出，result 落 failure")
    void orderTimeoutFailure() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.OrderTimeoutEvent.class)))
                .thenReturn(new MqEvents.OrderTimeoutEvent("TM6"));
        when(orderService.timeoutOrder(anyString())).thenThrow(new IllegalStateException("数据库不可用"));

        assertThrows(RuntimeException.class, () -> newOrderTimeoutConsumer().onMessage(message("m-7", "{}")));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.ORDER_TIMEOUT,
                MqTopics.CG_ORDER_TIMEOUT, MetricsNames.RESULT_FAILURE);
    }

    @Test
    @DisplayName("缓存删除失败：异常照旧抛出，result 落 failure")
    void cacheEvictFailure() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.CacheEvictEvent.class)))
                .thenReturn(new MqEvents.CacheEvictEvent("activity:detail:1", "UPDATE"));
        when(cacheClient.evict(anyString())).thenReturn(false);

        assertThrows(RuntimeException.class, () -> newCacheEvictConsumer().onMessage(message("m-8", "{}")));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.CACHE_EVICT,
                MqTopics.CG_CACHE_EVICT, MetricsNames.RESULT_FAILURE);
    }

    @Test
    @DisplayName("缓存删除成功：result 记为 success")
    void cacheEvictSuccess() throws Exception {
        when(objectMapper.readValue(any(byte[].class), eq(MqEvents.CacheEvictEvent.class)))
                .thenReturn(new MqEvents.CacheEvictEvent("activity:detail:2", "DOUBLE_DELETE"));
        when(cacheClient.evict(anyString())).thenReturn(true);

        newCacheEvictConsumer().onMessage(message("m-9", "{}"));

        verify(mqMetrics, times(1)).recordConsume(sample, MqTopics.CACHE_EVICT,
                MqTopics.CG_CACHE_EVICT, MetricsNames.RESULT_SUCCESS);
        verify(idempotentRepository, times(1)).markSuccess("m-9");
    }

    private OrderCreateConsumer newOrderCreateConsumer() {
        return new OrderCreateConsumer(objectMapper, idempotentRepository, orderService, stockService,
                stateNotifier, mqProducer, redis, mqMetrics);
    }

    private OrderTimeoutConsumer newOrderTimeoutConsumer() {
        return new OrderTimeoutConsumer(objectMapper, idempotentRepository, orderService, mqMetrics);
    }

    private CacheEvictConsumer newCacheEvictConsumer() {
        return new CacheEvictConsumer(objectMapper, idempotentRepository, cacheClient, cacheSyncTaskMapper, mqMetrics);
    }

    private static MessageExt message(String msgId, String body) {
        MessageExt message = new MessageExt();
        message.setMsgId(msgId);
        message.setKeys("key-" + msgId);
        message.setBody(body.getBytes(StandardCharsets.UTF_8));
        message.putUserProperty(TraceUtil.HEADER, "t");
        message.setReconsumeTimes(0);
        return message;
    }
}
