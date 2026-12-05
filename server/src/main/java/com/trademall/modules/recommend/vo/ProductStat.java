package com.trademall.modules.recommend.vo;

import lombok.Data;

/**
 * 候选商品的一行统计（<b>离线计算用</b>，不是对外返回体）。
 *
 * <p>{@code sales} 是该商品的历史销量（件数），由 {@code trade_order_item.quantity} 聚合而来，
 * 口径为「已成交状态」的订单，与商家报表的 {@code topProducts} 一致 —— 两处口径必须一样，
 * 否则「推荐页卖得最好的」和「报表里卖得最好的」会是两件商品，解释不清。
 *
 * <p>{@code ratingAvg} 是商品表上的冗余聚合（分 × 10 的整数），这里<b>不重新聚合评价表</b>：
 * 排序只需要一个相对值，而每次推荐任务去扫全量 product_review 是纯粹的浪费。
 */
@Data
public class ProductStat {

    private Long productId;

    private Long categoryId;

    /** 评分均值 × 10（4.7 分存 47），0 表示暂无评价 */
    private Integer ratingAvg;

    /** 历史销量（件）：无销量时为 0，不会是 null */
    private Long sales;
}
