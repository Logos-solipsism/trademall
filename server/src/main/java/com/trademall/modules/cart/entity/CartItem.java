package com.trademall.modules.cart.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 购物车行。
 *
 * <p>注意：<b>没有 deleted 列</b>，删除购物车就是物理删除 —— 购物车不是账本，不需要留痕，
 * 留一个逻辑删除列只会让 uk_user_sku 这条唯一索引失效（删掉的行还占着坑，再加回来就撞索引）。
 */
@Data
@TableName("cart_item")
public class CartItem {

    /** 单个 SKU 在购物车里的数量上限（含累加后的总量） */
    public static final int MAX_QUANTITY = 99;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long skuId;

    private Integer quantity;

    /** 1 勾选 0 未勾选 */
    private Integer selected;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
