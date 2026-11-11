package com.trademall.modules.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.trade.entity.TradeOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 普通订单。所有状态流转都用<b>条件 UPDATE</b>，不用「先查再写」：
 * 支付、用户取消、超时关单三件事可能同一毫秒发生，只有 WHERE 里的状态条件能把它们串起来。
 */
@Mapper
public interface TradeOrderMapper extends BaseMapper<TradeOrder> {

    /** 支付：只允许 PENDING_PAY → PAID。返回 0 行说明这一瞬间订单已被取消或被超时关单抢占 */
    @Update("UPDATE trade_order SET status = 'PAID', pay_trade_no = #{tradeNo}, pay_time = NOW(), "
            + "version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status = 'PENDING_PAY'")
    int payIfPending(@Param("orderNo") String orderNo, @Param("tradeNo") String tradeNo);

    /** 用户取消：只允许 PENDING_PAY → CANCELLED */
    @Update("UPDATE trade_order SET status = 'CANCELLED', cancel_time = NOW(), cancel_reason = 'CANCELLED', "
            + "version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status = 'PENDING_PAY'")
    int cancelIfPending(@Param("orderNo") String orderNo);

    /** 超时关单：只允许 PENDING_PAY → TIMEOUT —— 已支付 / 已取消的订单绝不会被这条 SQL 碰到 */
    @Update("UPDATE trade_order SET status = 'TIMEOUT', cancel_time = NOW(), cancel_reason = 'TIMEOUT', "
            + "version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status = 'PENDING_PAY'")
    int timeoutIfPending(@Param("orderNo") String orderNo);

    /** 发货：只允许 PAID → SHIPPED。返回 0 行说明订单不是「已支付未发货」，由调用方抛错 */
    @Update("UPDATE trade_order SET status = 'SHIPPED', ship_time = NOW(), "
            + "version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status = 'PAID'")
    int shipIfPaid(@Param("orderNo") String orderNo);

    /** 确认收货：只允许 SHIPPED → COMPLETED —— 没发货的订单不可能被确认收货 */
    @Update("UPDATE trade_order SET status = 'COMPLETED', finish_time = NOW(), "
            + "version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status = 'SHIPPED'")
    int confirmIfShipped(@Param("orderNo") String orderNo);

    /**
     * 退款完成：把订单置成 REFUNDED。
     * WHERE 里带上可退状态：订单如果在审批过程中被改成别的状态（正常流程下不会），这里就命中 0 行，
     * 由调用方抛错回滚，而不是把状态硬改成一个语义上讲不通的值。
     */
    @Update("UPDATE trade_order SET status = 'REFUNDED', version = version + 1, update_time = NOW() "
            + "WHERE order_no = #{orderNo} AND status IN ('PAID', 'SHIPPED', 'COMPLETED')")
    int markRefunded(@Param("orderNo") String orderNo);
}
