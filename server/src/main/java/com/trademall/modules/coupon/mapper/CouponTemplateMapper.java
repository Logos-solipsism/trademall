package com.trademall.modules.coupon.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.coupon.entity.CouponTemplate;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 优惠券模板。发放在这里是<b>一条带条件的 UPDATE</b>，不是「先查再写」。
 *
 * <p>WHERE 里的三个条件是发券全部不变量：{@code issued_count < total_count}（不超发）、
 * {@code status = 1}（停发的券不再新增）、{@code NOW() BETWEEN start_time AND end_time}（有效期以库为准）。
 * 返回 1 行才算领到，返回 0 行由调用方翻译成人话 —— 并发下这是唯一可信的判据，
 * 因为「读到的剩余张数」在十个并发请求之间没有任何意义。
 *
 * <p>同时把 {@code issued_count} 自增和有效期判断放在同一条 SQL 里，是为了避免两段式校验：
 * 先查"还有 1 张"再 UPDATE，中间别人就能把它领走。
 */
@Mapper
public interface CouponTemplateMapper extends BaseMapper<CouponTemplate> {

    /**
     * 占用一张发放额度（原子）。返回 0 行说明这一瞬间：已发完 / 已停发 / 不在有效期。
     *
     * @return 1 = 额度占用成功，可以继续插 user_coupon；0 = 没占到，必须放弃
     */
    @Update("UPDATE coupon_template SET issued_count = issued_count + 1, update_time = NOW() "
            + "WHERE id = #{templateId} AND issued_count < total_count AND status = 1 "
            + "AND NOW() BETWEEN start_time AND end_time AND deleted = 0")
    int tryIncreaseIssuedCount(@Param("templateId") Long templateId);

    /** 领券失败时把额度还回去（插入 user_coupon 失败 / 超过每人限领）：只还自己刚占的那一张，不设上限 */
    @Update("UPDATE coupon_template SET issued_count = issued_count - 1, update_time = NOW() "
            + "WHERE id = #{templateId} AND issued_count > 0 AND deleted = 0")
    int releaseIssuedCount(@Param("templateId") Long templateId);
}
