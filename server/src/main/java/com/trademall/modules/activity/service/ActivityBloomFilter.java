package com.trademall.modules.activity.service;

import com.trademall.modules.activity.entity.FlashActivity;
import com.trademall.modules.activity.mapper.FlashActivityMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** 活动 ID 的 Redis 位图过滤器。只把 false 当作确定不存在；Redis 异常时放行到原缓存路径。 */
@Slf4j
@Component
public class ActivityBloomFilter {
    private final StringRedisTemplate redis;
    private final FlashActivityMapper activityMapper;
    @Value("${trademall.cache.activity-bloom-key:activity:detail:bloom:v1}") private String key;
    @Value("${trademall.cache.activity-bloom-bits:16777216}") private long bitCount;
    @Value("${trademall.cache.activity-bloom-hashes:4}") private int hashCount;
    private volatile boolean ready;

    public ActivityBloomFilter(StringRedisTemplate redis, FlashActivityMapper activityMapper) { this.redis = redis; this.activityMapper = activityMapper; }

    /** 启动时装入现有活动，避免重启后的详情请求被过滤器误拒。 */
    @PostConstruct
    public void warmUp() {
        try {
            List<FlashActivity> activities = activityMapper.selectList(null);
            for (FlashActivity activity : activities) register(activity.getId());
            ready = true;
            log.info("活动布隆过滤器预热完成 count={}, bits={}, hashes={}", activities.size(), bitCount, hashCount);
        } catch (Exception e) {
            log.warn("活动布隆过滤器预热失败，详情查询将降级到缓存回源，cause={}", e.getMessage());
        }
    }

    /** 活动写入后注册；位图只增不删，避免删除后误拒新活动。 */
    public void register(Long activityId) {
        if (activityId == null) return;
        try { for (long offset : offsets(activityId)) redis.opsForValue().setBit(key, offset, true); }
        catch (Exception e) { log.warn("活动布隆过滤器写入失败，降级到缓存路径 activityId={}, cause={}", activityId, e.getMessage()); }
    }

    /** Redis 异常时放行，保证过滤器不是单点故障。 */
    public boolean mightContain(Long activityId) {
        if (activityId == null || !ready) return true;
        try {
            // 位图被 Redis 重启/淘汰清掉时放行；否则会把所有正常活动误判为不存在。
            if (!Boolean.TRUE.equals(redis.hasKey(key))) return true;
            for (long offset : offsets(activityId)) if (!Boolean.TRUE.equals(redis.opsForValue().getBit(key, offset))) return false;
            return true;
        } catch (Exception e) {
            log.warn("活动布隆过滤器读取失败，放行到缓存路径 activityId={}, cause={}", activityId, e.getMessage());
            return true;
        }
    }

    private long[] offsets(Long activityId) {
        byte[] digest;
        try { digest = MessageDigest.getInstance("SHA-256").digest(String.valueOf(activityId).getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("JDK 必须提供 SHA-256", e); }
        long[] result = new long[hashCount];
        long h1 = ByteBuffer.wrap(digest, 0, 8).getLong(), h2 = ByteBuffer.wrap(digest, 8, 8).getLong();
        for (int i = 0; i < hashCount; i++) result[i] = Math.floorMod(h1 + (long) i * h2, bitCount);
        return result;
    }
}