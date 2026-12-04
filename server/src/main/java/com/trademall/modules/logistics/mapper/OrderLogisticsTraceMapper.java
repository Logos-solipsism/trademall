package com.trademall.modules.logistics.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.logistics.entity.OrderLogisticsTrace;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/**
 * 物流轨迹。只有「插入一条」与「按订单读」两种操作 —— 轨迹不可变，没有 update / delete 的入口。
 */
@Mapper
public interface OrderLogisticsTraceMapper extends BaseMapper<OrderLogisticsTrace> {

    /**
     * 追加一条轨迹，<b>并把「订单必须已发货」写成同一条语句里的条件</b>。
     *
     * <p>为什么不是「先 select 查状态、判断通过再 insert」：那是典型的先查后改 ——
     * 查与写之间订单可能正好被退款单改成 REFUNDED（发货后退款是合法路径），
     * 于是「一条没发货的订单被写进了物流轨迹」。这类错不会报任何异常，只会让轨迹列表
     * 与订单状态互相矛盾，而且发现时已经无从判断是谁写的。
     *
     * <p>{@code INSERT ... SELECT ... WHERE} 让数据库自己在插入的那一刻判断状态：
     * 订单不满足条件时 SELECT 返回 0 行，于是<b>一行都不会插入</b>，影响行数就是答案。
     * 这与项目里「条件 UPDATE + 影响行数判断」是同一套写法，只是把它推广到了插入。
     *
     * <p>{@code deleted = 0} 必须手写：这是自定义 SQL，MyBatis-Plus 的 {@code @TableLogic}
     * 只对 Wrapper / selectById 那类方法生效（同 {@code ProductMapper#applyRatingDelta}）。
     *
     * @return 1 表示追加成功；0 表示订单不存在、已删除，或状态不是 SHIPPED / COMPLETED
     */
    @Insert("INSERT INTO order_logistics_trace (order_no, trace_time, status_desc, location, create_time) "
            + "SELECT #{orderNo}, #{traceTime}, #{statusDesc}, #{location}, NOW() "
            + "FROM trade_order "
            + "WHERE order_no = #{orderNo} AND deleted = 0 AND status IN ('SHIPPED', 'COMPLETED')")
    int insertIfShipped(@Param("orderNo") String orderNo,
                        @Param("traceTime") LocalDateTime traceTime,
                        @Param("statusDesc") String statusDesc,
                        @Param("location") String location);
}
