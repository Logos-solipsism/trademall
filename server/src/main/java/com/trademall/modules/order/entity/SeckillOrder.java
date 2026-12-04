package com.trademall.modules.order.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 抢购订单。
 *
 * <p><b>本表与优惠券没有任何关系，这是刻意的商业规则而不是技术妥协</b>：
 * 抢购价（flash_price）已经是平台补贴后的价格，再叠一张券等于双重补贴 ——
 * 同一件商品被贴两次钱。所以秒杀订单的 <b>实付恒等于成交价</b>：
 * <pre>
 *   pay_amount == total_amount == flash_price，discount_amount 恒为 0
 * </pre>
 *
 * <p>这条规则在本类里表现为「<b>没有 user_coupon_id、没有 discount_amount 两个字段</b>」——
 * 不是忘了加，而是加不上：字段不存在，任何优惠券逻辑都无处附着。
 * 谁要往秒杀链路上挂券，必须先改这张表，而那一步在评审时是躲不掉的。
 *
 * <p>普通订单（{@code trade_order}）才有优惠券，两条业务线的金额模型因此不同：
 * 普通订单是 total − discount，秒杀订单是「一个数既是总额也是实付」。
 * 不要为了"统一金额模型"把它们合并 —— 合并之后要么秒杀被迫接受一个恒为 0 的优惠字段，
 * 要么普通订单丢掉分摊明细，两边都不划算。
 */
@Data
@TableName("seckill_order")
public class SeckillOrder {

    public static final String STATUS_PENDING_PAY = "PENDING_PAY";
    public static final String STATUS_PAID = "PAID";
    public static final String STATUS_CANCELLED = "CANCELLED";
    public static final String STATUS_TIMEOUT = "TIMEOUT";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String orderNo;

    private Long userId;

    private Long activityId;

    private Long productId;

    private Integer flashPrice;

    private String status;

    private String payTradeNo;

    private LocalDateTime payTime;

    private LocalDateTime cancelTime;

    private String cancelReason;

    /** 乐观锁版本号：支付回调与超时关单并发时，只有一个能更新成功 */
    private Integer version;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
