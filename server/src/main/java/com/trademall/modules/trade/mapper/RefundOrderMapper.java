package com.trademall.modules.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.trade.entity.RefundOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 部分退款单。审批链路与 {@code AfterSaleMapper} 完全一样：APPLIED → APPROVED → REFUNDED
 * 两条条件 UPDATE 在同一事务里，并发审批时只有先命中 APPLIED 的那一次能继续，
 * 同一笔钱不会被打两次。
 *
 * <p>与整单退的唯一区别在 {@link #accumulateOrderRefunded}：部分退款要把这一笔
 * 累加到订单的 {@code refunded_amount} 上，而这是<b>并发累加</b> ——
 * 用 {@code SET refunded_amount = refunded_amount + ?} 交给数据库做原子加法，
 * 绝不能在应用层读出来加一写回去（两张退款单同时审批时，后者会覆盖前者，少算一笔钱）。
 */
@Mapper
public interface RefundOrderMapper extends BaseMapper<RefundOrder> {

    /** 审批通过第一步：APPLIED → APPROVED */
    @Update("UPDATE refund_order SET status = 'APPROVED', version = version + 1, update_time = NOW() "
            + "WHERE refund_no = #{refundNo} AND status = 'APPLIED'")
    int approveIfApplied(@Param("refundNo") String refundNo);

    /** 审批通过第二步（同一事务）：APPROVED → REFUNDED，写打款时间 */
    @Update("UPDATE refund_order SET status = 'REFUNDED', refund_time = NOW(), version = version + 1, update_time = NOW() "
            + "WHERE refund_no = #{refundNo} AND status = 'APPROVED'")
    int refundIfApproved(@Param("refundNo") String refundNo);

    /** 驳回：只允许 APPLIED → REJECTED，同时写入商家备注 */
    @Update("UPDATE refund_order SET status = 'REJECTED', remark = #{remark}, version = version + 1, update_time = NOW() "
            + "WHERE refund_no = #{refundNo} AND status = 'APPLIED'")
    int rejectIfApplied(@Param("refundNo") String refundNo, @Param("remark") String remark);

    /**
     * 把这一笔退款累加到订单的已退金额上。
     *
     * <p>公式交给数据库而不是应用层：{@code refunded_amount = refunded_amount + ?} 是原子读改写，
     * 两张退款单并发审批时不会互相覆盖。应用层「查出来 + 1 再写回」会丢掉其中一笔，
     * 表现为「退了两笔，订单只记得一笔」—— 而账本上丢的钱是最难查回来的那种错。
     */
    @Update("UPDATE trade_order SET refunded_amount = refunded_amount + #{delta}, "
            + "version = version + 1, update_time = NOW() WHERE order_no = #{orderNo}")
    int accumulateOrderRefunded(@Param("orderNo") String orderNo, @Param("delta") int delta);

    /**
     * 商品钱退光了才把订单置 REFUNDED。
     *
     * <p>WHERE 里带的是「已退金额 = 商品净额」这个<b>结果条件</b>而不是「本次退的是最后一行」这种过程条件：
     * 过程条件在并发下不可靠，结果条件不会骗人。部分退款时这里命中 0 行是<b>正常</b>的，
     * 订单保持原状态，调用方不因此报错（与整单退的 markRefunded 语义不同）。
     */
    @Update("UPDATE trade_order SET status = 'REFUNDED', version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status IN ('PAID', 'SHIPPED', 'COMPLETED') "
            + "AND refunded_amount >= total_amount - discount_amount")
    int markOrderRefundedIfFullyRefunded(@Param("orderNo") String orderNo);
}
