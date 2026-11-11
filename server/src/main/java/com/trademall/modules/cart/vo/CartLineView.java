package com.trademall.modules.cart.vo;

import lombok.Data;

/**
 * 购物车列表的联查结果（cart_item ⋈ product_sku ⋈ product）。
 * 价格与库存都是数据库实时值，不做缓存 —— 购物车要展示的是「现在下单要花多少钱、还买不买得到」。
 */
@Data
public class CartLineView {

    private Long skuId;

    private Integer quantity;

    private Integer selected;

    private String skuCode;

    private String specDesc;

    private String specJson;

    /** 售价（分） */
    private Integer price;

    private Integer stock;

    private Integer skuStatus;

    private Long productId;

    /** 所属商家，结算时用来保证一单只属于一个店铺 */
    private Long merchantId;

    private String productTitle;

    private String coverColor;

    private Integer productStatus;
}
