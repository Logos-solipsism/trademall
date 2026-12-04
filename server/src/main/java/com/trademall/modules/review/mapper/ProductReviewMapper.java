package com.trademall.modules.review.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.review.entity.ProductReview;
import org.apache.ibatis.annotations.Mapper;

/**
 * 商品评价。
 *
 * <p>没有自定义 SQL：唯一性由 {@code uk_order_item} 唯一索引兜底（插入抛
 * {@code DuplicateKeyException}），分页由 Wrapper 的 {@code last("limit ... offset ...")} 完成，
 * 聚合由 {@code ProductMapper#applyRatingDelta} 完成。这一层只留「读」与「插入一条」的入口，
 * 与评价「只能新增、不可变」的边界对齐。
 */
@Mapper
public interface ProductReviewMapper extends BaseMapper<ProductReview> {
}
