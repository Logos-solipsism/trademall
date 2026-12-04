package com.trademall.modules.trade.service;

import com.trademall.modules.trade.entity.TradeOrder;

/**
 * 运费定价规则。<b>只做定价，不做分摊</b>。
 *
 * <p>规则（已定的商业规则，不是实现细节）：
 * <ol>
 *   <li><b>满额包邮</b>：商品总额 {@code total_amount >= 9900}（99 元）免运费，否则收 1000 分（10 元）；</li>
 *   <li><b>运费不参与优惠券</b>：券只抵商品金额，{@code discount_amount} 不含运费 ——
 *       否则「满 99 减 10」会连配送费一起抵掉，等于把配送费偷偷送出去；</li>
 *   <li><b>运费计入实付</b>：{@code pay_amount = total_amount − discount_amount + freight_amount}；</li>
 *   <li><b>秒杀订单不收运费</b>：抢购链路完全不碰运费（见 SeckillService 的结构性约束）。</li>
 * </ol>
 *
 * <p>门槛判定用<b>商品总额</b>而不是实付：用实付判定等于"用券把订单压到线下再收一次运费"，
 * 用户领了券反而被倒扣一笔，没人能跟他说清这笔钱是怎么来的。
 *
 * <p><b>为什么运费不按行分摊</b>（{@code trade_order_item} 上刻意没有 freight 列）：
 * 运费是加项不是减项 —— 用户付的是 {@code Σ(item_amount − discount) + freight = pay_amount}。
 * 一旦把它摊进商品里，退款就会变成「退一箱的一半时莫名其妙退一半运费」；
 * 而运费从来不是按件买的（一次配送服务，与件数无关）。
 * 不退运费的例外只有一条、且是整单级的：整单退完且未发货 → 整笔退回（见 {@code RefundAmountCalculator}）。
 * 所以这里只回答「这一单收多少运费」，不回答「每行分多少」。
 *
 * <p>金额一律「分」，int/long 运算，不出现 double/float。
 */
public final class FreightAllocator {

    private FreightAllocator() {
    }

    /**
     * 按商品总额算运费。
     *
     * @param totalAmount 商品总额（分），<b>不含运费</b>
     * @return 运费（分）：满 {@link TradeOrder#FREE_FREIGHT_THRESHOLD} 为 0，否则 {@link TradeOrder#FIXED_FREIGHT}
     */
    public static int freightOf(long totalAmount) {
        return totalAmount >= TradeOrder.FREE_FREIGHT_THRESHOLD ? 0 : TradeOrder.FIXED_FREIGHT;
    }
}
