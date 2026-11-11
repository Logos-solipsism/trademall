package com.trademall.modules.sku.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.sku.entity.ProductSku;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ProductSkuMapper extends BaseMapper<ProductSku> {

    /**
     * 扣减可售库存。
     * WHERE 里带 stock >= #{quantity}：即使应用层判断失效，数据库这一层也不会把库存扣成负数
     * —— 与 flash_activity 的 available_stock > 0 是同一个思路（把不变量焊在 SQL 上）。
     * 返回 0 行就说明库存不够，由调用方（下一步的订单服务）回滚或提示。
     */
    @Update("UPDATE product_sku SET stock = stock - #{quantity}, version = version + 1, update_time = NOW() "
            + "WHERE id = #{skuId} AND stock >= #{quantity} AND deleted = 0")
    int decreaseStock(@Param("skuId") Long skuId, @Param("quantity") int quantity);

    /** 回补库存（取消 / 超时关单），不设上限：回补只发生在确实扣减成功之后 */
    @Update("UPDATE product_sku SET stock = stock + #{quantity}, version = version + 1, update_time = NOW() "
            + "WHERE id = #{skuId} AND deleted = 0")
    int increaseStock(@Param("skuId") Long skuId, @Param("quantity") int quantity);
}
