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

    /** 小计（分）= price × quantity（不含优惠：这是「这行商品原本多少钱」） */
    private Integer itemAmount;

    /**
     * 本行分摊到的优惠（分）：各行之和恒等于订单的 {@code discount_amount}，尾差归最后一行。
     *
     * <p>为什么要逐行记而不是只记订单级总额：退货、对账、商家结算都按行走。
     * 只留一个订单级数字，事后想知道「这 30 元优惠摊在耳机上多少、键盘上多少」就只能靠猜，
     * 而分摊规则一旦改了版本，历史订单连猜都对不上。
     */
    private Integer discountAmount;

    /**
     * 运费<b>刻意不在这里</b>：{@code trade_order} 上只有订单级的一个 {@code freight_amount}。
     *
     * <p>理由：运费是<b>加项</b>而不是商品价的一部分 —— 用户付的是
     * {@code Σ(item_amount − discount) + freight = pay_amount}。一旦把它摊到行，
     * 退款就会变成「退一箱的一半时莫名其妙退一半运费」；而一次配送服务与件数无关，
     * 只可能是「整笔退」或「一分不退」两种结局（判定见 {@code RefundAmountCalculator#refundFreight}）。
     * 多摊一列不会带来任何正确性，只会多一个可能和订单对不上的数字。
     */

    /**
     * 已占用退款件数：可退件数 = {@code quantity − refundedQuantity}。
     *
     * <p>它是退款并发安全的<b>唯一凭证</b>：申请时就用条件 UPDATE 占位
     * （{@code WHERE quantity - refunded_quantity >= n}），而不是等审批才占。
     * 这样「20 个人同时申请退 1 件」里只有一个能把这一列加成功，其余全部命中 0 行。
     * 先查可退余量再写是三处都错的写法：查与写之间别人已经退过了。
     */
    private Integer refundedQuantity;

    /** 本行已退金额（分，累加）：审批通过时累加，且不许超过 {@code item_amount − discount_amount} */
    private Integer refundedAmount;

    private LocalDateTime createTime;
}
