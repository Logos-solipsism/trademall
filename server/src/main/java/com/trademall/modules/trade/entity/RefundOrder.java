package com.trademall.modules.trade.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部分退款单：一张订单可以有多张退款单（先退一件，过两天再退另一件）。
 *
 * <p>与 {@link AfterSale}（整单退）刻意分成两张表，而不是给 after_sale 加个"部分"标记：
 * after_sale 上有 {@code uk_order_no} 唯一索引，它是「同一笔钱不会被打两次」的数据库兜底；
 * 部分退款天然一单多张，一旦为了兼容把这条索引拆掉，老整单退路径的保护同时消失。
 * 两张表各自的不变量都完整，读代码的人不用猜"这一行是哪种退款"。
 *
 * <p>金额分三列记（口径见 {@code RefundAmountCalculator}）：
 * {@code amount = goodsAmount + freightAmount}，三列互相独立、可分别对账。
 *
 * <p>状态机与 after_sale 一致：APPLIED → APPROVED → REFUNDED，REJECTED 是终态。
 * 被拒后<b>不退换</b> {@code refunded_quantity} 的占位 —— 驳回那一刻就放回去了，
 * 否则一次驳回会让这几件货永远退不掉。
 */
@Data
@TableName("refund_order")
public class RefundOrder {

    public static final String STATUS_APPLIED = "APPLIED";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_REFUNDED = "REFUNDED";

    /** 退款原因的展示上限，与 reason VARCHAR(200) 对齐 */
    public static final int REASON_MAX_LENGTH = 200;

    /** 商家备注的展示上限，与 remark VARCHAR(200) 对齐 */
    public static final int REMARK_MAX_LENGTH = 200;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String refundNo;

    private String orderNo;

    private Long userId;

    /** 订单所属商家快照：申请时抄订单的 merchant_id，审批时以订单为准 */
    private Long merchantId;

    /** 退款总额（分）= goods_amount + freight_amount */
    private Integer amount;

    /** 退的商品钱（分）：Σ 各行按分摊后退回的钱，不含运费 */
    private Integer goodsAmount;

    /** 退的运费（分）：只有「整单退完且订单未发货」才 > 0，其余情况恒为 0 */
    private Integer freightAmount;

    private String reason;

    private String status;

    private String remark;

    private LocalDateTime refundTime;

    private Integer version;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
