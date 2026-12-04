package com.trademall.modules.trade.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 退款明细：退的是哪一行、退几件、这一行退多少钱。
 *
 * <p>件数与金额分开落库，谁也推不出谁：单价 × 件数是<b>原价</b>口径，而退款要退的是分摊之后的钱；
 * 反过来「金额 ÷ 单价」在有优惠时除不尽。两个数都是事实，写下来才能事后对账。
 *
 * <p>没有 deleted / version：与 {@link TradeOrderItem} 一样是不可变快照，
 * 状态挂在 {@link RefundOrder} 上，改状态的也是退款单。
 */
@Data
@TableName("refund_item")
public class RefundItem {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String refundNo;

    /** 所属订单号（冗余一列）：按订单统计已退金额时不必回 join 退款单 */
    private String orderNo;

    /** trade_order_item.id：退的是哪一行 */
    private Long orderItemId;

    /** 规格 ID 快照：审核通过要回补库存时按它定位 */
    private Long skuId;

    /** 本次退几件 */
    private Integer quantity;

    /** 本行本次退回的钱（分）：按分摊后的实付口径算，已含该行的运费份额（见 RefundAmountCalculator） */
    private Integer amount;

    private LocalDateTime createTime;
}
