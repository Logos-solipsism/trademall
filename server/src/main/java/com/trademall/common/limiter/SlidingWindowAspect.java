package com.trademall.common.limiter;

import com.trademall.common.blacklist.BlacklistService;
import com.trademall.common.blacklist.ClientIpResolver;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.trace.TraceUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * 滑动窗口限流切面。
 * key 组合规则：rate:{业务键}:{维度}:{身份}，例如 rate:seckill:USER:9003
 * 身份一律取自服务端上下文，绝不用请求参数——否则攻击者传别人的 ID 就能把别人的额度耗光。
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class SlidingWindowAspect {

    private final SlidingWindowLimiter limiter;
    private final BlacklistService blacklistService;

    /**
     * 当前请求的客户端 IP：优先用拦截器写进上下文的（JWT 鉴权时已经解析过一次），
     * 没有就现取（未登录接口）。解析规则收敛在 ClientIpResolver，禁止在这里再写第二份。
     */
    private String currentClientIp() {
        UserContext.LoginUser loginUser = UserContext.get();
        if (loginUser != null && loginUser.clientIp() != null) {
            return String.valueOf(loginUser.clientIp());
        }
        try {
            ServletRequestAttributes attributes =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attributes == null) {
                return ClientIpResolver.UNKNOWN_IP;
            }
            return ClientIpResolver.resolve(attributes.getRequest());
        } catch (Exception e) {
            return ClientIpResolver.UNKNOWN_IP;
        }
    }

    @Around("@annotation(com.trademall.common.limiter.SlidingWindowLimit)")
    public Object around(ProceedingJoinPoint point) throws Throwable {
        Method method = ((MethodSignature) point.getSignature()).getMethod();
        SlidingWindowLimit annotation = method.getAnnotation(SlidingWindowLimit.class);

        // 客户端 IP 先算一次：IP 维度拿它当分桶身份，被限流时拿它记违规，同一个请求只解析一次。
        String clientIp = currentClientIp();
        Long userId = UserContext.userId();

        // 账号维度的封禁在这里检查：过滤器层（BlacklistFilter）早于鉴权、拿不到 userId，
        // 那一层只能按 IP 挡匿名刷；已经登录的人要用「封账号」而不是「封 IP」来惩罚，
        // 否则同一个 NAT 出口下的其它用户会被一起挡住。
        if (blacklistService.isUserBanned(userId)) {
            log.warn("账号在黑名单中，请求被拒绝(未进入限流), userId={}, method={}", userId, method.getName());
            throw BizException.tooManyRequests("账号已被临时限制，请稍后再试");
        }

        String identity = switch (annotation.dimension()) {
            // USER 维度未登录时【不能】共用一个 "anonymous" 桶：
            // 那样所有匿名请求会挤进同一个桶，一个人刷就把别人的额度吃光（等于给攻击者一个 DoS 入口）。
            // 所以退回按 IP 分桶——和 IP 分支同一个道理，只是换个方向。
            case USER -> userId != null ? String.valueOf(userId) : ("anon-ip:" + clientIp);
            // 未登录接口（比如登录、注册）走不到拦截器，UserContext 是空的，
            // 这时必须从当前 HTTP 请求里取真实 IP —— 否则所有客户端的登录请求会挤进同一个桶，
            // 变成"全局限流"，一个人刷就能把别人挡住。
            case IP -> clientIp;
            case GLOBAL -> "global";
        };

        String bucketKey = "rate:" + annotation.key() + ":" + annotation.dimension() + ":" + identity;
        // 成员用 traceId + 随机串：同一毫秒内的并发请求也不会互相覆盖
        String member = TraceUtil.current() + "-" + UUID.randomUUID();

        boolean allowed = limiter.tryAcquire(bucketKey, annotation.windowSeconds(),
                annotation.maxRequests(), member);
        if (!allowed) {
            // 被限流即计一次违规，同时记在 IP 与账号两个维度上：
            //   - IP 维度：挡「没有身份的匿名刷」，由 BlacklistFilter 在鉴权前拦；
            //   - 账号维度：惩罚只落在这个账号上，不影响同 IP 的其它用户（切面层上方已检查）。
            // 注意这里传的是【客户端 IP + userId】，不是分桶身份 identity：
            // identity 在 GLOBAL 维度下是字符串 "global"，拿它记会写出没人查的死 key。
            // 拿不到有效 IP / 未登录都不用特判，recordViolation 内部会跳过对应维度。
            // 失败在 BlacklistService 内部被吞掉（fail-open），不会影响 429 的抛出。
            blacklistService.recordViolation(clientIp, userId);
            log.warn("触发滑动窗口限流, key={}, method={}", bucketKey, method.getName());
            throw BizException.tooManyRequests(annotation.message());
        }
        return point.proceed();
    }
}
