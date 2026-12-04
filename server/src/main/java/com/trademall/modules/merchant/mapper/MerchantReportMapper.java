package com.trademall.modules.merchant.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 商家统计报表的只读查询。
 *
 * <p><b>口径（三句话，改之前先想清楚）</b>：
 * <ol>
 *   <li><b>营业额只算实付</b>：求和的是 {@code pay_amount}（应付 = 商品总额 − 券 + 运费），
 *       不是 {@code total_amount}。用商品总额会把券和运费一起虚增；</li>
 *   <li><b>未支付订单一行都不算</b>：过滤器是 {@code pay_time IS NOT NULL} 的区间条件
 *       （{@code status <> 'PENDING_PAY'} 只是同义加固）。待支付订单的 pay_amount 是个"还没发生的钱"，
 *       算进营业额等于把购物车当成收入；</li>
 *   <li><b>退款单独一列，不偷偷扣掉</b>：营业额报的是 {@code SUM(pay_amount)}，退款报的是
 *       {@code SUM(refunded_amount)}。两个数字都要能看见 —— 只给一个"净额"的话，
 *       商家永远答不上"这个月卖了多少钱"和"退回去多少钱"分别是多少。</li>
 * </ol>
 *
 * <p><b>按天分组用 {@code pay_time}，不是 {@code create_time}</b>：
 * 「昨天下单、今天付款」在按创建时间分组时会被算进昨天，而那笔钱是今天才收到的；
 * 反过来「今天下单、明天付款」会凭空出现在一个已经过去的日期上。
 * 报表回答的是"钱什么时候到账"，所以分组的锚点只能是支付时间。
 *
 * <p><b>时区</b>：{@code pay_time} 是 {@code DATETIME}（无时区），由 MySQL 的 {@code NOW()}
 * 或应用的 {@code LocalDateTime.now()} 写入，两者都取<b>服务器本地时区</b>；
 * 本类的时间边界也由 Java 侧 {@code LocalDate.now()} 算好后以字面量传入，因此
 * {@code DATE(pay_time)} 的分组与 Java 侧算出的区间<b>用的是同一个时区</b>，不会出现「零点前后差一天」。
 * 注意这是单时区部署的前提：若将来应用与数据库分处不同时区，{@code DATE()} 会跟着 MySQL 会话时区走，
 * 那时必须先统一 {@code time_zone}，否则本类的分组会静默偏一天。
 *
 * <p><b>为什么手写 SQL 而不是走 MyBatis-Plus 的 Wrapper</b>：这三条都是聚合
 * （{@code SUM}/{@code GROUP BY}/{@code JOIN}），Wrapper 表达不了聚合列，硬拼字符串反而更难读。
 * 代价是<b>逻辑删除要自己写</b>：{@code deleted = 0} 不会像 Wrapper 那样自动追加。
 *
 * <p><b>为什么返回 {@code Map} 而不是实体</b>：结果集是"几列聚合值"，没有对应的表。
 * 转成 {@code Map} 之后由 {@code MerchantReportService} 负责转成定型的 VO ——
 * SQL 只管取数，单位与形状由服务层决定。
 */
@Mapper
public interface MerchantReportMapper {

    /**
     * 总览：营业额、退款额、订单数。
     *
     * <p>时间窗口是<b>左闭右开</b> {@code [start, end)}：用 {@code >= start AND < end}
     * 而不是 {@code BETWEEN}，这样「今天」的区间天然是 [今天 00:00, 明天 00:00)，
     * 不会把 23:59:59.500 之后的那半秒漏掉，也不会把明天的第一条算进来。
     */
    @Select("SELECT COALESCE(SUM(pay_amount), 0) AS paidAmount, "
            + "COALESCE(SUM(refunded_amount), 0) AS refundAmount, "
            + "COUNT(*) AS orderCount "
            + "FROM trade_order "
            + "WHERE merchant_id = #{merchantId} AND deleted = 0 "
            + "AND pay_time >= #{start} AND pay_time < #{end} "
            + "AND status <> 'PENDING_PAY'")
    Map<String, Object> overview(@Param("merchantId") Long merchantId,
                                 @Param("start") LocalDateTime start,
                                 @Param("end") LocalDateTime end);

    /**
     * 销量 Top N（按件数倒序）。
     *
     * <p>金额口径是 {@code item_amount − discount_amount}：这一行<b>真正付掉</b>的商品钱。
     * 用 {@code item_amount} 会把优惠券抵掉的部分算成收入，商家按这个数结算会多给钱。
     *
     * <p><b>这里不减退款</b>（退款额在 overview 里单独一列）：逐行减退款要把 refund_item 再聚合一层，
     * 而"卖了 100 件、退了 3 件"与"卖了 97 件"是两个不同的事实，混在一起之后
     * 就再也看不出这个 SKU 的真实退货率。
     *
     * <p>商品用 {@code LEFT JOIN}：商品被商家删掉之后，历史销量仍然要出现在报表里，
     * 否则"这个月卖了 500 件"会因为一次下架而缩水。删掉的商品标题回退成「(已下架)」。
     */
    @Select("SELECT i.product_id AS productId, "
            + "COALESCE(MAX(p.title), '') AS title, "
            + "SUM(i.quantity) AS quantity, "
            + "SUM(i.item_amount - i.discount_amount) AS amount "
            + "FROM trade_order_item i "
            + "JOIN trade_order o ON o.order_no = i.order_no "
            + "LEFT JOIN product p ON p.id = i.product_id AND p.deleted = 0 "
            + "WHERE o.merchant_id = #{merchantId} AND o.deleted = 0 "
            + "AND o.pay_time >= #{start} AND o.pay_time < #{end} "
            + "AND o.status <> 'PENDING_PAY' "
            + "GROUP BY i.product_id "
            + "ORDER BY SUM(i.quantity) DESC, i.product_id ASC "
            + "LIMIT #{limit}")
    List<Map<String, Object>> topProducts(@Param("merchantId") Long merchantId,
                                          @Param("start") LocalDateTime start,
                                          @Param("end") LocalDateTime end,
                                          @Param("limit") int limit);

    /**
     * 按天的时间序列（前端画折线用）。
     *
     * <p>{@code DATE(pay_time)} 见类注释：分组的锚点是支付时间，不是创建时间。
     * 没有成交的那一天<b>不会出现在结果里</b>（SQL 造不出空行），补零由服务层做 ——
     * 前端画折线需要连续的 X 轴，缺一天会让折线把两段不相邻的日期连成一条直线。
     */
    @Select("SELECT DATE(pay_time) AS day, "
            + "COALESCE(SUM(pay_amount), 0) AS paidAmount, "
            + "COALESCE(SUM(refunded_amount), 0) AS refundAmount, "
            + "COUNT(*) AS orderCount "
            + "FROM trade_order "
            + "WHERE merchant_id = #{merchantId} AND deleted = 0 "
            + "AND pay_time >= #{start} AND pay_time < #{end} "
            + "AND status <> 'PENDING_PAY' "
            + "GROUP BY DATE(pay_time) "
            + "ORDER BY DATE(pay_time) ASC")
    // Map 的键名按 @Select 里的 AS 别名映射。day 用 DATE(pay_time) AS day 显式起别名，
    // 而不是让 MySQL 用表达式当列名：那样键名会随驱动/连接参数漂移，服务层取不到值就成了静默的 0
    List<Map<String, Object>> daily(@Param("merchantId") Long merchantId,
                                    @Param("start") LocalDateTime start,
                                    @Param("end") LocalDateTime end);
}
