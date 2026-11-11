package com.trademall.modules.cart.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.cart.entity.CartItem;
import com.trademall.modules.cart.vo.CartLineView;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface CartItemMapper extends BaseMapper<CartItem> {

    /**
     * 购物车列表：联查 SKU 与 SPU，拿到实时价格与库存快照。
     * WHERE 里必须带 user_id —— 购物车是用户私有数据，只凭 sku_id 就能读别人的车属于严重越权。
     */
    @Select("SELECT c.sku_id AS skuId, c.quantity AS quantity, c.selected AS selected, "
            + "s.sku_code AS skuCode, s.spec_desc AS specDesc, s.spec_json AS specJson, "
            + "s.price AS price, s.stock AS stock, s.status AS skuStatus, "
            + "p.id AS productId, p.merchant_id AS merchantId, p.title AS productTitle, "
            + "p.cover_color AS coverColor, p.status AS productStatus "
            + "FROM cart_item c "
            + "JOIN product_sku s ON s.id = c.sku_id AND s.deleted = 0 "
            + "JOIN product p ON p.id = s.product_id AND p.deleted = 0 "
            + "WHERE c.user_id = #{userId} "
            + "ORDER BY c.create_time DESC, c.id DESC")
    List<CartLineView> selectCartLines(@Param("userId") Long userId);
}
