package com.trademall.common.blacklist;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 应用层 IP 黑名单。
 *
 * <p>为什么要有它：限流（滑动窗口）每拒绝一次请求都要跑一次 Redis Lua（清 ZSet + 统计 + 写入）。
 * 被持续攻击时，限流组件自己反而成了 Redis 的热点。黑名单把「已经确认在刷的 IP」提前挡在
 * Servlet 过滤器层——一个 GET，连 Lua 都不跑。
 *
 * <p>计数口径：限流拒绝一次算一次违规（{@link #recordViolation}），
 * 窗口内违规数达到阈值就封 ban-seconds 秒。这几个数字都是<b>策略值</b>，不是实测最优值，
 * 生产要按真实流量调（见 application.yml 的 trademall.blacklist 段）。
 *
 * <p><b>总开关</b>（{@code trademall.blacklist.enabled}）：关掉后本类读不查、写不写，全程零 Redis 访问
 * —— 过滤器层先短路省掉一次调用，本类再兜底判断一次，两层都不依赖"调用方记得判断"。
 * 边界说明：<b>禁用期间不累计违规</b>——否则重新打开开关的那一刻，禁用期攒下的计数会立刻
 * 对历史 IP 生效（攒的账在恢复瞬间集体兑现）。
 *
 * <p>两条铁律：
 * <ul>
 *   <li><b>fail-open</b>：Redis 异常一律当作「没封 / 不计」，黑名单是保护手段，
 *       不能因为保护组件自己挂了把业务请求全拒掉；</li>
 *   <li><b>绝不上抛</b>：写违规计数失败也只是 log.warn，不能让限流路径抛异常。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BlacklistService {

    private static final String BAN_KEY_PREFIX = "black:list:";
    private static final String VIOLATION_KEY_PREFIX = "black:violation:";
    /** 账号维度的封禁/计数 key：与 IP 维度分开，互不影响 */
    private static final String USER_BAN_KEY_PREFIX = "black:user:";
    private static final String USER_VIOLATION_KEY_PREFIX = "black:user-violation:";

    private final StringRedisTemplate redis;

    /**
     * 总开关：false = 本类读不查、写不写，全程零 Redis 访问。
     * 判断做在这里（而不是只靠调用方记得先判断），过滤器那层只是先短路省一次调用。
     */
    @Value("${trademall.blacklist.enabled:true}")
    private boolean enabled;

    /** 窗口内违规达到这个次数就封禁 */
    @Value("${trademall.blacklist.violation-threshold:20}")
    private int violationThreshold;

    /** 违规计数的统计窗口（秒） */
    @Value("${trademall.blacklist.violation-window-seconds:60}")
    private long violationWindowSeconds;

    /** 封禁时长（秒） */
    @Value("${trademall.blacklist.ban-seconds:300}")
    private long banSeconds;

    /** 被黑名单拒掉的请求数：进程内计数，零网络开销，仅供压测取证 */
    private final AtomicLong rejectedCount = new AtomicLong();

    /** 该 IP 当前是否在封禁名单里；总开关关闭 / ip 无效 / Redis 异常都返回 false（fail-open） */
    public boolean isBanned(String ip) {
        if (!enabled || !isValidIp(ip)) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey(banKey(ip)));
        } catch (Exception e) {
            log.warn("黑名单查询失败, 降级放行 ip={}, cause={}", ip, e.getMessage());
            return false;
        }
    }

    /**
     * 记一次违规，<b>同时作用于 IP 与账号两个维度</b>。
     *
     * <p>为什么要两个维度：限流是按业务维度分桶的（见 {@code SlidingWindowAspect}），
     * 抢购/支付/AI 对话都是 USER 维度，被刷的是某个账号。如果违规只记在 IP 上，
     * 同一个 NAT 出口（公司、学校、网吧）下的其它用户会被一起挡住——这是真实事故级别的误伤。
     *
     * <p><b>两个维度的分工</b>：
     * <ul>
     *   <li>{@code ip} 非空：照旧记 IP 维度。它挡的是「没有身份的匿名刷」，
     *       由 {@code BlacklistFilter} 在鉴权之前检查，被拒后连限流 Lua 都不用跑。</li>
     *   <li>{@code userId} 非空（鉴权之后才拿得到）：记账号维度，封也只封这个账号。
     *       {@code SlidingWindowAspect} 会在执行业务方法前检查它。密钥与 IP 维度完全分开。</li>
     * </ul>
     *
     * <p><b>参数校验</b>：ip 无效时跳过 IP 维度（不计数，否则无头请求会挤进同一个桶把别人封了）；
     * userId 为 null 时跳过账号维度（未登录接口本来就没有账号）。
     * 两者都无效直接返回。
     *
     * <p>任一维度写失败都只 log.warn，绝不上抛——限流路径不能因为黑名单写失败而报错。
     */
    public void recordViolation(String ip, Long userId) {
        if (!enabled) {
            return;
        }
        if (isValidIp(ip)) {
            recordIpViolation(ip);
        }
        if (userId != null) {
            recordUserViolation(userId);
        }
    }

    /** 兼容旧调用：只有 IP 时记 IP 维度 */
    public void recordViolation(String ip) {
        recordViolation(ip, null);
    }

    private void recordIpViolation(String ip) {
        try {
            String violationKey = violationKey(ip);
            Long count = redis.opsForValue().increment(violationKey);
            if (count == null) {
                return;
            }
            if (count == 1L) {
                // 第一次违规才设过期：每次 INCR 都 EXPIRE 会变成固定窗口，永不衰减
                redis.expire(violationKey, Duration.ofSeconds(violationWindowSeconds));
            }
            if (count >= violationThreshold) {
                redis.opsForValue().set(banKey(ip), "1", Duration.ofSeconds(banSeconds));
                redis.delete(violationKey);
                log.warn("IP 违规次数达到阈值已封禁, ip={}, violations={}, banSeconds={}",
                        ip, count, banSeconds);
            }
        } catch (Exception e) {
            log.warn("记录 IP 维度违规失败（忽略）, ip={}, cause={}", ip, e.getMessage());
        }
    }

    private void recordUserViolation(Long userId) {
        try {
            String violationKey = userViolationKey(userId);
            Long count = redis.opsForValue().increment(violationKey);
            if (count == null) {
                return;
            }
            if (count == 1L) {
                redis.expire(violationKey, Duration.ofSeconds(violationWindowSeconds));
            }
            if (count >= violationThreshold) {
                redis.opsForValue().set(userBanKey(userId), "1", Duration.ofSeconds(banSeconds));
                redis.delete(violationKey);
                log.warn("账号违规次数达到阈值已封禁, userId={}, violations={}, banSeconds={}",
                        userId, count, banSeconds);
            }
        } catch (Exception e) {
            log.warn("记录账号维度违规失败（忽略）, userId={}, cause={}", userId, e.getMessage());
        }
    }

    /**
     * 该账号是否已被封禁。<b>只能在鉴权之后调用</b>（过滤器层还没有 userId）。
     * 总开关关闭 / userId 为空 / Redis 异常都返回 false（fail-open）。
     */
    public boolean isUserBanned(Long userId) {
        if (!enabled || userId == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey(userBanKey(userId)));
        } catch (Exception e) {
            log.warn("账号封禁查询失败, 降级放行 userId={}, cause={}", userId, e.getMessage());
            return false;
        }
    }

    /** 删除该 IP 的封禁与违规计数，压测/测试清场用 */
    public void reset(String ip) {
        if (!isValidIp(ip)) {
            return;
        }
        try {
            redis.delete(List.of(banKey(ip), violationKey(ip)));
        } catch (Exception e) {
            log.warn("重置黑名单失败（忽略）, ip={}, cause={}", ip, e.getMessage());
        }
    }

    /** 删除该账号的封禁与违规计数，压测/测试清场用 */
    public void resetUser(Long userId) {
        if (userId == null) {
            return;
        }
        try {
            redis.delete(List.of(userBanKey(userId), userViolationKey(userId)));
        } catch (Exception e) {
            log.warn("重置账号黑名单失败（忽略）, userId={}, cause={}", userId, e.getMessage());
        }
    }

    /** 过滤器每拒掉一个请求就调一次：纯内存自增，不碰 Redis */
    public void recordRejected() {
        rejectedCount.incrementAndGet();
    }

    public long rejectedCount() {
        return rejectedCount.get();
    }

    /** 供压测口子把取证计数清零 */
    public void resetRejectedCount() {
        rejectedCount.set(0);
    }

    /** ip 为空 / 空白 / unknown-ip 一律当作无效，不查也不写 Redis */
    private boolean isValidIp(String ip) {
        return ip != null && !ip.isBlank() && !ClientIpResolver.UNKNOWN_IP.equals(ip);
    }

    private String banKey(String ip) {
        return BAN_KEY_PREFIX + ip;
    }

    private String violationKey(String ip) {
        return VIOLATION_KEY_PREFIX + ip;
    }

    private String userBanKey(Long userId) {
        return USER_BAN_KEY_PREFIX + userId;
    }

    private String userViolationKey(Long userId) {
        return USER_VIOLATION_KEY_PREFIX + userId;
    }
}
