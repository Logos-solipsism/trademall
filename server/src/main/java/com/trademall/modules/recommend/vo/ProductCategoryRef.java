package com.trademall.modules.recommend.vo;

import lombok.Data;

/**
 * 「商品 → 类目」的一行映射（离线计算用）。
 *
 * <p>推荐的第一步是把用户的信号商品翻译成类目偏好，所以只需要这两列；
 * 单独一个类型而不是复用 {@link ProductStat}，是为了让「没有销量/评分」这件事
 * 在类型上就不存在 —— 复用会让调用方分不清 null 是「没查」还是「查了是 0」。
 */
@Data
public class ProductCategoryRef {

    private Long productId;

    private Long categoryId;
}
