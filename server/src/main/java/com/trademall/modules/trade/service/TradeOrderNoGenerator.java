package com.trademall.modules.trade.service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 普通订单 / 退款单号生成器：<b>前缀 + 秒级时间戳 + 用户尾号 3 位 + 6 位自增序列</b>。
 *
 * <p>为什么另起一个类而不是复用 {@code modules.seckill.service.OrderNoGenerator}：
 * 抢购与普通交易是两条独立的业务线，订单号前缀是「这单从哪条链路来」的<b>第一眼标识</b>。
 * 运营、客服、对账脚本都按前缀分流（FM = 抢购，TR = 普通订单，AS = 退款单）；
 * 如果共用 FM，排查时只能再回表 join 才知道订单类型。两边结构相同、实现独立，
 * 各自演进（比如普通订单以后要按仓分片）也不会互相牵连。
 *
 * <p>自增序列而不是随机数：同一用户同一秒可能下多单，订单号上有唯一索引，碰撞就是下单失败。
 * 序列在单进程内保证不重复；多实例部署时各实例序列独立，理论上同一秒存在撞号可能，
 * 那时应换成全局序列（Redis INCR）或雪花算法，数据库的唯一索引是最后一道兜底。
 */
public final class TradeOrderNoGenerator {

    /** 普通订单前缀 */
    public static final String PREFIX_ORDER = "TR";

    /** 退款单前缀（整单退，after_sale 表） */
    public static final String PREFIX_AFTER_SALE = "AS";

    /**
     * 部分退款单前缀（refund_order 表）。
     *
     * <p>与 AS 分开而不是共用：对账与客服排查时，「这是整单退还是部分退」必须一眼看得出来 ——
     * 两者的金额口径不同（AS 退的是实付全额，RF 退的是分摊后的商品钱 + 可选运费），
     * 共用前缀会逼着人回表 join 才知道该按哪套口径核。
     */
    public static final String PREFIX_REFUND = "RF";

    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final int SEQ_BOUND = 1_000_000;

    /** 进程内自增序列，起始值随机，避免多实例同时启动时序列完全同步 */
    private static final AtomicInteger SEQ = new AtomicInteger(ThreadLocalRandom.current().nextInt(SEQ_BOUND));

    private TradeOrderNoGenerator() {
    }

    public static String nextOrderNo(Long userId) {
        return next(PREFIX_ORDER, userId);
    }

    public static String nextAfterSaleNo(Long userId) {
        return next(PREFIX_AFTER_SALE, userId);
    }

    public static String nextRefundNo(Long userId) {
        return next(PREFIX_REFUND, userId);
    }

    /**
     * @param prefix TR / AS；订单号与退款单号共用同一个序列，保证同一用户同一秒内的两个号不会撞
     */
    public static String next(String prefix, Long userId) {
        int seq = Math.floorMod(SEQ.incrementAndGet(), SEQ_BOUND);
        return prefix + LocalDateTime.now().format(FORMAT)
                + String.format("%03d", Math.floorMod(userId == null ? 0L : userId, 1000L))
                + String.format("%06d", seq);
    }
}
