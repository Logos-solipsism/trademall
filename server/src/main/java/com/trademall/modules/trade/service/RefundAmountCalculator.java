package com.trademall.modules.trade.service;

import com.trademall.common.exception.BizException;

/**
 * 部分退款金额口径：<b>按分摊后的实付退，不按原价退</b>。
 *
 * <p>这是一段必须逐分对得上账的纯函数，所以单独成类、不碰数据库、不依赖 Spring ——
 * 与 {@code CouponAllocator} 同一个理由：金额算错不会抛异常，只会让账慢慢对不上，
 * 而且没人能一眼看出是哪一单错的。
 *
 * <h2>口径（改之前先读完，这几行决定了整套账）</h2>
 * <pre>
 *   一行商品真正付掉的钱 = item_amount − discount_amount          （运费不在里面，见下条）
 *
 *   退 k 件（0 &lt; k ≤ quantity − refunded_quantity）时，本次退的商品钱：
 *     goods = floor(净额 × (已占位件数 + k) / quantity) − floor(净额 × 已占位件数 / quantity)
 *     净额  = item_amount − discount_amount
 * </pre>
 *
 * <p><b>为什么用「已占位件数」而不是「已退金额」来切分</b>（这条是整套算法的地基）：
 * 件数在<b>申请</b>时就占住了（见 {@code TradeOrderItemMapper#reserveRefundQuantity}），
 * 而钱要到<b>审批</b>才累加。如果按「已退金额」算，两张待审批的退款单会各自
 * 从同一个 0 出发：q=2、净额 3554 时，A 退 1 件算 1777，B 退剩下 1 件又算 3554 − 0 = 3554，
 * 两笔加起来 5331，比这一行真正付掉的钱多出 1777 —— 这正是"按原价多退"的另一种形态。
 * 按占位件数切分则天然自洽：占位是互斥的（同一件货不可能被两张单同时占住），
 * 于是「第 1 件」「第 2 件」各自的钱是确定的。
 *
 * <p><b>为什么这个公式会导致逐分都对得上</b>：把它按占位顺序逐笔相加，
 * 中间项两两抵消（后一笔的减数 = 前一笔的被减数），最后只剩
 * {@code floor(净额 × quantity / quantity) − floor(净额 × 0 / quantity) = 净额}。
 * 也就是「无论分几次退、按什么顺序退，累计退回恰好等于净额」，一分不多一分不少。
 *
 * <p><b>为什么不把运费摊进商品里</b>：运费是加项不是减项。用户付的是
 * {@code Σ(item_amount − discount) + freight = pay_amount}。若把 freight 摊进行，
 * 「退一箱的一半」就会莫名其妙退一半运费，而一次配送服务与件数无关 ——
 * 运费只可能是整笔退或一分不退，没有中间态（见 {@link #refundFreight}）。
 *
 * <p>金额一律「分」用 long/int 运算，全程不出现 double/float。
 */
public final class RefundAmountCalculator {

    private RefundAmountCalculator() {
    }

    /**
     * 退 {@code refundQuantity} 件时，这一行本次应退的商品钱（不含运费）。
     *
     * @param reservedQty    已占位（已申请）的退款件数 —— <b>不含本次</b>
     * @throws BizException 输入不合法（数量越界、金额为负、这次要退的件数超过可退余量）
     */
    public static int refundGoods(int price, int quantity, int discountAmount,
                                  int reservedQty, int refundQuantity) {
        if (quantity <= 0) {
            throw new BizException("订单明细数量非法，无法退款");
        }
        if (refundQuantity <= 0) {
            throw new BizException("退款件数必须大于 0");
        }
        if (discountAmount < 0 || reservedQty < 0) {
            throw new BizException("订单明细金额非法，无法退款");
        }
        if (reservedQty + refundQuantity > quantity) {
            // 服务层已经用条件 UPDATE 挡过一遍，这里是第二道：
            // 读到脏数据时宁可报错，也不把多出来的钱退出去
            throw new BizException("退款件数超过可退余量（本次 " + refundQuantity
                    + " 件，剩余 " + (quantity - reservedQty) + " 件）");
        }
        long netGoods = netGoodsOf(price, quantity, discountAmount);
        // 累计切片的差：本次之前占位到哪、本次之后占位到哪，两个整数边界之差就是这一笔的钱
        long before = sliceOf(netGoods, quantity, reservedQty);
        long after = sliceOf(netGoods, quantity, reservedQty + refundQuantity);
        long delta = after - before;
        // 钳位：极端脏数据下也不让退款变成负数（负数退款没有任何业务含义）
        return delta <= 0 ? 0 : (int) delta;
    }

    /**
     * 本次应退的运费（分）。
     *
     * <p>只有三个条件同时成立才退：本次退完之后整单所有行都退光了、订单从未发货、订单确实收过运费。
     * 理由见类注释 —— 收运费买的是「一次配送服务」：未发货＝服务还没开始，整单撤销就该一起撤销；
     * 已发货＝配送真的发生过；部分退＝剩下的商品还要继续送。后两种一分不退。
     *
     * @param freightAmount  订单运费（分）
     * @param orderShipped   订单是否已经发货（SHIPPED / COMPLETED）
     * @param wholeOrderDone 本次退款后是否整单商品都退完了
     */
    public static int refundFreight(int freightAmount, boolean orderShipped, boolean wholeOrderDone) {
        if (freightAmount <= 0 || orderShipped || !wholeOrderDone) {
            return 0;
        }
        return freightAmount;
    }

    /**
     * 累计占位到第 {@code reservedQty} 件时，这一行应该已经退掉多少钱（向下取整）。
     *
     * <p>它是 {@link #refundGoods} 的「前缀和」：逐笔退款额 = 两个前缀之差，
     * 所以任意次数退完后总和恰好等于净额，不依赖退款顺序、也不依赖中间有几次被驳回。
     */
    private static long sliceOf(long netGoods, int quantity, int reservedQty) {
        int bounded = Math.min(Math.max(reservedQty, 0), quantity);
        return netGoods * bounded / quantity;
    }

    /**
     * 这一行的「商品净额」：原价小计 − 分摊优惠，即这一行真正付掉的商品钱（不含运费）。
     *
     * <p>钳到 0：优惠分摊的尾差理论上可能让某一行减去后变负数（见 CouponAllocator 的钳位说明），
     * 而负数的退款额没有任何业务含义。
     */
    private static long netGoodsOf(int price, int quantity, int discountAmount) {
        long itemAmount = (long) price * quantity;
        long net = itemAmount - discountAmount;
        return net <= 0 ? 0 : net;
    }
}