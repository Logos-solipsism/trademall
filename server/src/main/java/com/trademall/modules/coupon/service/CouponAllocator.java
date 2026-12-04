package com.trademall.modules.coupon.service;

import com.trademall.common.exception.BizException;

import java.util.ArrayList;
import java.util.List;

/**
 * 优惠分摊：把订单总优惠按「行金额占总金额」的比例摊到每一行商品上。
 *
 * <p>这是一段<b>必须逐分对得上账</b>的纯函数，所以单独成类、不碰数据库、不依赖 Spring：
 * 金额算错不会抛异常，只会让账本慢慢对不上，而且没人能一眼看出是哪一单错的。
 *
 * <p>算法（顺序不能变）：
 * <ol>
 *   <li><b>按比例向下取整</b>：{@code discount_i = totalDiscount × amount_i / orderAmount}，
 *       整数除法即向下取整；</li>
 *   <li><b>把差额全部补给最后一行</b>：{@code 差额 = totalDiscount − Σ(其它行)}。
 *       因为比例分摊的每一步都向下取整，差额必定 {@code >= 0} 且 {@code < 行数}；</li>
 *   <li><b>最后一行兜住上界</b>：超过它自己的金额就钳到该金额。</li>
 * </ol>
 *
 * <p>为什么第 3 步的钳位是必要的：按比例分摊时，某一行的份额理论上不会超过它自己的金额，
 * 但<b>尾差是人为加上去的一块</b>，它不看最后一行的比例 —— 最后一行只有 1 分钱、
 * 前面几行却各差几厘时，差额会超过最后一行金额。钳位保证「最多把这行变成 0 元」，
 * 而不是让某一行倒贴钱。
 *
 * <p>钳位之后是否会出现「各行之和 &lt; 总优惠」？会，但仅当优惠已经超过前 n-1 行的金额之和，
 * 而这种订单的实付已经逼近 0 元。实现里对这种情况再做一轮兜底：把剩下的差额按行顺序补给
 * 还有余量的行，<b>保证任意输入下「各行分摊之和 == 订单总优惠」都成立</b> ——
 * 这条恒等式是账本的地基，不能因为一个极端边界就允许它偶尔不成立。
 *
 * <p>金额一律「分」用 int/long 运算，全程不出现 double/float：浮点累加的误差不可控，
 * 而这里的输出要直接写进账本。
 */
public final class CouponAllocator {

    private CouponAllocator() {
    }

    /**
     * 按行金额比例分摊优惠。
     *
     * @param itemAmounts   每一行的小计（分），顺序即落库顺序
     * @param totalDiscount 订单总优惠（分）
     * @return 与 itemAmounts 等长的分摊结果（分），<b>各行之和恒等于 totalDiscount</b>
     * @throws BizException 输入不合法（明细为空 / 金额为负 / 优惠为负 / 优惠超过商品总额）
     */
    public static int[] allocate(List<Integer> itemAmounts, int totalDiscount) {
        if (itemAmounts == null || itemAmounts.isEmpty()) {
            throw new BizException("订单明细为空，无法分摊优惠");
        }
        if (totalDiscount < 0) {
            throw new BizException("优惠金额不能为负");
        }
        long orderAmount = 0L;
        for (Integer amount : itemAmounts) {
            if (amount == null || amount < 0) {
                throw new BizException("明细金额非法，无法分摊优惠");
            }
            orderAmount += amount;
        }
        if (orderAmount <= 0) {
            throw new BizException("订单金额为 0，无法分摊优惠");
        }
        // 优惠不能超过商品总额：否则实付为负，那不是「优惠」而是一条错账
        if (totalDiscount > orderAmount) {
            throw new BizException("优惠金额不能超过商品总额");
        }

        int size = itemAmounts.size();
        int[] allocated = new int[size];
        if (totalDiscount == 0) {
            // 无券路径：全 0。这是「每一行 discount_amount == 0」的唯一出处
            return allocated;
        }

        // 第一轮：按比例向下取整。乘法先升到 long —— 单行金额与面额都在 int 量级，直接相乘会溢出成负数
        long allocatedSum = 0L;
        for (int i = 0; i < size; i++) {
            long share = (long) totalDiscount * itemAmounts.get(i) / orderAmount;
            allocated[i] = (int) share;
            allocatedSum += share;
        }

        // 第二轮：把向下取整漏掉的差额补回去 —— 优先给最后一行（这是约定俗成的尾差归属），
        // 它装不下时按顺序补给还有余量的行。剩余差额一定 < 行数，所以这一轮必然能补完
        long remaining = totalDiscount - allocatedSum;
        for (int i = size - 1; i >= 0 && remaining > 0; i--) {
            long room = itemAmounts.get(i) - allocated[i];
            long add = Math.min(room, remaining);
            allocated[i] += (int) add;
            remaining -= add;
        }

        if (remaining > 0) {
            // 理论上不可达：差额 < 行数，而每一行的余量之和至少等于差额。留一条显式的失败路径，
            // 好过让一个静默的少分金额流进账本
            throw new BizException("优惠分摊失败：差额无法补齐 " + remaining + " 分");
        }
        return allocated;
    }

    /** 便捷入口：分摊结果转成可读列表（测试与调用方共用同一份实现，避免两边算法漂移） */
    public static List<Integer> allocateToList(List<Integer> itemAmounts, int totalDiscount) {
        int[] allocated = allocate(itemAmounts, totalDiscount);
        List<Integer> result = new ArrayList<>(allocated.length);
        for (int value : allocated) {
            result.add(value);
        }
        return result;
    }
}
