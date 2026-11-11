package com.trademall.modules.trade.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 普通交易订单（从购物车结算生成，一单可含多个 SKU）。
 *
 * <p>与 {@code seckill_order} 是两条业务线，刻意不合并成一张表：
 * 抢购订单是「一人一单、SPU 维度、Redis 预扣」，普通订单是「多 SKU、购物车快照、直接扣库」，
 * 合并只会让两张表的唯一索引与状态语义互相打架。
 *
 * <p>收货信息是<b>快照</b>：下单时从 user_address 抄一份到本表。地址之后被改或删，
 * 历史订单必须保持下单当时的样子 —— 否则买家改一次地址，所有历史订单的收货信息都跟着变。
 */
@Data
@TableName("trade_order")
public class TradeOrder {

    public static final String STATUS_PENDING_PAY = "PENDING_PAY";
    public static final String STATUS_PAID = "PAID";
    public static final String STATUS_SHIPPED = "SHIPPED";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    public static final String STATUS_TIMEOUT = "TIMEOUT";
    public static final String STATUS_REFUNDED = "REFUNDED";

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 对外暴露的业务主键 */
    private String orderNo;

    private Long userId;

    /** 订单所属商家：一单只属于一个店铺，退款审批权限按它判定 */
    private Long merchantId;

    /** 商品总额（分）= Σ(SKU 单价 × 数量) */
    private Integer totalAmount;

    /** 应付金额（分）：本期不接优惠券与运费，恒等于商品总额 */
    private Integer payAmount;

    private String status;

    private String receiverName;

    private String receiverPhone;

    private String province;

    private String city;

    private String district;

    private String detail;

    private String payTradeNo;

    private LocalDateTime payTime;

    /** 发货时间（PAID → SHIPPED 的那一次条件 UPDATE 写入） */
    private LocalDateTime shipTime;

    /** 确认收货（交易完成）时间（SHIPPED → COMPLETED） */
    private LocalDateTime finishTime;

    private LocalDateTime cancelTime;

    /** TIMEOUT / CANCELLED */
    private String cancelReason;

    private Integer version;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
