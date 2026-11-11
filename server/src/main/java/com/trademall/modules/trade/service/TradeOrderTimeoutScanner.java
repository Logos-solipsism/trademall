package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 普通订单超时关单的兜底扫描。
 *
 * <p>主机制是 RocketMQ 延迟消息（下单事务提交后投一条到点关单的消息）。延迟消息会丢——
 * 发送失败、broker 抖动、消费失败重试耗尽进死信——一旦丢了，订单会永远停在 PENDING_PAY：
 * 用户不付款，库存也不回池子。这个任务只兜住漏网的那几条，不是主机制，所以跑得很低频。
 *
 * <p>幂等：关单走 {@link TradeOrderMapper#timeoutIfPending} 的条件更新（只允许 PENDING_PAY → TIMEOUT），
 * 只有真正改动了那一行才会回补库存；延迟消息、死信重放、兜底扫描三条路同时命中也不会重复回补。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TradeOrderTimeoutScanner {

    private static final int BATCH = 200;

    /** 支付超时时间（秒），与延迟消息共用同一个配置项 */
    @Value("${trademall.trade.order-timeout-seconds:1800}")
    private long orderTimeoutSeconds;

    /** 宽限（秒）：比超时时间再多等这么久，避免和延迟消息抢同一条订单 */
    @Value("${trademall.trade.timeout-fallback-grace-seconds:60}")
    private long graceSeconds;

    private final TradeOrderMapper orderMapper;
    private final TradeOrderService orderService;

    @Scheduled(fixedDelayString = "${trademall.trade.timeout-fallback-interval-ms:60000}")
    public void scan() {
        try {
            LocalDateTime deadline = LocalDateTime.now().minusSeconds(orderTimeoutSeconds + graceSeconds);
            List<TradeOrder> stale = orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                    .eq(TradeOrder::getStatus, TradeOrder.STATUS_PENDING_PAY)
                    .lt(TradeOrder::getCreateTime, deadline)
                    .last("limit " + BATCH));
            if (stale.isEmpty()) {
                return;
            }
            int closed = 0;
            for (TradeOrder order : stale) {
                // 单条失败不影响其它订单：这一条下一轮还会被扫到
                try {
                    if (orderService.timeoutOrder(order.getOrderNo())) {
                        closed++;
                    }
                } catch (Exception e) {
                    log.warn("普通订单兜底关单失败，下一轮重试 orderNo={}", order.getOrderNo(), e);
                }
            }
            log.warn("普通订单兜底关单：扫到 {} 条超时未支付订单，补关 {} 条（这些是延迟消息漏掉的）",
                    stale.size(), closed);
        } catch (Exception e) {
            // 扫描本身出问题不能影响业务，下一轮再来
            log.error("普通订单兜底关单扫描异常", e);
        }
    }
}
