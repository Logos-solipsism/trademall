package com.trademall.modules.coupon.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.coupon.entity.UserCoupon;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 用户券实例。每一次状态流转都是条件 UPDATE，靠影响行数判断胜负：
 * 支付回调重放、超时关单与用户取消同时到达时，只有真正改动了那一行的一方才能继续做副作用。
 *
 * <p>{@code WHERE} 里一律带 {@code user_id}：券是用户资产，只凭券 ID 就能改别人的券是严重越权
 * （与购物车、地址的写法保持一致）。
 */
@Mapper
public interface UserCouponMapper extends BaseMapper<UserCoupon> {

    /**
     * 下单锁定：UNUSED → LOCKED。
     *
     * <p>{@code WHERE} 里带齐「归属 + 未使用 + 未过期 + 不是这一单已经锁过」四个条件，
     * 所以「同一张券被两个并发下单同时用掉」在数据库这一层就被排除：
     * 后到的那次拿到 0 行，由调用方抛「优惠券不可用」。
     */
    @Update("UPDATE user_coupon SET status = 'LOCKED', order_no = #{orderNo}, "
            + "version = version + 1, update_time = NOW() "
            + "WHERE id = #{couponId} AND user_id = #{userId} AND status = 'UNUSED' "
            + "AND expire_time > NOW() AND deleted = 0")
    int lockIfUnused(@Param("couponId") Long couponId, @Param("userId") Long userId,
                     @Param("orderNo") String orderNo);

    /**
     * 支付核销：LOCKED → USED，且必须还是<b>同一张订单</b>锁的那一次。
     *
     * <p>带上 {@code order_no} 是因为一张券的锁定可能已经过期释放、又被别的订单锁走了：
     * 只按 status 判断会让这笔支付核销掉别单的券。
     */
    @Update("UPDATE user_coupon SET status = 'USED', use_time = NOW(), "
            + "version = version + 1, update_time = NOW() "
            + "WHERE id = #{couponId} AND user_id = #{userId} AND status = 'LOCKED' "
            + "AND order_no = #{orderNo} AND deleted = 0")
    int markUsedIfLocked(@Param("couponId") Long couponId, @Param("userId") Long userId,
                         @Param("orderNo") String orderNo);

    /**
     * 取消 / 超时关单退券：LOCKED → UNUSED，并清掉 order_no。
     *
     * <p>只有 LOCKED 能退回：已核销（USED）的券不能因为关单而复活 ——
     * 那意味着同一张券可以付两次款。清空 order_no 是为了让券能重新参与下一单，
     * 而不是留着一个已经作废的订单号。
     */
    @Update("UPDATE user_coupon SET status = 'UNUSED', order_no = NULL, "
            + "version = version + 1, update_time = NOW() "
            + "WHERE id = #{couponId} AND user_id = #{userId} AND status = 'LOCKED' "
            + "AND order_no = #{orderNo} AND deleted = 0")
    int releaseIfLocked(@Param("couponId") Long couponId, @Param("userId") Long userId,
                        @Param("orderNo") String orderNo);
}
