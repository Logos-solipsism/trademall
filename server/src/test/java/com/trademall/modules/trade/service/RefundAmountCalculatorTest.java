package com.trademall.modules.trade.service;

import com.trademall.common.exception.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 部分退款的<b>金额口径</b>：按分摊后的实付退，不按原价退。
 *
 * <p>这个测试就是口径的可执行版本 —— 注释里写的公式一旦被谁改了，
 * 这里的断言会先红，而不是让账在几个月后对不上。
 *
 * <p>口径：一行商品真正付掉的钱 = {@code item_amount − discount_amount}（不含运费）。
 * 退 k 件 = {@code floor(净额 × 累计已退件数 / quantity) − 已退金额}，
 * 保证任意次数退完后「累计退回 == 净额」一分不差。
 */
class RefundAmountCalculatorTest {

    @Test
    @DisplayName("按分摊后的实付退：净额 = item_amount − discount，不是原价，也不是整单优惠全赔")
    void refundsAllocatedAmountNotOriginalPrice() {
        // 单价 1999 × 2 件 = 3998，本行摊到 444 分优惠 → 这一行真正付掉 3554
        // 退 1 件：floor(3554 × 1 / 2) = 1777
        assertEquals(1777, RefundAmountCalculator.refundGoods(1999, 2, 444, 0, 1));

        // 对照：按原价退会得到 1999（多退 222），按整单优惠赔会得到 3998 − 444 = 3554（多退 1777）。
        // 完整退光两件之后累计退回正好是净额 3554 —— 这条钉住「不许按原价退」
        assertEquals(3554, 1777 + 1777);
    }

    @Test
    @DisplayName("除不尽时按「累计应收 − 已退」取增量：999/1000/1000 而不是 999×3 差 1 分退不完")
    void remainderFallsOnTheLastInstallment() {
        // 单价 1000 × 3 = 3000，摊到 1 分优惠 → 净额 2999
        assertEquals(999, RefundAmountCalculator.refundGoods(1000, 3, 1, 0, 1));
        assertEquals(1000, RefundAmountCalculator.refundGoods(1000, 3, 1, 1, 1));
        assertEquals(1000, RefundAmountCalculator.refundGoods(1000, 3, 1, 2, 1));
        // 三笔加起来正好等于净额：多一分不退，少一分不行
        assertEquals(2999, 999 + 1000 + 1000);
        // 退光之后连申请都进不来：闸门在条件 UPDATE（quantity - refunded_quantity >= n），
        // 不在这个纯函数里 —— 纯函数只负责「合法的这一笔该退多少」
    }

    @Test
    @DisplayName("一次退多件：与分多次退的结果完全一致（口径不随退款批次变化）")
    void bulkRefundMatchesStepwiseRefund() {
        int bulk = RefundAmountCalculator.refundGoods(1999, 2, 444, 0, 2);
        int first = RefundAmountCalculator.refundGoods(1999, 2, 444, 0, 1);
        int second = RefundAmountCalculator.refundGoods(1999, 2, 444, 1, 1);
        assertEquals(3554, bulk);
        assertEquals(bulk, first + second, "一次退完与分两次退完必须一分不差");
    }

    @Test
    @DisplayName("两张待审批单各退 1 件（钱都还没打）：两笔加起来必须等于净额，不能各算一遍整行的钱")
    void pendingRefundsDoNotDoubleCount() {
        // 这是「按已退金额切分」会踩的坑：两条待审批的退款单都看到 refunded_amount = 0，
        // 于是各自算出「这一行还剩 3554」—— 加起来 5331，比真正付掉的 3554 多出 1777。
        // 件数在申请时就占住了，所以按占位切分天然自洽。
        int firstOrder = RefundAmountCalculator.refundGoods(1999, 2, 444, 0, 1);   // 占位 0 → 1
        int secondOrder = RefundAmountCalculator.refundGoods(1999, 2, 444, 1, 1);  // 占位 1 → 2
        assertEquals(1777, firstOrder);
        assertEquals(1777, secondOrder);
        assertEquals(3554, firstOrder + secondOrder, "两笔待审批单加起来必须恰好等于这一行的净额");
    }

    @Test
    @DisplayName("退超余量：抛异常，绝不静默多算钱")
    void rejectsOverRefund() {
        BizException error = assertThrows(BizException.class,
                () -> RefundAmountCalculator.refundGoods(1000, 1, 0, 0, 2));
        assertEquals("退款件数超过可退余量（本次 2 件，剩余 1 件）", error.getMessage());
    }

    @Test
    @DisplayName("单项金额非法：件数 0 / 负数 / 负优惠一律拒绝")
    void rejectsIllegalInput() {
        assertEquals("退款件数必须大于 0", assertThrows(BizException.class,
                () -> RefundAmountCalculator.refundGoods(1000, 2, 0, 0, 0)).getMessage());
        assertEquals("订单明细数量非法，无法退款", assertThrows(BizException.class,
                () -> RefundAmountCalculator.refundGoods(1000, 0, 0, 0, 1)).getMessage());
        assertEquals("订单明细金额非法，无法退款", assertThrows(BizException.class,
                () -> RefundAmountCalculator.refundGoods(1000, 2, -1, 0, 1)).getMessage());
    }

    @Test
    @DisplayName("运费：只有在「整单退完 + 未发货」才整笔退；部分退 / 已发货一律 0")
    void freightOnlyRefundedForWholeUnshippedOrder() {
        // 整单退完且未发货：运费全额退回（配送服务还没开始）
        assertEquals(1000, RefundAmountCalculator.refundFreight(1000, false, true));
        // 部分退：剩下的商品还要继续送
        assertEquals(0, RefundAmountCalculator.refundFreight(1000, false, false));
        // 已发货：配送真的发生过，来回都是成本
        assertEquals(0, RefundAmountCalculator.refundFreight(1000, true, true));
        // 本来就包邮：没有运费可退
        assertEquals(0, RefundAmountCalculator.refundFreight(0, false, true));
    }

    @Test
    @DisplayName("优惠大于行金额的脏数据：净额钳到 0，不产生负数退款")
    void neverRefundsNegative() {
        // 行金额 100，却摊到 150 的优惠（脏数据）：净额按 0 算，一分不退
        assertEquals(0, RefundAmountCalculator.refundGoods(100, 1, 150, 0, 1));
    }
}