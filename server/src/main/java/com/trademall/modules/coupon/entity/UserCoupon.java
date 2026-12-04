package com.trademall.modules.coupon.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户券（券实例）。
 *
 * <p>状态机只有三条边，都在 {@code UserCouponMapper} 里以条件 UPDATE 实现：
 * <pre>
 *   UNUSED --(下单，锁定)--> LOCKED --(支付，核销)--> USED
 *                              |
 *                              +--(用户取消 / 超时关单，退回)--> UNUSED
 * </pre>
 *
 * <p>为什么下单时是 LOCKED 而不是直接用掉：支付与超时关单可能同时发生，
 * 只有「先锁住、支付成功才核销」才能保证关单时券一定退得回去；
 * 如果下单就核销，关单退券时没有任何条件能证明「这张券确实是这一单用掉的」。
 *
 * <p><b>expire_time 是领取时从模板抄下来的副本</b>，不是每次回查模板：
 * 模板之后被改有效期（延期或提前结束），不能反过来改变已经发到用户手里的券 —— 券是用户资产。
 */
@Data
@TableName("user_coupon")
public class UserCoupon {

    public static final String STATUS_UNUSED = "UNUSED";
    public static final String STATUS_LOCKED = "LOCKED";
    public static final String STATUS_USED = "USED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long templateId;

    private Long userId;

    /** 本模板下的第几张（0 起）：与 template_id 组成唯一索引，兜底每人限领 */
    private Integer seq;

    private String status;

    /** 锁定 / 核销它的订单号；退回时清空，券才能被下一单复用 */
    private String orderNo;

    private LocalDateTime useTime;

    private LocalDateTime expireTime;

    private Integer version;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
