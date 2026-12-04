package com.trademall.modules.coupon.service;

import com.trademall.common.exception.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 优惠分摊：这里是「账本对不对得上」的唯一证明点，所以断言写得比实现更细。
 *
 * <p>分摊算法错的时候<b>不会抛异常</b>，只会让「各行优惠之和」比订单优惠少一分或多一分 ——
 * 那种账要等到结算或者退款时才会暴露，且没人能一眼看出是哪一单错的。
 * 所以这个测试的核心只有一条：<b>求和必须恒等于总优惠</b>，并用大量边界与随机用例反复验证它。
 */
class CouponAllocatorTest {

    /** 分摊的必须性质：任何输入下，各行之和都恰好等于总优惠，且每行都在 [0, 该行金额] 内 */
    private static void assertAllocationInvariant(List<Integer> amounts, int totalDiscount) {
        List<Integer> shares = CouponAllocator.allocateToList(amounts, totalDiscount);
        assertEquals(amounts.size(), shares.size(), "分摊结果必须与明细逐行对齐，少一行就有一行没摊到");
        int sum = 0;
        for (int i = 0; i < shares.size(); i++) {
            assertTrue(shares.get(i) >= 0, "第 " + i + " 行分摊为负：" + shares.get(i));
            assertTrue(shares.get(i) <= amounts.get(i),
                    "第 " + i + " 行分摊超过该行金额：" + shares.get(i) + " > " + amounts.get(i));
            sum += shares.get(i);
        }
        assertEquals(totalDiscount, sum, "各行分摊之和必须等于订单总优惠，一分不差");
    }

    @Test
    @DisplayName("尾差：三行金额除不尽时，各行之和仍等于总优惠，差额全部落在最后一行")
    void tailDifferenceGoesToLastLine() {
        // 100 / 100 / 100，优惠 100：前三行向下取整各得 33，剩 1 分的尾差归最后一行
        List<Integer> amounts = List.of(100, 100, 100);
        List<Integer> shares = CouponAllocator.allocateToList(amounts, 100);

        assertEquals(List.of(33, 33, 34), shares);
        // 这一条就是验收要的那个等式：各行分摊之和 == 订单总优惠
        assertEquals(100, shares.get(0) + shares.get(1) + shares.get(2));
        assertAllocationInvariant(amounts, 100);
    }

    @Test
    @DisplayName("尾差：真实的两行订单（3998 / 5000，优惠 1000），最后一行拿走 556 而非 555")
    void tailDifferenceOnRealAmounts() {
        List<Integer> amounts = List.of(3998, 5000);
        List<Integer> shares = CouponAllocator.allocateToList(amounts, 1000);

        // 3998/8998 × 1000 = 444.32… → 444；剩余 1000 − 444 = 556 全部给最后一行
        assertEquals(444, shares.get(0));
        assertEquals(556, shares.get(1));
        assertEquals(1000, shares.get(0) + shares.get(1));
        assertAllocationInvariant(amounts, 1000);
    }

    @Test
    @DisplayName("尾差：七个除不尽的行，尾差一次性归最后一行，不做二次分配")
    void tailDifferenceWithManyLines() {
        List<Integer> amounts = List.of(3, 3, 3, 3, 3, 3, 3);
        List<Integer> shares = CouponAllocator.allocateToList(amounts, 10);

        // 10 × 3 / 21 = 1.42… → 每行各得 1，合计 7，剩 3 分差额。
        // 差额从最后一行往前补：最后一行还能收 2 分（3 − 1），补满后剩 1 分再补给倒数第二行。
        // 于是尾差整块落在末尾两行，而不是被"再按比例分一次"摊薄 —— 账本上看得见它去了哪
        assertEquals(List.of(1, 1, 1, 1, 1, 2, 3), shares);
        assertEquals(10, shares.stream().mapToInt(Integer::intValue).sum());
        assertAllocationInvariant(amounts, 10);
    }

