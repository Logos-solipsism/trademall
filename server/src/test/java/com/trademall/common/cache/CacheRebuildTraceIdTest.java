package com.trademall.common.cache;

import tools.jackson.databind.ObjectMapper;
import com.trademall.common.trace.TraceUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 缓存异步重建线程的上下文传播。
 *
 * <p>要钉住两件事：
 * <p>1) 重建线程里能读到<b>发起方</b>的 traceId（不是空串，也不是上一个任务的残留）；
 * <p>2) 任务结束后线程的 MDC <b>还原</b>成进入前的值，而不是被清空或留着本任务的 id。
 *
 * <p>第 2 点是共享线程池和一次性消费线程的关键区别：MQ 消费者用 clear() 是安全的，
 * 因为消费线程一条消息一个回合；线程池的线程会被复用，清空会抹掉借用方原有的上下文。
 */
class CacheRebuildTraceIdTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private RedisCacheClient newClient() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        // 让 SETNX 互斥锁永远拿到
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(Boolean.TRUE);
        // 缓存未命中，保证走「完全未命中」分支之外的逻辑过期分支
        when(ops.get(anyString())).thenReturn(null);
        return new RedisCacheClient(redis, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        TraceUtil.clear();
    }

    @Test
    @DisplayName("异步重建线程内能读到发起方的 traceId")
    void rebuildThreadCarriesParentTraceId() throws Exception {
        RedisCacheClient client = newClient();
        ReflectionTestUtils.setField(client, "nullValueTtlSeconds", 30L);

        TraceUtil.start("trace-parent-0001");

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> seenInWorker = new AtomicReference<>();

        // 用反射直接调私有方法：要验证的就是「任务体里能不能读到 traceId」
        java.lang.reflect.Method m = RedisCacheClient.class.getDeclaredMethod(
                "runWithTraceId", String.class, String.class, long.class,
                java.util.function.Supplier.class, String.class);
        m.setAccessible(true);

        java.util.function.Supplier<String> loader = () -> {
            seenInWorker.set(TraceUtil.current());
            done.countDown();
            return "loaded";
        };

        Thread worker = new Thread(() -> {
            try {
                m.invoke(client, "trace-parent-0001", "demo:key", 60L, loader, "lock:demo:key");
            } catch (Exception ignored) {
            }
        }, "test-cache-rebuild");
        worker.start();

        assertTrue(done.await(3, TimeUnit.SECONDS), "重建任务应在 3 秒内执行完");
        worker.join(3000);

        assertEquals("trace-parent-0001", seenInWorker.get(),
                "重建线程里必须能读到发起方的 traceId，否则日志无法串联");
    }

    @Test
    @DisplayName("任务结束后 MDC 还原成进入前的值，不是清空")
    void mdcIsRestoredNotCleared() throws Exception {
        RedisCacheClient client = newClient();
        ReflectionTestUtils.setField(client, "nullValueTtlSeconds", 30L);

        java.lang.reflect.Method m = RedisCacheClient.class.getDeclaredMethod(
                "runWithTraceId", String.class, String.class, long.class,
                java.util.function.Supplier.class, String.class);
        m.setAccessible(true);

        AtomicReference<String> afterRun = new AtomicReference<>();

        // 模拟一个「线程被复用、进来时已经带着别人的 traceId」的场景
        Thread worker = new Thread(() -> {
            TraceUtil.start("trace-previous-9999");
            try {
                m.invoke(client, "trace-new-0002", "demo:key", 60L,
                        (java.util.function.Supplier<String>) () -> "loaded", "lock:demo:key");
            } catch (Exception ignored) {
            }
            afterRun.set(TraceUtil.current());
        }, "test-cache-rebuild-reuse");
        worker.start();
        worker.join(3000);

        assertEquals("trace-previous-9999", afterRun.get(),
                "共享线程池必须还原上下文：清空会抹掉借用方原有的 traceId");
    }
}
