package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 售后退款：一单一条、状态机不可逆、以及最要紧的两条 ——
 * 越权商家既看不到也处理不了别人家的退款单，发货后的退款只退钱不退货。
 */
class AfterSaleServiceTest {

    private static final Long MERCHANT_ID = 2001L;
    private static final Long OTHER_MERCHANT_ID = 2002L;
    private static final Long USER_ID = 1001L;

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
        TableInfoHelper.initTableInfo(assistant, AfterSale.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrder.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrderItem.class);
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

    @Test
    @DisplayName("申请退款：金额取订单总额（整单退），状态 APPLIED，退款单号前缀 AS")
    void applyCreatesWholeOrderRefund() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.selectOne(any())).thenReturn(null);

        Map<String, Object> vo = service.apply("TR-1", "  不想要了  ");

        assertEquals(AfterSale.STATUS_APPLIED, vo.get("status"));
        ArgumentCaptor<AfterSale> captor = ArgumentCaptor.forClass(AfterSale.class);
        verify(afterSaleMapper, times(1)).insert(captor.capture());
        AfterSale saved = captor.getValue();
        assertTrue(saved.getAfterSaleNo().startsWith("AS"), "退款单号前缀应为 AS：" + saved.getAfterSaleNo());
        assertEquals(3998, saved.getAmount());
        assertEquals("不想要了", saved.getReason());
        assertEquals(MERCHANT_ID, saved.getMerchantId());
        assertEquals(USER_ID, saved.getUserId());
        // 归属直接抄订单：不再走 明细→SKU→SPU 反查
        verify(itemMapper, never()).selectList(any());
        verify(skuMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("申请退款：退款单的商家来自订单快照，订单商家为空时不猜（退款单落 null，审批必然 403）")
    void applyCopiesOrderMerchantIdVerbatim() {
        TradeOrder order = order(TradeOrder.STATUS_PAID);
        order.setMerchantId(OTHER_MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(order);
        when(afterSaleMapper.selectOne(any())).thenReturn(null);

        service.apply("TR-1", "不想要了");

        ArgumentCaptor<AfterSale> captor = ArgumentCaptor.forClass(AfterSale.class);
        verify(afterSaleMapper, times(1)).insert(captor.capture());
        assertEquals(OTHER_MERCHANT_ID, captor.getValue().getMerchantId());
    }

    @Test
    @DisplayName("待支付订单不能申请退款：还没付的钱没有退款概念")
    void applyRejectsPendingPayOrder() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PENDING_PAY));

        BizException error = assertThrows(BizException.class, () -> service.apply("TR-1", "不想要了"));

        assertEquals("当前订单状态（PENDING_PAY）不支持退款", error.getMessage());
        verify(afterSaleMapper, never()).insert(any(AfterSale.class));
    }

    @Test
    @DisplayName("已取消 / 已超时 / 已退款：一律不支持再次申请")
    void applyRejectsClosedAndRefundedOrders() {
        for (String status : List.of(TradeOrder.STATUS_CANCELLED, TradeOrder.STATUS_TIMEOUT,
                TradeOrder.STATUS_REFUNDED)) {
            when(orderMapper.selectOne(any())).thenReturn(order(status));

            BizException error = assertThrows(BizException.class, () -> service.apply("TR-1", "不想要了"));

            assertTrue(error.getMessage().contains(status), "文案里要带状态：" + error.getMessage());
        }
    }

    @Test
    @DisplayName("同一订单重复申请：服务层前置拦截，不让唯一索引抛 DuplicateKeyException")
    void applyRejectsDuplicateApplication() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_REJECTED));

        BizException error = assertThrows(BizException.class, () -> service.apply("TR-1", "还是要退"));

        assertEquals("该订单已提交过退款申请", error.getMessage());
        verify(afterSaleMapper, never()).insert(any(AfterSale.class));
    }

    @Test
    @DisplayName("退款原因空 / 超长：都被拒")
    void applyValidatesReason() {
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));

        assertEquals("请填写退款原因",
                assertThrows(BizException.class, () -> service.apply("TR-1", "   ")).getMessage());
        assertEquals("退款原因不能超过 200 字",
                assertThrows(BizException.class, () -> service.apply("TR-1", "退".repeat(201))).getMessage());
        verify(afterSaleMapper, never()).insert(any(AfterSale.class));
    }

    @Test
    @DisplayName("别人的订单不能申请退款：403")
    void applyRejectsOtherUsersOrder() {
        TradeOrder other = order(TradeOrder.STATUS_PAID);
        other.setUserId(9999L);
        when(orderMapper.selectOne(any())).thenReturn(other);

        BizException error = assertThrows(BizException.class, () -> service.apply("TR-1", "不想要了"));

        assertEquals(403, error.getCode());
        assertEquals("无权操作该订单", error.getMessage());
    }

    @Test
    @DisplayName("未登录申请退款：401")
    void applyRejectsAnonymous() {
        UserContext.clear();

        BizException error = assertThrows(BizException.class, () -> service.apply("TR-1", "不想要了"));

        assertEquals(401, error.getCode());
        verify(orderMapper, never()).selectOne(any());
    }

    @Test
    @DisplayName("审批通过（未发货）：订单转 REFUNDED 并逐条回补库存")
    void approveRefundsAndRestoresStockForPaidOrder() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(itemMapper.selectList(any())).thenReturn(List.of(item()));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.approveIfApplied("AS-1")).thenReturn(1);
        when(afterSaleMapper.refundIfApproved("AS-1")).thenReturn(1);
        when(orderMapper.markRefunded("TR-1")).thenReturn(1);

        Map<String, Object> result = service.approve("AS-1");

        assertEquals(AfterSale.STATUS_REFUNDED, result.get("status"));
        assertEquals(3998, result.get("amount"));
        verify(afterSaleMapper, times(1)).approveIfApplied("AS-1");
        verify(afterSaleMapper, times(1)).refundIfApproved("AS-1");
        verify(orderMapper, times(1)).markRefunded("TR-1");
        verify(skuMapper, times(1)).increaseStock(11L, 2);
    }


    @Test
    @DisplayName("审批通过后推 REFUNDED 给买家（商家点的是审批，收消息的必须是订单所有者）")
    void approveNotifiesOrderOwner() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(itemMapper.selectList(any())).thenReturn(List.of(item()));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.approveIfApplied("AS-1")).thenReturn(1);
        when(afterSaleMapper.refundIfApproved("AS-1")).thenReturn(1);
        when(orderMapper.markRefunded("TR-1")).thenReturn(1);

        service.approve("AS-1");

        verify(statusNotifier, times(1)).notify("TR-1", USER_ID, TradeOrder.STATUS_REFUNDED);
    }

    @Test
    @DisplayName("审批被驳回不推：订单状态没变（REJECTED 是退款单的状态，不是订单的）")
    void rejectDoesNotNotify() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.rejectIfApplied(eq("AS-1"), anyString())).thenReturn(1);

        service.reject("AS-1", "不符合条件");

        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("审批步骤失败（条件更新 0 行）不推：事务要回滚，用户不能收到一条钱其实没退的「已退款」")
    void approveDoesNotNotifyWhenRefundStepFails() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.approveIfApplied("AS-1")).thenReturn(1);
        when(afterSaleMapper.refundIfApproved("AS-1")).thenReturn(0);

        assertThrows(BizException.class, () -> service.approve("AS-1"));

        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("审批通过（已发货）：订单转 REFUNDED，但库存不回补 —— 货已经在路上了")
    void approveDoesNotRestoreStockForShippedOrder() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(itemMapper.selectList(any())).thenReturn(List.of(item()));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_SHIPPED));
        when(afterSaleMapper.approveIfApplied("AS-1")).thenReturn(1);
        when(afterSaleMapper.refundIfApproved("AS-1")).thenReturn(1);
        when(orderMapper.markRefunded("TR-1")).thenReturn(1);

        service.approve("AS-1");

        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("重复审批：条件更新 0 行 → 提示状态已变化，不重复加库存")
    void approveRejectsStaleState() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_REFUNDED));
        when(itemMapper.selectList(any())).thenReturn(List.of(item()));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_REFUNDED));
        when(afterSaleMapper.approveIfApplied("AS-1")).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.approve("AS-1"));

        assertEquals("退款单状态已变化，请刷新后重试", error.getMessage());
        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
        verify(orderMapper, never()).markRefunded(anyString());
    }

    @Test
    @DisplayName("越权商家审批：403「无权处理该退款单」，不读订单也不动库存")
    void approveRejectsForeignMerchant() {
        UserContext.set(new UserContext.LoginUser(OTHER_MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));

        BizException error = assertThrows(BizException.class, () -> service.approve("AS-1"));

        assertEquals(403, error.getCode());
        assertEquals("无权处理该退款单", error.getMessage());
        verify(afterSaleMapper, never()).approveIfApplied(anyString());
    }

    @Test
    @DisplayName("退款单不存在：404")
    void approveRejectsMissingAfterSale() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.approve("AS-NONE"));

        assertEquals(404, error.getCode());
    }

    @Test
    @DisplayName("驳回：APPLIED → REJECTED 并写入备注")
    void rejectWritesRemark() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.rejectIfApplied("AS-1", "已拆封")).thenReturn(1);

        Map<String, Object> result = service.reject("AS-1", " 已拆封 ");

        assertEquals(AfterSale.STATUS_REJECTED, result.get("status"));
        verify(afterSaleMapper, times(1)).rejectIfApplied("AS-1", "已拆封");
    }

    @Test
    @DisplayName("重复驳回：条件更新 0 行 → 状态已变化（REJECTED 是终态）")
    void rejectRejectsStaleState() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_REJECTED));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_PAID));
        when(afterSaleMapper.rejectIfApplied(eq("AS-1"), anyString())).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.reject("AS-1", "再驳一次"));

        assertEquals("退款单状态已变化，请刷新后重试", error.getMessage());
    }

    @Test
    @DisplayName("商家列表：只查本店的退款单，时间倒序")
    void merchantListFiltersByMerchant() {
        switchToMerchant();
        when(afterSaleMapper.selectList(any())).thenReturn(List.of(existingAfterSale(AfterSale.STATUS_APPLIED)));

        List<Map<String, Object>> list = service.merchantList();

        assertEquals(1, list.size());
        ArgumentCaptor<Wrapper<AfterSale>> captor = wrapperCaptor();
        verify(afterSaleMapper, times(1)).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("merchant_id"), "商家列表必须按 merchant_id 过滤：" + sql);
        assertTrue(sql.toLowerCase().contains("order by"), "必须按申请时间倒序：" + sql);
        assertTrue(paramsOf(captor.getValue()).containsValue(MERCHANT_ID));
    }

    @Test
    @DisplayName("归属以订单为准：退款单快照写着本店，但订单其实属于别家 → 仍按无权处理（快照说了不算）")
    void approveUsesOrderMerchantNotAfterSaleSnapshot() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        TradeOrder otherStoreOrder = order(TradeOrder.STATUS_PAID);
        otherStoreOrder.setMerchantId(OTHER_MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(otherStoreOrder);

        BizException error = assertThrows(BizException.class, () -> service.approve("AS-1"));

        assertEquals(403, error.getCode());
        assertEquals("无权处理该退款单", error.getMessage());
        verify(afterSaleMapper, never()).approveIfApplied(anyString());
        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("订单商家为空（历史脏数据）：按无权处理，不放行")
    void approveRejectsWhenOrderHasNoMerchant() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        TradeOrder orphan = order(TradeOrder.STATUS_PAID);
        orphan.setMerchantId(null);
        when(orderMapper.selectOne(any())).thenReturn(orphan);

        BizException error = assertThrows(BizException.class, () -> service.approve("AS-1"));

        assertEquals(403, error.getCode());
        assertEquals("无权处理该退款单", error.getMessage());
    }

    @Test
    @DisplayName("退款单挂着不存在的订单：403，不当它是「无主」而放行")
    void approveRejectsWhenOrderMissing() {
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(orderMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.approve("AS-1"));

        assertEquals(403, error.getCode());
        assertEquals("无权处理该退款单", error.getMessage());
        verify(afterSaleMapper, never()).approveIfApplied(anyString());
    }

    @Test
    @DisplayName("SHIPPED 退款：现在能靠真实状态机造出来（先发货再申请），审核通过只退钱不回补库存")
    void shippedOrderRefundRestoresNoStock() {
        TradeOrder shipped = order(TradeOrder.STATUS_SHIPPED);
        shipped.setShipTime(LocalDateTime.now());
        when(orderMapper.selectOne(any())).thenReturn(shipped);
        when(afterSaleMapper.selectOne(any())).thenReturn(null);

        Map<String, Object> vo = service.apply("TR-1", "收到了但不想要");

        assertEquals(AfterSale.STATUS_APPLIED, vo.get("status"));
        switchToMerchant();
        when(afterSaleMapper.selectOne(any())).thenReturn(existingAfterSale(AfterSale.STATUS_APPLIED));
        when(afterSaleMapper.approveIfApplied("AS-1")).thenReturn(1);
        when(afterSaleMapper.refundIfApproved("AS-1")).thenReturn(1);
        when(orderMapper.markRefunded("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item()));

        Map<String, Object> result = service.approve("AS-1");

        assertEquals(AfterSale.STATUS_REFUNDED, result.get("status"));
        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    private void switchToMerchant() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
    }

    private TradeOrder order(String status) {
        TradeOrder order = new TradeOrder();
        order.setId(1L);
        order.setOrderNo("TR-1");
        order.setUserId(USER_ID);
        order.setMerchantId(MERCHANT_ID);
        order.setTotalAmount(3998);
        order.setPayAmount(3998);
        order.setStatus(status);
        order.setCreateTime(LocalDateTime.now());
        return order;
    }

    private AfterSale existingAfterSale(String status) {
        AfterSale afterSale = new AfterSale();
        afterSale.setId(1L);
        afterSale.setAfterSaleNo("AS-1");
        afterSale.setOrderNo("TR-1");
        afterSale.setUserId(USER_ID);
        afterSale.setMerchantId(MERCHANT_ID);
        afterSale.setAmount(3998);
        afterSale.setReason("不想要了");
        afterSale.setStatus(status);
        afterSale.setRemark("");
        afterSale.setCreateTime(LocalDateTime.now());
        return afterSale;
    }

    private TradeOrderItem item() {
        TradeOrderItem item = new TradeOrderItem();
        item.setId(1L);
        item.setOrderNo("TR-1");
        item.setSkuId(11L);
        item.setProductId(5L);
        item.setSkuCode("SKU-A");
        item.setSpecDesc("红/L");
        item.setPrice(1999);
        item.setQuantity(2);
        item.setItemAmount(3998);
        return item;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<AfterSale>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getSqlSegment();
    }

    private Map<String, Object> paramsOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
    }
}
