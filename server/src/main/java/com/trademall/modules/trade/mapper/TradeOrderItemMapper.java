package com.trademall.modules.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.trade.entity.TradeOrderItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 普通订单明细：插入、按订单号读取，以及<b>部分退款的可退余量占位</b>。
 *
 * <p>明细行本身是不可变快照（价格、数量、分摊优惠都不许改），能变的只有两个退款计数：
 * {@code refunded_quantity} 与 {@code refunded_amount}。它们三个方法全是条件 UPDATE，
 * 靠影响行数判断胜负 —— 这是项目里贯穿始终的写法（下单扣库存、状态流转、审批打款都是它）。
 */
@Mapper
public interface TradeOrderItemMapper extends BaseMapper<TradeOrderItem> {

    /**
     * 申请退款时占位：把这一行的已退件数加上 n。
     *
     * <p><b>可退余量的并发安全全靠这一条 SQL</b>，WHERE 里带的是
     * {@code quantity - refunded_quantity >= n} —— 把「不能退超」这条不变量焊在数据库上，
     * 而不是先查余量再决定退多少。先查后写在这里是三处都错的写法：
     * 查与写之间别人已经退过了，两个请求都读到「还剩 1 件」，于是退出去 2 件。
     *
     * <p>20 个并发请求同时退 1 件时，只有一行上的加减是串行的：第一个把
     * {@code refunded_quantity} 从 0 update 成 1，其余 19 个的 WHERE 不再成立，全部命中 0 行、
     * 拿到 0 并抛「可退余量不足」。数据库替我们做了互斥，不需要应用层加锁。
     *
     * <p>为什么占位发生在<b>申请</b>而不是审批：安全库存要的是「不会退超」，
     * 而不是「不会同时申请」。占位在申请时，同一件货就不可能出现在两张待审批的退款单里；
     * 驳回时再原样放回去（见 {@link #releaseRefundQuantity}）。
     */
    @Update("UPDATE trade_order_item SET refunded_quantity = refunded_quantity + #{quantity} "
            + "WHERE id = #{orderItemId} AND quantity - refunded_quantity >= #{quantity}")
    int reserveRefundQuantity(@Param("orderItemId") Long orderItemId, @Param("quantity") int quantity);

    /**
     * 驳回 / 审批失败时把占位放回去。
     *
     * <p>WHERE 带 {@code refunded_quantity >= n}：绝不把计数减成负数。
     * 命中 0 行说明数据本来就不一致，调用方记日志即可 —— 少放一次只是这几件暂时退不了，
     * 减成负数会让「可退余量」凭空变大，那是能退超的口子。
     */
    @Update("UPDATE trade_order_item SET refunded_quantity = refunded_quantity - #{quantity} "
            + "WHERE id = #{orderItemId} AND refunded_quantity >= #{quantity}")
    int releaseRefundQuantity(@Param("orderItemId") Long orderItemId, @Param("quantity") int quantity);

    /**
     * 审批通过时累加这一行已退的钱。
     *
     * <p>{@code refunded_amount = refunded_amount + ?} 是数据库原子读改写，
     * 两张退款单并发审批时不会互相覆盖（应用层读-加-写会丢一笔）。
     * 上界条件是结果条件而不是过程条件：这一行累计退掉的商品钱不许超过它真正付掉的钱
     * （{@code item_amount − discount_amount}，运费不在里面，见 RefundAmountCalculator）。
     */
    @Update("UPDATE trade_order_item SET refunded_amount = refunded_amount + #{delta} "
            + "WHERE id = #{orderItemId} "
            + "AND refunded_amount + #{delta} <= item_amount - discount_amount")
    int accumulateRefundAmount(@Param("orderItemId") Long orderItemId, @Param("delta") int delta);
}