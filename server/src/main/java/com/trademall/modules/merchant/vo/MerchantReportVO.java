package com.trademall.modules.merchant.vo;

import java.util.List;

/**
 * 商家统计报表的对外形状。
 *
 * <p><b>金额一律是「分」的整数（long）</b>，前端自己除 100 展示。不用 {@code double}/{@code BigDecimal}
 * 是仓库的硬约束（AGENTS.md 第 4 条）：一份营业额用浮点算过之后，两个页面的合计就可能差一分，
 * 而报表恰恰是拿来对账的东西。
 *
 * <p>用 record 而不是 {@code Map<String,Object>}：报表的字段名是<b>对外契约</b>，
 * 明确定义过之后，改一个字段名会在编译期就暴露出来；用 Map 拼字段时改名是静默的，
 * 前端只会看到某个数字突然变成 undefined。
 */
public final class MerchantReportVO {

    private MerchantReportVO() {
    }

    /**
     * 总览。
     *
     * @param paidAmount     营业额（分）：<b>只算实付</b> {@code pay_amount}，不含未支付订单
     * @param refundAmount   退款额（分）：单独一列，<b>不从营业额里扣</b>
     * @param netAmount      净收入（分）= 营业额 − 退款额。三个数一起给，是因为"扣掉"和"没扣"的人
     *                       看的是同一个页面：只给净额答不上"退了多少"，只给营业额又容易被当成到手金额
     * @param orderCount     订单数：与营业额同一口径（已支付、按支付时间落在窗口内）
     * @param avgOrderAmount 客单价（分）= 营业额 ÷ 订单数，四舍五入到分；无订单时为 0
     * @param days           本次统计覆盖的天数，前端用来回显
     */
    public record Overview(long paidAmount, long refundAmount, long netAmount,
                           long orderCount, long avgOrderAmount, int days) {
    }

    /**
     * 销量 Top N 的一行。
     *
     * @param productId 商品 ID
     * @param title     商品标题；商品已被删除时回退成 {@code "(已下架)"}
     * @param quantity  销量（件）
     * @param amount    这一商品真正付掉的商品钱（分）= Σ(item_amount − discount_amount)，<b>不减退款</b>
     */
    public record TopProduct(long productId, String title, long quantity, long amount) {
    }

    /**
     * 时间序列上的一天。
     *
     * @param day 日期，{@code yyyy-MM-dd}：<b>按支付时间</b>归日（见 mapper 注释），不是下单时间
     */
    public record DailyPoint(String day, long paidAmount, long refundAmount, long orderCount) {
    }

    /** 时间序列：{@code points} 一定连续覆盖整段区间，没有成交的那天补 0（不是缺行） */
    public record Daily(int days, List<DailyPoint> points) {
    }
}
