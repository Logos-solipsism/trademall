package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.RefundItem;
import com.trademall.modules.trade.entity.RefundOrder;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.RefundItemMapper;
import com.trademall.modules.trade.mapper.RefundOrderMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import com.trademall.modules.trade.stream.OrderStatusNotifier;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 部分退款：可退余量的并发安全、按分摊后退钱的金额、退完的状态流转、以及运费退不退。
 *
 * <p>并发那一条是<b>本任务的核心</b>，所以它不是"跑一下看看"，而是把并发闸门本身做成可断言的：
 * service 的提升件数只走 {@code reserveRefundQuantity} 这一条条件 UPDATE，
 * 这里用一张真实的「行内计数器 + CAS」模拟数据库那一行的串行更新，
 * 20 个线程同时退 1 件 —— 只有 1 个能把计数从 0 改成 1，其余 19 个的 WHERE 不再成立。
 * 断言「成功 1 次、失败 19 次、最终计数 = 1、只落了一张退款单」。
 *
 * <p>为什么不用真实 MySQL：本机没有库（见 CouponSchemaTest 的说明）。
 * 这里钉住的是「service 有没有把并发判断交给条件 UPDATE 的影响行数」——
 * 一旦有人改回"先查余量再写"，模拟器的 CAS 会让它退超，测试立刻红。
 */
class PartialRefundTest {

    private static final Long MERCHANT_ID = 2001L;
    private static final Long OTHER_MERCHANT_ID = 2002L;
    private static final Long USER_ID = 1001L;
    private static final Long ITEM_ID = 31L;

    private final AfterSaleMapper afterSaleMapper = mock(AfterSaleMapper.class);
    private final TradeOrderMapper orderMapper = mock(TradeOrderMapper.class);
    private final TradeOrderItemMapper itemMapper = mock(TradeOrderItemMapper.class);
    private final ProductSkuMapper skuMapper = mock(ProductSkuMapper.class);
    private final RefundOrderMapper refundOrderMapper = mock(RefundOrderMapper.class);
    private final RefundItemMapper refundItemMapper = mock(RefundItemMapper.class);
    /** 推送是副作用：这里用替身，只断言「推给了谁、推的什么状态」 */
    private final OrderStatusNotifier statusNotifier = mock(OrderStatusNotifier.class);

