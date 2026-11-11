package com.trademall.modules.trade.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 普通订单明细（下单时的 SKU 快照）。
 *
 * <p>sku_code / spec_desc / price 都是<b>抄下来的副本</b>而不是每次回查 SKU：
 * 商家之后改价、改规格名、甚至删掉这个规格，历史订单展示的仍然是成交当时的样子。
 * 订单是账本，账本不能跟着商品主数据变。
 *
 * <p>没有 deleted / version：明细行是不可变快照，改状态的是订单不是明细行。
 */
@Data
@TableName("trade_order_item")
public class TradeOrderItem {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String orderNo;

    /** 规格 ID：超时关单 / 退款回补库存时按它定位 */
    private Long skuId;

    private Long productId;

    private String skuCode;

    private String specDesc;

    /** 成交单价快照（分） */
    private Integer price;

    private Integer quantity;

    /** 小计（分）= price × quantity */
    private Integer itemAmount;

    private LocalDateTime createTime;
}
