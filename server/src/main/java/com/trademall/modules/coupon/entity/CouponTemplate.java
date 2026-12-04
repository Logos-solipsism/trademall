package com.trademall.modules.coupon.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 优惠券模板（满减券）。金额一律「分」存整数，与全项目口径一致。
 *
 * <p><b>只做满减、不做叠加</b>：一旦允许叠加，「这一单的优惠怎么摊到每一行商品」就从一条公式
 * 变成一道分配题，而 {@code trade_order_item.discount_amount} 的每一分都要对得上账。
 * 券类型（折扣 / 品类）同理：折扣券的单行优惠依赖先算谁后算谁，满减券没有这个顺序问题。
 *
 * <p><b>issued_count 是唯一的总量口径</b>，且只能由 {@code CouponTemplateMapper#tryIncreaseIssuedCount}
 * 的条件 UPDATE 自增。应用层读出来加一再写回，在并发下会直接超发：
 * 十个请求同时读到 9、同时写回 10，十张券就都发出去了。
 */
@Data
@TableName("coupon_template")
public class CouponTemplate {

    /** 可领取（存量券不受影响，它们各自带着领取时抄下来的有效期） */
    public static final Integer STATUS_AVAILABLE = 1;

    /** 停止发放：只是不再发新券，已发出的券照常可用 */
    public static final Integer STATUS_STOPPED = 0;

    /** 券名展示上限，与 title VARCHAR(60) 对齐 */
    public static final int TITLE_MAX_LENGTH = 60;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String title;

    /** 发行商家：null = 平台券（全场可用），非 null 时只能抵扣该店订单 */
    private Long merchantId;

    /** 面额（分）：满 X 减 Y 里的 Y */
    private Integer discountAmount;

    /** 使用门槛（分）：满 X 减 Y 里的 X，0 表示无门槛 */
    private Integer thresholdAmount;

    private Integer totalCount;

    /** 已领数量：并发安全的关键字段，见类注释 */
    private Integer issuedCount;

    private Integer limitPerUser;

    private LocalDateTime startTime;

    private LocalDateTime endTime;

    private Integer status;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
