package com.trademall.modules.sku.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 商品规格库存单元（SKU）：一个 SPU（product）下挂多个规格。
 *
 * <p>金额一律用「分」存整数。抢购活动仍然挂在 SPU 维度（flash_activity.product_id），
 * 只有普通销售才分规格 —— 这是本项目的刻意取舍，不要为了 SKU 去改抢购链路。
 *
 * <p>locked_stock 只做观测与对账；扣减判定只认 stock（下单直接扣 stock，取消/超时再回补），
 * 不引入两段式锁库存。
 */
@Data
@TableName("product_sku")
public class ProductSku {

    public static final Integer STATUS_ON = 1;
    public static final Integer STATUS_OFF = 0;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long productId;

    /** 商家侧规格编码，同 SPU 内唯一 */
    private String skuCode;

    /** 规格键值对 JSON，如 {"颜色":"黑","尺码":"42"} */
    private String specJson;

    /** 展示用规格串，如 黑色 / 42 */
    private String specDesc;

    /** 售价（分） */
    private Integer price;

    /** 可售库存：扣减判定只认它 */
    private Integer stock;

    /** 已下单未支付占用的库存：只做观测与对账 */
    private Integer lockedStock;

    private Integer status;

    private Integer version;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
