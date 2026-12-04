package com.trademall.modules.trade.stream;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 订单推送连接的保活心跳。
 *
 * <p>为什么单独一个类而不是在 {@link OrderStreamRegistry} 里写 {@code @Scheduled}：
 * 注册表是<b>纯数据结构</b>，不依赖调度器就能单测；把定时任务隔开之后，
 * 「心跳推什么、多久推一次」与「注册表怎么增删」是两件可以分别改的事。
 *
 * <p>心跳的两个作用：让链路上的代理别把空闲连接掐掉（见 {@link OrderStreamRegistry#HEARTBEAT_MILLIS}），
 * 以及借一次 write 顺带识别已经断掉的连接（写失败即回收）。
 *
 * <p>{@code fixedDelay} 而不是 {@code fixedRate}：一轮心跳要遍历所有连接，
 * 用 fixedDelay 让间隔从上一轮<b>结束</b>开始算，连接多的时候不会堆积重叠的轮次。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderStreamHeartbeat {

    private final OrderStreamRegistry registry;

    @Scheduled(fixedDelay = OrderStreamRegistry.HEARTBEAT_MILLIS)
    public void tick() {
        try {
            int touched = registry.heartbeat();
            if (touched > 0) {
                log.debug("订单推送心跳已发送，连接数={}", touched);
            }
        } catch (Exception e) {
            // 心跳失败不能影响任何东西：它本来就是为了让连接活着，调度线程挂掉才是真事故
            log.warn("订单推送心跳异常 cause={}", e.getMessage());
        }
    }
}
