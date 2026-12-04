package com.trademall.modules.category.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.category.entity.ProductCategory;
import org.apache.ibatis.annotations.Mapper;

/**
 * 商品类目。
 *
 * <p>刻意没有自定义 SQL：类目树是「一次查库 + 内存组树」（见 {@code CategoryService#tree()}），
 * 子类目筛选是「一次 IN 查询」—— 两者都是一条 {@code selectList}，不需要递归 CTE，
 * 也不需要为它写手写 SQL。三个层级的数据量（百级）远没到需要让数据库做递归的程度，
 * 而让数据库递归的代价是这段逻辑无法在纯单测里断言。
 */
@Mapper
public interface ProductCategoryMapper extends BaseMapper<ProductCategory> {
}
