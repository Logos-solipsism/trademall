package com.trademall.modules.recommend.vo;

import lombok.Data;

/**
 * 在线侧拼装用的商品精简视图（<b>只读、只用于拼响应</b>）。
 *
 * <p>为什么不直接用 {@code Product} 实体：推荐接口对外的字段是定死的几个
 * （标题 / 价格 / 色块 / 是否可购买），用实体接结果会把 {@code merchant_id}、
 * {@code rating_sum} 这类内部列一起捞进内存，还会让「响应体加了字段」和「实体加了字段」
 * 这两件事绑在一起。定型的 VO 让接口契约不受表结构演化的影响。
 */
@Data
public class RecommendProduct {

    private Long id;

    private String title;

    /** 原价（分）：金额一律整数，前端自己决定怎么显示 */
    private Integer originPrice;

    private String coverColor;

    /** 1 上架 / 0 下架：下架商品仍然返回，但标成不可购买 */
    private Integer status;

    private Long categoryId;

    /** 评分均值 × 10（4.7 分存 47），0 表示暂无评价 */
    private Integer ratingAvg;
}