    @Test
    @DisplayName("尾差：最后一行金额极小（1 分），尾差被钳在该行金额内，绝不让某一行倒贴")
    void tailClampKeepsLastLineWithinItsAmount() {
        // 前两行各 1000，最后一行只有 1 分；优惠 500。按比例各摊 1000×500/2001 = 249…→249，合计 498。
        // 差额 2 分：最后一行只装得下 1 分（不能超过它自己的金额），剩下 1 分往前补给第 1 行
        List<Integer> amounts = List.of(1000, 1000, 1);
        List<Integer> shares = CouponAllocator.allocateToList(amounts, 500);

        assertEquals(249, shares.get(0));
        assertEquals(250, shares.get(1), "最后一行装不下的那 1 分从末尾往前补");
        assertEquals(1, shares.get(2), "最后一行最多摊到自己金额，绝不让某一行倒贴钱");
        assertEquals(500, shares.get(0) + shares.get(1) + shares.get(2), "钳位之后总和仍必须等于总优惠");
        assertAllocationInvariant(amounts, 500);
    }

    @Test
    @DisplayName("整单只有一行：全部优惠都归它，仍然满足「之和 == 总优惠」")
    void singleLineTakesEverything() {
        assertEquals(List.of(500), CouponAllocator.allocateToList(List.of(1999), 500));
        assertEquals(List.of(1999), CouponAllocator.allocateToList(List.of(1999), 1999),
                "优惠等于商品总额时实付 0 元，是合法边界");
        assertAllocationInvariant(List.of(1999), 1999);
    }

    @Test
    @DisplayName("无优惠（无券订单）：每一行都是 0，分摊不会凭空造出一个非零值")
    void zeroDiscountAllocatesNothing() {
        List<Integer> amounts = List.of(1999, 5000, 300);
        List<Integer> shares = CouponAllocator.allocateToList(amounts, 0);

        assertEquals(List.of(0, 0, 0), shares);
        assertEquals(0, shares.stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    @DisplayName("随机用例：任意行金额与优惠组合下，「各行之和 == 总优惠」都成立")
    void invariantHoldsForRandomInputs() {
        Random random = new Random(20260101L);
        for (int round = 0; round < 2000; round++) {
            int lineCount = 1 + random.nextInt(8);
            List<Integer> amounts = new java.util.ArrayList<>();
            long totalAmount = 0;
            for (int i = 0; i < lineCount; i++) {
                int amount = 1 + random.nextInt(100_000);
                amounts.add(amount);
                totalAmount += amount;
            }
            int discount = (int) (totalAmount == 0 ? 0 : (long) (random.nextDouble() * totalAmount));
            assertAllocationInvariant(amounts, discount);
        }
    }

    @Test
    @DisplayName("不合法输入直接拒绝：优惠为负 / 优惠超过商品总额 / 金额为 0 / 明细为空")
    void rejectsIllegalInput() {
        assertEquals("优惠金额不能为负",
                assertThrows(BizException.class,
                        () -> CouponAllocator.allocate(List.of(100), -1)).getMessage());
        assertEquals("优惠金额不能超过商品总额",
                assertThrows(BizException.class,
                        () -> CouponAllocator.allocate(List.of(100), 101)).getMessage());
        assertEquals("订单金额为 0，无法分摊优惠",
                assertThrows(BizException.class,
                        () -> CouponAllocator.allocate(List.of(0), 0)).getMessage());
        assertEquals("订单明细为空，无法分摊优惠",
                assertThrows(BizException.class,
                        () -> CouponAllocator.allocate(List.of(), 0)).getMessage());
    }

    @Test
    @DisplayName("大金额不溢出：单行 20 亿分 × 面额 10 万分仍按 long 计算，不出现负数")
    void largeAmountsDoNotOverflow() {
        // 直接用 int 相乘会溢出成负数（2_000_000_000 × 100_000 超过 int 上限），实现里先升到 long
        List<Integer> amounts = List.of(2_000_000_000, 1_000_000_000);
        List<Integer> shares = CouponAllocator.allocateToList(amounts, 100_000);

        assertTrue(shares.get(0) > 0, "分摊结果不能溢出成负数：" + shares.get(0));
        assertEquals(100_000, shares.get(0) + shares.get(1));
    }
}
