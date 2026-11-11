package com.trademall.modules.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.trade.entity.AfterSale;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 售后退款单。审批链路是 APPLIED → APPROVED → REFUNDED 两条条件 UPDATE，
 * 两条都在同一个事务里：并发审批时只有先命中 APPLIED 的那一次能继续往下走，
 * 后来者拿到 0 行，直接抛「退款单状态已变化」—— 不会出现同一笔钱被打两次款。
 */
@Mapper
public interface AfterSaleMapper extends BaseMapper<AfterSale> {

    /** 审批通过第一步：APPLIED → APPROVED */
    @Update("UPDATE after_sale SET status = 'APPROVED', version = version + 1, update_time = NOW() "
            + "WHERE after_sale_no = #{afterSaleNo} AND status = 'APPLIED'")
    int approveIfApplied(@Param("afterSaleNo") String afterSaleNo);

    /** 审批通过第二步（同一事务）：APPROVED → REFUNDED，写打款时间 */
    @Update("UPDATE after_sale SET status = 'REFUNDED', refund_time = NOW(), version = version + 1, update_time = NOW() "
            + "WHERE after_sale_no = #{afterSaleNo} AND status = 'APPROVED'")
    int refundIfApproved(@Param("afterSaleNo") String afterSaleNo);

    /** 驳回：只允许 APPLIED → REJECTED，同时写入商家备注 */
    @Update("UPDATE after_sale SET status = 'REJECTED', remark = #{remark}, version = version + 1, update_time = NOW() "
            + "WHERE after_sale_no = #{afterSaleNo} AND status = 'APPLIED'")
    int rejectIfApplied(@Param("afterSaleNo") String afterSaleNo, @Param("remark") String remark);
}
