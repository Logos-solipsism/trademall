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

    /** 包邮门槛（分）：商品总额满 99 元免运费 */
    public static final int FREE_FREIGHT_THRESHOLD = 9900;

    /** 固定运费（分）：未满包邮门槛时收 10 元 */
    public static final int FIXED_FREIGHT = 1000;

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 对外暴露的业务主键 */
    private String orderNo;

    private Long userId;

    /** 订单所属商家：一单只属于一个店铺，退款审批权限按它判定 */
    private Long merchantId;

    /** 商品总额（分）= Σ(SKU 单价 × 数量) */
    private Integer totalAmount;

    /**
     * 应付金额（分）= total_amount − discount_amount + freight_amount。
     *
     * <p>三个数各自独立可查，而不是只存实付一个数字：退款要按明细口径算、对账要能指出是哪一块错。
     * 无券且免运费的老订单里，pay_amount 仍然恒等于商品总额（freight 与 discount 都是 0）。
     */
    private Integer payAmount;

    /**
     * 优惠总额（分）：本单券抵扣合计，恒等于各行 {@code discount_amount} 之和。
     *
     * <p>单独存一列而不是「用 total − pay 算出来」：这两个数一个来自商品、一个来自券，
     * 算出来的差额只能证明减法没错，证明不了「券是否真的抵扣了这么多」。
     * 对账时三个数（总额 / 优惠 / 实付）互相独立地可查，错一个立刻就能看出来是哪一个错。
     */
    private Integer discountAmount;

    /**
     * 运费（分）：商品总额（total_amount，不含运费）满 {@link #FREE_FREIGHT_THRESHOLD} 免运费，
     * 否则收 {@link #FIXED_FREIGHT}。
     *
     * <p><b>运费不参与优惠券</b>：券只抵商品金额，discount_amount 不含运费。
     * 否则「满 99 减 10」会变成「运费也抵了」，等于把配送费偷偷送出去。
     *
     * <p>为什么阈值判断用商品总额而不是实付：用实付判定等于「用券把订单压到线下再收一次运费」，
     * 用户领券反而被倒扣一笔，没人能解释得清。
     */
    private Integer freightAmount;

    /**
     * 已退金额（分，累加）：部分退款审批通过时由条件 UPDATE 累加。
     *
     * <p>单独存一列而不是「把已退的明细加起来算」：退款单可能还在 APPLIED（没打款），
     * 明细上的钱只是申请；这个数只在<b>真的打款那一刻</b>加，是「钱已经出去了多少」的唯一事实。
     * 它等于 {@code total_amount − discount_amount} 时，订单被视为「商品钱退完了」。
     */
    private Integer refundedAmount;

    /**
     * 本单锁定的用户券 ID；<b>null 表示无券订单</b>。
     *
     * <p>这个 null 是整个无券路径的分水岭：下单时它决定要不要算分摊、支付时决定要不要核销、
     * 关单时决定要不要退券。老订单（本列不存在时建的）读出来也是 null，行为与改动前完全一致。
     */
    private Long userCouponId;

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

    /**
     * 快递公司：与 {@link #trackingNo} <b>成对</b>存在，两者都是空串表示「自送 / 无需物流」。
     *
     * <p>为什么用空串而不是 NULL 表示「没填」：这一对字段的校验规则是「要么都填、要么都不填」，
     * 若允许 NULL，代码里就要同时处理 NULL 与 '' 两种「空」，校验会从两个分支退化到三个分支，
     * 而多出来的那个分支没有任何业务含义，只会给漏校验留一个口子。
     *
     * <p>为什么快递信息落在订单上、轨迹落在明细表上：一单只发货一次，快递公司+运单号是
     * <b>这次发货</b>的属性；轨迹是这次发货之后的一串事件，一天可能追加好几条。
     */
    private String expressCompany;

    /** 运单号：与 {@link #expressCompany} 成对，见上面的注释 */
    private String trackingNo;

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
