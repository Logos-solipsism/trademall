package com.trademall.common.cache;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.trademall.common.trace.TraceUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 热点数据的缓存读写，解决三个经典问题：
 *
 * <p>1) <b>缓存穿透</b>：查不到的数据也写一份「空值标记」并设置短 TTL，
 *    这样同一批不存在的 id 只会打一次数据库；
 * <p>2) <b>缓存击穿</b>：热点 key 用「逻辑过期」——缓存里额外存一个逻辑过期时间，
 *    逻辑过期后<b>不删 key</b>，而是返回旧值并由一个后台线程异步重建，
 *    重建期间所有请求都能拿到数据、不会被阻塞（对比：互斥锁方案会让请求排队等待）；
 * <p>3) <b>缓存一致性</b>：更新数据时由调用方「先更新数据库、再删缓存」，
 *    删除失败则投递消息让消费者重试（见 CacheEvictService）。
 *
 * <p>重建用 SETNX 做互斥：保证同一时刻只有一个线程去回源，其他请求直接拿旧值。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisCacheClient {

    /** 空值标记：命中它说明"数据库里确实没有这条数据"，用来防止穿透 */
    private static final String NULL_MARK = "__NULL__";

    /** 重建互斥锁 key 前缀 */
    private static final String REBUILD_LOCK_PREFIX = "cache:rebuild:lock:";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    @Value("${trademall.cache.null-value-ttl-seconds:30}")
    private long nullValueTtlSeconds;

    /**
     * 重建线程池的队列容量。必须是明确数字，不能是"放得下就行"。
     */
    private static final int REBUILD_QUEUE_CAPACITY = 200;

    /**
     * 后台重建线程池。
     *
     * <p><b>为什么不用 {@code Executors.newFixedThreadPool}</b>：它用的是无界 {@code LinkedBlockingQueue}。
     * 缓存大面积失效时（一次批量 evict、或 Redis 重启后大量 key 同时逻辑过期），
     * 重建任务会无限堆积——每个任务还持有 loader 闭包和 key 字符串——最终 OOM。
     *
     * <p><b>为什么不用 CallerRunsPolicy</b>：它让提交任务的请求线程自己跑重建，
     * 等于把「异步重建」变回「同步 rebuild」，把耗时操作塞回用户请求路径，
     * 正好废掉逻辑过期的意义。
     *
     * <p>所以用有界队列 + AbortPolicy：队列满时显式拒绝，由 {@link #asyncRebuild} 捕获后降级——
     * 放弃本次重建、继续读旧值。丢一次重建只是「这次没刷新」；阻塞请求或 OOM 是事故。
     */
    private final ExecutorService rebuildPool = new ThreadPoolExecutor(
            4, 8,
            60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(REBUILD_QUEUE_CAPACITY),
            new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger();

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cache-rebuild-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.AbortPolicy());

    /**
     * 按「逻辑过期」策略读取缓存。
     *
     * @param key              缓存 key
     * @param type             返回值类型
     * @param logicTtlSeconds  逻辑过期时间（秒）：超过它就会触发异步重建
     * @param loader           回源函数（查数据库）
     * @return 缓存命中返回缓存值；命中空值标记返回 null；未命中返回 null 并写入空值标记
     */
    public <T> T getWithLogicExpire(String key, Class<T> type, long logicTtlSeconds, Supplier<T> loader) {
        String cached = redis.opsForValue().get(key);

        // 1) 命中空值标记：数据库里没有这条数据，直接返回，不再回源（防穿透）
        if (NULL_MARK.equals(cached)) {
            return null;
        }

        // 2) 完全未命中（缓存刚被删或从没写过）：用 SETNX 只放一个线程回源，其余短暂等待后重读缓存。
        //    不这样做的话，热点 key 被删的瞬间会有 N 个并发请求同时打到数据库（冷启动击穿）。
        if (cached == null) {
            String lockKey = REBUILD_LOCK_PREFIX + key;
            Boolean got = redis.opsForValue().setIfAbsent(lockKey, UUID.randomUUID().toString(), Duration.ofSeconds(10));
            if (Boolean.TRUE.equals(got)) {
                try {
                    countLoad(key);
                    T loaded = loader.get();
                    if (loaded == null) {
                        redis.opsForValue().set(key, NULL_MARK, Duration.ofSeconds(nullValueTtlSeconds));
                        return null;
                    }
                    writeWithLogicExpire(key, loaded, logicTtlSeconds);
                    return loaded;
                } finally {
                    redis.delete(lockKey);
                }
            }
            // 没抢到锁：等一小会儿再读缓存（此时别人正在重建），仍读不到才自己兜底回源
            sleepQuietly(60);
            String retry = redis.opsForValue().get(key);
            if (NULL_MARK.equals(retry)) {
                return null;
            }
            if (retry != null) {
                try {
                    JsonNode node = objectMapper.readTree(retry);
                    return objectMapper.treeToValue(node.path("data"), type);
                } catch (Exception ignored) {
                    // 解析失败就往下走，自己回源
                }
            }
            countLoad(key);
            return loader.get();
        }

        // 3) 命中：判断逻辑过期时间
        try {
            JsonNode node = objectMapper.readTree(cached);
            long expireAt = node.path("expireAt").asLong(0);
            T data = objectMapper.treeToValue(node.path("data"), type);
            if (System.currentTimeMillis() > expireAt) {
                // 逻辑已过期：先返回旧值，再异步重建（不阻塞当前请求，也不会出现缓存击穿）
                asyncRebuild(key, type, logicTtlSeconds, loader);
            }
            return data;
        } catch (Exception e) {
            log.warn("缓存反序列化失败，按未命中处理 key={}, cause={}", key, e.getMessage());
            T loaded = loader.get();
            if (loaded != null) {
                writeWithLogicExpire(key, loaded, logicTtlSeconds);
            }
            return loaded;
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 写入带逻辑过期时间的缓存；物理 TTL 给逻辑过期的 3 倍，保证逻辑过期后旧值还在，能继续兜住流量 */
    public void writeWithLogicExpire(String key, Object value, long logicTtlSeconds) {
        try {
            ObjectNode wrapper = objectMapper.createObjectNode();
            wrapper.put("expireAt", System.currentTimeMillis() + logicTtlSeconds * 1000);
            wrapper.set("data", objectMapper.valueToTree(value));
            redis.opsForValue().set(key, objectMapper.writeValueAsString(wrapper),
                    Duration.ofSeconds(logicTtlSeconds * 3));
        } catch (Exception e) {
            log.warn("写缓存失败 key={}, cause={}", key, e.getMessage());
        }
    }

    /**
     * 统计某个 key 回源数据库的次数（只回源时才 +1，开销可以忽略）。
     * 用途：验证"缓存击穿时只回源一次""不存在的 id 只回源一次"，把结论变成可复现的数字。
     */
    private void countLoad(String key) {
        try {
            redis.opsForValue().increment("cache:loadcount:" + key);
        } catch (Exception ignored) {
            // 计数失败不影响主流程
        }
    }

    /** 查询某个 key 的累计回源次数（压测脚本用） */
    public long loadCount(String key) {
        String value = redis.opsForValue().get("cache:loadcount:" + key);
        return value == null ? 0 : Long.parseLong(value);
    }

    /** 删除缓存（改数据时用）；返回是否删除成功，失败由调用方走补偿 */
    public boolean evict(String key) {
        try {
            redis.delete(key);
            return true;
        } catch (Exception e) {
            log.warn("删除缓存失败，需要补偿 key={}, cause={}", key, e.getMessage());
            return false;
        }
    }

    private <T> void asyncRebuild(String key, Class<T> type, long logicTtlSeconds, Supplier<T> loader) {
        String lockKey = REBUILD_LOCK_PREFIX + key;
        // SETNX 互斥：只有一个线程能拿到锁去回源，其他请求继续用旧值
        Boolean got = redis.opsForValue().setIfAbsent(lockKey, UUID.randomUUID().toString(), Duration.ofSeconds(10));
        if (!Boolean.TRUE.equals(got)) {
            return;
        }
        // 提交前先把父线程的 traceId 抓下来：任务真正跑起来时，请求线程可能已经结束、
        // MDC 已经被 TraceIdFilter 清掉了，那时再读 current() 就是空串。
        String parentTraceId = TraceUtil.current();
        try {
            rebuildPool.submit(() -> runWithTraceId(parentTraceId, key, logicTtlSeconds, loader, lockKey));
        } catch (RejectedExecutionException rejected) {
            // 队列已满（积压超过 REBUILD_QUEUE_CAPACITY）：放弃本次重建。
            // 请求继续读旧值，不影响可用性。
            //
            // 关键：这里必须把刚拿到的 SETNX 锁删掉。
            // 如果直接 return，锁会挂满 10 秒 TTL——这 10 秒内所有本该触发重建的请求
            // 都会因为 setIfAbsent 失败而静默跳过重建，缓存就一直是旧的，
            // 一次队列打满会演变成「这段时间内谁也没重建成功」。
            log.warn("缓存重建队列已满，放弃本次重建 key={}, capacity={}", key, REBUILD_QUEUE_CAPACITY);
            deleteLockQuietly(lockKey);
        }
    }

    /**
     * 在重建线程里带上发起方的 traceId 执行重建任务。
     *
     * <p><b>为什么是「还原」而不是「清空」</b>：重建线程池是<b>共享</b>的，线程会被复用。
     * 进来时 MDC 里可能还残留着上一个任务的 traceId；清空只能保证这次干净，
     * 但只要本次任务中途抛异常，那个残留值就会留给下一个任务。
     * 所以先备份当前值 → 设置父线程的 traceId → finally 里恢复备份。
     *
     * <p><b>这与 MQ 消费端的写法不同，是对的做法</b>：MQ 消费者（如 {@code OrderCreateConsumer}）
     * 用的是 {@code TraceUtil.start(...)} + {@code clear()}，因为消费线程是"一条消息一个回合"
     * 的一次性语义，清空即可；而这里借的是共享池，必须还原。
     */
    private <T> void runWithTraceId(String traceId, String key, long logicTtlSeconds,
                                    Supplier<T> loader, String lockKey) {
        String previous = MDC.get(TraceUtil.MDC_KEY);
        TraceUtil.start(traceId);
        try {
            log.info("缓存逻辑过期，异步重建 key={}", key);
            countLoad(key);
            T loaded = loader.get();
            if (loaded != null) {
                writeWithLogicExpire(key, loaded, logicTtlSeconds);
            } else {
                redis.opsForValue().set(key, NULL_MARK, Duration.ofSeconds(nullValueTtlSeconds));
            }
        } catch (Exception e) {
            log.warn("异步重建缓存失败 key={}, cause={}", key, e.getMessage());
        } finally {
            // 还原而不是清空：线程是复用的，清空会把借用方原有的上下文一起抹掉
            if (previous == null) {
                TraceUtil.clear();
            } else {
                MDC.put(TraceUtil.MDC_KEY, previous);
            }
            // 只在任务真正执行过之后才删锁（见下方拒绝分支的说明）
            deleteLockQuietly(lockKey);
        }
    }

    /** 删锁失败只记日志：锁有 TTL 兜底，不能因为删锁失败影响主流程 */
    private void deleteLockQuietly(String lockKey) {
        try {
            redis.delete(lockKey);
        } catch (Exception e) {
            log.warn("释放重建锁失败（等 TTL 自动过期） lockKey={}, cause={}", lockKey, e.getMessage());
        }
    }
}