    private AfterSaleService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, TradeOrder.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrderItem.class);
        TableInfoHelper.initTableInfo(assistant, RefundOrder.class);
        TableInfoHelper.initTableInfo(assistant, RefundItem.class);
    }

    @BeforeEach
    void setUp() {
        service = new AfterSaleService(afterSaleMapper, orderMapper, itemMapper, skuMapper,
                refundOrderMapper, refundItemMapper, statusNotifier);
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    // ==================== 核心：可退余量的并发安全 ====================

    @Test
    @DisplayName("20 个并发退 1 件：只有 1 次成功，其余 19 次全部被条件 UPDATE 挡下 —— 退不超")
    void concurrentPartialRefundNeverOverRefunds() throws Exception {
        TradeOrderItem item = item(1);   // 这一行只有 1 件
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(itemMapper.selectList(any())).thenReturn(List.of(item));

        // 用 CAS 模拟数据库那一行：条件 UPDATE 是串行的，只有一个能把 0 改成 1
        AtomicInteger rowRefundedQuantity = new AtomicInteger(0);
        when(itemMapper.reserveRefundQuantity(eq(ITEM_ID), anyInt())).thenAnswer(invocation -> {
            int want = invocation.getArgument(1);
            while (true) {
                int current = rowRefundedQuantity.get();
                if (item.getQuantity() - current < want) {
                    return 0;                       // WHERE quantity - refunded_quantity >= n 不成立
                }
                if (rowRefundedQuantity.compareAndSet(current, current + want)) {
                    return 1;                       // 命中 1 行
                }
            }
        });

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier startLine = new CyclicBarrier(threads);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        try {
            List<Callable<Void>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
                    startLine.await();
                    try {
                        service.applyPartial("TR-1", request(ITEM_ID, 1));
                        succeeded.incrementAndGet();
                    } catch (BizException expected) {
                        assertTrue(expected.getMessage().startsWith("可退余量不足"),
                                "被挡下的必须是「余量不足」：" + expected.getMessage());
                        rejected.incrementAndGet();
                    } finally {
                        UserContext.clear();
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, succeeded.get(), "20 个并发退 1 件，只能成功 1 次");
        assertEquals(19, rejected.get(), "其余 19 次必须被挡下");
        assertEquals(1, rowRefundedQuantity.get(), "占位计数最多到 1，绝不能被退超");
        // 只有成功的那一次落了退款单：另外 19 次在事务里抛错回滚，不该留下任何凭证
        verify(refundOrderMapper, times(1)).insert(any(RefundOrder.class));
    }

    @Test
    @DisplayName("申请时就占位（不是等审批）：两张退款单不可能同时占着同一件货")
    void reserveHappensAtApplyTime() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(itemMapper.selectList(any())).thenReturn(List.of(item(3)));
        when(itemMapper.reserveRefundQuantity(ITEM_ID, 2)).thenReturn(1);

        service.applyPartial("TR-1", request(ITEM_ID, 2));

        // 申请阶段就必须调用条件 UPDATE 占位
        verify(itemMapper, times(1)).reserveRefundQuantity(ITEM_ID, 2);
        // 审批阶段的累加在这一步绝不能发生（钱还没打）
        verify(itemMapper, never()).accumulateRefundAmount(anyLong(), anyInt());
    }

    @Test
    @DisplayName("占位命中 0 行（被别人抢先）：抛「可退余量不足」，不落退款单")
    void reserveConflictAbortsApplication() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(itemMapper.selectList(any())).thenReturn(List.of(item(1)));
        when(itemMapper.reserveRefundQuantity(ITEM_ID, 1)).thenReturn(0);

        BizException error = assertThrows(BizException.class,
                () -> service.applyPartial("TR-1", request(ITEM_ID, 1)));

        assertTrue(error.getMessage().startsWith("可退余量不足"), error.getMessage());
        verify(refundOrderMapper, never()).insert(any(RefundOrder.class));
        verify(refundItemMapper, never()).insert(any(RefundItem.class));
    }

    // ==================== 金额：按分摊后的实付退 ====================

    @Test
    @DisplayName("退款金额 = (行小计 − 该行分摊优惠) 按件取增量：不是原价，也不是整单优惠全赔")
    void refundAmountFollowsAllocatedDiscount() {
        // 单价 1999 × 2 = 3998，该行摊到 444 优惠 → 净额 3554；退 1 件 = 1777
        TradeOrderItem item = item(2);
        item.setPrice(1999);
        item.setItemAmount(3998);
        item.setDiscountAmount(444);
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(itemMapper.selectList(any())).thenReturn(List.of(item));
        when(itemMapper.reserveRefundQuantity(ITEM_ID, 1)).thenReturn(1);

        Map<String, Object> vo = service.applyPartial("TR-1", request(ITEM_ID, 1));

        assertEquals(1777, vo.get("goodsAmount"), "按分摊后的实付退，不按原价 1999 退");
        assertEquals(0, vo.get("freightAmount"), "部分退款不退运费");
        assertEquals(1777, vo.get("amount"));

        ArgumentCaptor<RefundItem> captor = ArgumentCaptor.forClass(RefundItem.class);
        verify(refundItemMapper, times(1)).insert(captor.capture());
        assertEquals(1777, captor.getValue().getAmount());
        assertEquals(1, captor.getValue().getQuantity(), "件数与金额分开落库");
        assertEquals(ITEM_ID, captor.getValue().getOrderItemId());
    }

    @Test
    @DisplayName("退款单号前缀是 RF，与整单退的 AS 分得清（两者金额口径不同，混用前缀没法一眼核账）")
    void refundNoHasOwnPrefix() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(itemMapper.selectList(any())).thenReturn(List.of(item(1)));
        when(itemMapper.reserveRefundQuantity(ITEM_ID, 1)).thenReturn(1);

        Map<String, Object> vo = service.applyPartial("TR-1", request(ITEM_ID, 1));

        assertTrue(((String) vo.get("refundNo")).startsWith("RF"), "退款单号前缀应为 RF：" + vo.get("refundNo"));
    }

    // ==================== 状态流转 ====================

    @Test
    @DisplayName("部分退（没退光）：订单保持原状态，已退金额累加 —— 不置 REFUNDED")
    void partialRefundKeepsOrderStatus() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(1777, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.approveIfApplied("RF-1")).thenReturn(1);
        when(refundOrderMapper.refundIfApproved("RF-1")).thenReturn(1);
        when(refundItemMapper.selectList(any())).thenReturn(List.of(refundItem(1, 1777)));
        when(itemMapper.accumulateRefundAmount(ITEM_ID, 1777)).thenReturn(1);
        // 商品钱没退光：结果条件不成立，订单状态保持不变
        when(refundOrderMapper.markOrderRefundedIfFullyRefunded("TR-1")).thenReturn(0);

        Map<String, Object> result = service.approvePartial("RF-1");

        assertEquals(RefundOrder.STATUS_REFUNDED, result.get("status"));
        assertEquals(TradeOrder.STATUS_PAID, result.get("orderStatus"), "部分退未退光时订单保持原状态");
        // 已退金额靠数据库原子加法累加，不在应用层读-加-写（并发会丢一笔）
        verify(refundOrderMapper, times(1)).accumulateOrderRefunded("TR-1", 1777);
        verify(itemMapper, times(1)).accumulateRefundAmount(ITEM_ID, 1777);
        verify(skuMapper, times(1)).increaseStock(11L, 1);
    }

    @Test
    @DisplayName("退完（商品钱退光）：订单转 REFUNDED")
    void fullRefundMovesOrderToRefunded() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(3554, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.approveIfApplied("RF-1")).thenReturn(1);
        when(refundOrderMapper.refundIfApproved("RF-1")).thenReturn(1);
        when(refundItemMapper.selectList(any())).thenReturn(List.of(refundItem(2, 3554)));
        when(itemMapper.accumulateRefundAmount(ITEM_ID, 3554)).thenReturn(1);
        when(refundOrderMapper.markOrderRefundedIfFullyRefunded("TR-1")).thenReturn(1);

        Map<String, Object> result = service.approvePartial("RF-1");

        assertEquals(TradeOrder.STATUS_REFUNDED, result.get("orderStatus"));
    }

    @Test
    @DisplayName("已发货订单的部分退款：只退钱不回补库存（货已出库，加回去就是超卖）")
    void shippedOrderPartialRefundRestoresNoStock() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(1777, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_SHIPPED));
        when(refundOrderMapper.approveIfApplied("RF-1")).thenReturn(1);
        when(refundOrderMapper.refundIfApproved("RF-1")).thenReturn(1);
        when(refundItemMapper.selectList(any())).thenReturn(List.of(refundItem(1, 1777)));
        when(itemMapper.accumulateRefundAmount(ITEM_ID, 1777)).thenReturn(1);

        service.approvePartial("RF-1");

        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("重复审批：条件更新 0 行 → 状态已变化，不重复累加已退金额")
    void repeatedApprovalIsRejected() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(1777, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.approveIfApplied("RF-1")).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.approvePartial("RF-1"));

        assertEquals("退款单状态已变化，请刷新后重试", error.getMessage());
        verify(refundOrderMapper, never()).accumulateOrderRefunded(anyString(), anyInt());
        verify(refundOrderMapper, never()).refundIfApproved(anyString());
    }

    @Test
    @DisplayName("行累加被上界条件挡住（要退的钱超过该行实付）：整笔回滚，不多付一分")
    void approveRejectsOverRefundOnItem() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(9999, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.approveIfApplied("RF-1")).thenReturn(1);
        when(refundOrderMapper.refundIfApproved("RF-1")).thenReturn(1);
        when(refundItemMapper.selectList(any())).thenReturn(List.of(refundItem(1, 9999)));
        when(itemMapper.accumulateRefundAmount(ITEM_ID, 9999)).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.approvePartial("RF-1"));

        assertEquals("退款金额超出该行实付，退款未完成", error.getMessage());
        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    // ==================== 运费 ====================

    @Test
    @DisplayName("运费不退：部分退款一律 0，即便这一单确实收过 10 元运费")
    void partialRefundNeverReturnsFreight() {
        TradeOrder freightOrder = order(TradeOrder.STATUS_PAID);
        freightOrder.setFreightAmount(1000);
        when(orderMapper.selectOne(any())).thenReturn(freightOrder);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(4)));
        when(itemMapper.reserveRefundQuantity(ITEM_ID, 1)).thenReturn(1);

        Map<String, Object> vo = service.applyPartial("TR-1", request(ITEM_ID, 1));

        assertEquals(0, vo.get("freightAmount"), "部分退不退运费：剩下的商品还要继续送");
        // 单价 1000 × 4 件，无优惠 → 退 1 件 = floor(4000 × 1 / 4) = 1000，一分运费都不带
        assertEquals(1000, vo.get("goodsAmount"), "退的只有商品钱");
        assertEquals(1000, vo.get("amount"), "退款总额 = 商品钱 + 0");
    }

    @Test
    @DisplayName("运费退：只有「整单退光 + 未发货」这一种情况才把 10 元整笔退回")
    void freightRefundedOnlyForWholeUnshippedOrder() {
        TradeOrder freightOrder = order(TradeOrder.STATUS_PAID);
        freightOrder.setFreightAmount(1000);
        when(orderMapper.selectOne(any())).thenReturn(freightOrder);
        TradeOrderItem onlyLine = item(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(onlyLine));
        when(itemMapper.reserveRefundQuantity(ITEM_ID, 1)).thenReturn(1);

        Map<String, Object> vo = service.applyPartial("TR-1", request(ITEM_ID, 1));

        assertEquals(1000, vo.get("freightAmount"), "整单退光且未发货：配送服务没开始，运费该一起退");
        assertEquals(1000, vo.get("goodsAmount"), "商品钱：单件 1000，无优惠");
        assertEquals(2000, vo.get("amount"), "退款总额 = 1000 商品钱 + 1000 运费，两列分开记、加总可核");
    }

    @Test
    @DisplayName("整单退（老路径）也把运费算进去：金额恒等于订单实付这条不变量必须继续成立")
    void wholeOrderAfterSaleAmountIncludesFreight() {
        // 引入运费之前：pay_amount == total_amount，所以 amount = total_amount 等价于 amount = 实付。
        // 引入运费之后要维持的是同一条不变量，而不是同一个字段
        TradeOrder freightOrder = order(TradeOrder.STATUS_PAID);
        freightOrder.setFreightAmount(1000);
        freightOrder.setPayAmount(4998);
        when(orderMapper.selectOne(any())).thenReturn(freightOrder);
        when(afterSaleMapper.selectOne(any())).thenReturn(null);

        service.apply("TR-1", "不想要了");

        ArgumentCaptor<AfterSale> captor = ArgumentCaptor.forClass(AfterSale.class);
        verify(afterSaleMapper, times(1)).insert(captor.capture());
        assertEquals(4998, captor.getValue().getAmount(), "整单退金额 = 商品总额 3998 + 运费 1000 = 实付");
    }

    @Test
    @DisplayName("整单退（老路径）在无运费时金额与改动前逐字一致：3998")
    void wholeOrderAfterSaleWithoutFreightUnchanged() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.selectOne(any())).thenReturn(null);

        service.apply("TR-1", "不想要了");

        ArgumentCaptor<AfterSale> captor = ArgumentCaptor.forClass(AfterSale.class);
        verify(afterSaleMapper, times(1)).insert(captor.capture());
        assertEquals(3998, captor.getValue().getAmount(), "无运费订单：金额仍是商品总额，与改动前一致");
    }

    // ==================== 越权与入参 ====================

    @Test
    @DisplayName("别人的订单不能申请部分退款：403")
    void rejectsOtherUsersOrder() {
        TradeOrder other = order(TradeOrder.STATUS_PAID);
        other.setUserId(9999L);
        when(orderMapper.selectOne(any())).thenReturn(other);

        BizException error = assertThrows(BizException.class,
                () -> service.applyPartial("TR-1", request(ITEM_ID, 1)));

        assertEquals(403, error.getCode());
        verify(itemMapper, never()).reserveRefundQuantity(anyLong(), anyInt());
    }

    @Test
    @DisplayName("待支付 / 已退款订单不能申请部分退款")
    void rejectsUnrefundableStatus() {
        for (String status : List.of(TradeOrder.STATUS_PENDING_PAY, TradeOrder.STATUS_REFUNDED)) {
            when(orderMapper.selectOne(any())).thenReturn(order(status));

            BizException error = assertThrows(BizException.class,
                    () -> service.applyPartial("TR-1", request(ITEM_ID, 1)));

            assertTrue(error.getMessage().contains(status), error.getMessage());
        }
        verify(itemMapper, never()).reserveRefundQuantity(anyLong(), anyInt());
    }

    @Test
    @DisplayName("明细不属于本单：拒绝，且不去占位")
    void rejectsForeignOrderItem() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(itemMapper.selectList(any())).thenReturn(List.of(item(1)));

        BizException error = assertThrows(BizException.class,
                () -> service.applyPartial("TR-1", request(999L, 1)));

        assertTrue(error.getMessage().startsWith("订单明细不存在"), error.getMessage());
        verify(itemMapper, never()).reserveRefundQuantity(anyLong(), anyInt());
    }

    @Test
    @DisplayName("退款原因空：拒绝（与整单退同一套文案）")
    void rejectsEmptyReason() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));

        BizException error = assertThrows(BizException.class, () -> service.applyPartial("TR-1",
                new AfterSaleService.PartialRefundRequest("  ",
                        List.of(new AfterSaleService.PartialRefundRequest.ItemLine(ITEM_ID, 1)))));

        assertEquals("请填写退款原因", error.getMessage());
    }

    // ==================== 驳回放回占位 ====================

    @Test
    @DisplayName("驳回：状态推进成功后才把占住的件数放回去（顺序反了会把余量放大成可退超的口子）")
    void rejectReleasesReservedQuantity() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(1777, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.rejectIfApplied("RF-1", "已拆封")).thenReturn(1);
        when(refundItemMapper.selectList(any())).thenReturn(List.of(refundItem(1, 1777)));
        when(itemMapper.releaseRefundQuantity(ITEM_ID, 1)).thenReturn(1);

        Map<String, Object> result = service.rejectPartial("RF-1", " 已拆封 ");

        assertEquals(RefundOrder.STATUS_REJECTED, result.get("status"));
        verify(itemMapper, times(1)).releaseRefundQuantity(ITEM_ID, 1);
    }

    @Test
    @DisplayName("驳回状态推进失败：一件都不放回（否则驳回两次就放出两倍的余量）")
    void rejectDoesNotReleaseWhenStateChanged() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(1777, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.rejectIfApplied(anyString(), anyString())).thenReturn(0);

        assertThrows(BizException.class, () -> service.rejectPartial("RF-1", "已拆封"));

        verify(itemMapper, never()).releaseRefundQuantity(anyLong(), anyInt());
    }

    @Test
    @DisplayName("越权商家审批部分退款：403，不动任何计数")
    void rejectsForeignMerchant() {
        UserContext.set(new UserContext.LoginUser(OTHER_MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(1777, 0));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));

        BizException error = assertThrows(BizException.class, () -> service.approvePartial("RF-1"));

        assertEquals(403, error.getCode());
        verify(refundOrderMapper, never()).approveIfApplied(anyString());
    }

    @Test
    @DisplayName("商家列表：只查本店的部分退款单，时间倒序")
    void merchantRefundListFiltersByMerchant() {
        switchToMerchant();
        when(refundOrderMapper.selectList(any())).thenReturn(List.of(refund(1777, 0)));

        List<Map<String, Object>> list = service.merchantRefundList();

        assertEquals(1, list.size());
        ArgumentCaptor<Wrapper<RefundOrder>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(refundOrderMapper, times(1)).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment();
        assertTrue(sql.contains("merchant_id"), "必须按 merchant_id 过滤：" + sql);
        assertTrue(sql.toLowerCase().contains("order by"), "必须按申请时间倒序：" + sql);
    }

    // ==================== 订单侧：已退金额与状态 ====================

    @Test
    @DisplayName("订单已退金额 = 商品钱 + 退的运费（两个数各记一列，累加的是它们的和）")
    void accumulatedOrderRefundIncludesFreight() {
        switchToMerchant();
        when(refundOrderMapper.selectOne(any())).thenReturn(refund(999, 1000));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(refundOrderMapper.approveIfApplied("RF-1")).thenReturn(1);
        when(refundOrderMapper.refundIfApproved("RF-1")).thenReturn(1);
        when(refundItemMapper.selectList(any())).thenReturn(List.of(refundItem(1, 999)));
        when(itemMapper.accumulateRefundAmount(ITEM_ID, 999)).thenReturn(1);

        service.approvePartial("RF-1");

        verify(refundOrderMapper, times(1)).accumulateOrderRefunded("TR-1", 1999);
    }

    // ==================== fixture ====================

    private void switchToMerchant() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
    }

    private AfterSaleService.PartialRefundRequest request(Long orderItemId, int quantity) {
        return new AfterSaleService.PartialRefundRequest("不想要了",
                List.of(new AfterSaleService.PartialRefundRequest.ItemLine(orderItemId, quantity)));
    }

    private TradeOrder order(String status) {
        TradeOrder order = new TradeOrder();
        order.setId(1L);
        order.setOrderNo("TR-1");
        order.setUserId(USER_ID);
        order.setMerchantId(MERCHANT_ID);
        order.setTotalAmount(3998);
        order.setPayAmount(3998);
        order.setDiscountAmount(0);
        order.setFreightAmount(0);
        order.setRefundedAmount(0);
        order.setStatus(status);
        order.setCreateTime(LocalDateTime.now());
        return order;
    }

    /** 单价 1000 分、给定数量、无优惠的明细行 */
    private TradeOrderItem item(int quantity) {
        TradeOrderItem item = new TradeOrderItem();
        item.setId(ITEM_ID);
        item.setOrderNo("TR-1");
        item.setSkuId(11L);
        item.setProductId(5L);
        item.setSkuCode("SKU-A");
        item.setSpecDesc("红/L");
        item.setPrice(1000);
        item.setQuantity(quantity);
        item.setItemAmount(1000 * quantity);
        item.setDiscountAmount(0);
        item.setRefundedQuantity(0);
        item.setRefundedAmount(0);
        return item;
    }

    private RefundOrder refund(int goodsAmount, int freightAmount) {
        RefundOrder refund = new RefundOrder();
        refund.setId(1L);
        refund.setRefundNo("RF-1");
        refund.setOrderNo("TR-1");
        refund.setUserId(USER_ID);
        refund.setMerchantId(MERCHANT_ID);
        refund.setGoodsAmount(goodsAmount);
        refund.setFreightAmount(freightAmount);
        refund.setAmount(goodsAmount + freightAmount);
        refund.setReason("不想要了");
        refund.setStatus(RefundOrder.STATUS_APPLIED);
        refund.setRemark("");
        refund.setCreateTime(LocalDateTime.now());
        return refund;
    }

    private RefundItem refundItem(int quantity, int amount) {
        RefundItem item = new RefundItem();
        item.setId(1L);
        item.setRefundNo("RF-1");
        item.setOrderNo("TR-1");
        item.setOrderItemId(ITEM_ID);
        item.setSkuId(11L);
        item.setQuantity(quantity);
        item.setAmount(amount);
        item.setCreateTime(LocalDateTime.now());
        return item;
    }
}
