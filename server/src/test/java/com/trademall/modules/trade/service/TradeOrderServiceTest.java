package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.mq.MqProducer;
import com.trademall.common.mq.MqTopics;
import com.trademall.modules.address.entity.UserAddress;
import com.trademall.modules.address.mapper.UserAddressMapper;
import com.trademall.modules.cart.entity.CartItem;
import com.trademall.modules.cart.mapper.CartItemMapper;
import com.trademall.modules.cart.vo.CartLineView;
import com.trademall.modules.coupon.entity.CouponTemplate;
import com.trademall.modules.coupon.service.CouponService;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 普通订单：金额算法、快照、清购物车只清本次那几行、以及「任何一条扣不动库存就整单失败」。
 *
 * <p>事务回滚本身由 Spring 保证（这里没有容器），所以能断言的是：抛错、不删购物车、不发关单消息；
 * 状态流转全部走条件 UPDATE，单测断言的是「按哪条路径走」，真正的并发语义靠数据库行锁。
 */
class TradeOrderServiceTest {

    private static final Long USER_ID = 1001L;
    private static final Long SKU_A = 11L;
    private static final Long SKU_B = 12L;
    private static final Long SKU_UNCHECKED = 13L;
    private static final Long MERCHANT_ID = 2001L;
    private static final Long OTHER_MERCHANT_ID = 2002L;

    private final TradeOrderMapper orderMapper = mock(TradeOrderMapper.class);
    private final TradeOrderItemMapper itemMapper = mock(TradeOrderItemMapper.class);
    private final CartItemMapper cartMapper = mock(CartItemMapper.class);
    private final UserAddressMapper addressMapper = mock(UserAddressMapper.class);
    private final ProductSkuMapper skuMapper = mock(ProductSkuMapper.class);
    private final MqProducer mqProducer = mock(MqProducer.class);
    private final AfterSaleService afterSaleService = mock(AfterSaleService.class);
    private final CouponService couponService = mock(CouponService.class);
    /** 推送是副作用：这里用替身，只断言「什么时候推、推给谁、推的什么状态」，推送实现本身见 OrderStatusNotifierTest */
    private final OrderStatusNotifier statusNotifier = mock(OrderStatusNotifier.class);

    private TradeOrderService service;

    /** 没有 Spring 上下文时 MyBatis-Plus 的 lambda 列缓存是空的，手动注册表信息才能生成 SQL 片段 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, CartItem.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrder.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrderItem.class);
        TableInfoHelper.initTableInfo(assistant, AfterSale.class);
        TableInfoHelper.initTableInfo(assistant, UserAddress.class);
        TableInfoHelper.initTableInfo(assistant, ProductSku.class);
        TableInfoHelper.initTableInfo(assistant, Product.class);
        TableInfoHelper.initTableInfo(assistant, com.trademall.modules.coupon.entity.CouponTemplate.class);
        TableInfoHelper.initTableInfo(assistant, com.trademall.modules.coupon.entity.UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        service = new TradeOrderService(orderMapper, itemMapper, cartMapper, addressMapper, skuMapper,
                mqProducer, afterSaleService, couponService, statusNotifier);
        ReflectionTestUtils.setField(service, "orderTimeoutSeconds", 1800);
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("下单成功：金额 = Σ(价格×数量)，地址与规格快照进订单，只删本次结算的购物车行")
    void createOrderSnapshotsAmountAndClearsOnlyCheckedLines() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(
                line(SKU_A, 2, 1999, 1), line(SKU_B, 1, 5000, 1), line(SKU_UNCHECKED, 3, 100, 0)));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        Map<String, Object> summary = service.createOrder(7L);

        assertEquals(8998, summary.get("totalAmount"));
        assertEquals(2, summary.get("skuCount"));
        assertEquals(TradeOrder.STATUS_PENDING_PAY, summary.get("status"));

        ArgumentCaptor<TradeOrder> orderCaptor = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderMapper, times(1)).insert(orderCaptor.capture());
        TradeOrder saved = orderCaptor.getValue();
        assertTrue(saved.getOrderNo().startsWith("TR"), "订单号前缀应为 TR：" + saved.getOrderNo());
        assertEquals(8998, saved.getTotalAmount());
        // 商品总额 8998 < 9900，未满包邮门槛 → 收 1000 分运费，实付 9998。
        // 改动前这里是 8998（那时没有运费）；金额公式本身没变，只是多了 freight 这一项
        assertEquals(9998, saved.getPayAmount());
        assertEquals(1000, saved.getFreightAmount(), "未满 9900 分必须收 10 元运费");
        assertEquals(TradeOrder.STATUS_PENDING_PAY, saved.getStatus());
        assertEquals(USER_ID, saved.getUserId());
        // 一单只属于一个店铺：商家由 SKU 反查出来，下单那一刻就固定下来
        assertEquals(MERCHANT_ID, saved.getMerchantId());
        // 地址是快照：之后用户改了地址，历史订单不能跟着变
        assertEquals("张三", saved.getReceiverName());
        assertEquals("13800001111", saved.getReceiverPhone());
        assertEquals("浙江省", saved.getProvince());
        assertEquals("杭州市", saved.getCity());
        assertEquals("西湖区", saved.getDistrict());
        assertEquals("文一西路 1 号", saved.getDetail());

        ArgumentCaptor<TradeOrderItem> itemCaptor = ArgumentCaptor.forClass(TradeOrderItem.class);
        verify(itemMapper, times(2)).insert(itemCaptor.capture());
        List<TradeOrderItem> items = itemCaptor.getAllValues();
        assertEquals(SKU_A, items.get(0).getSkuId());
        assertEquals(1999, items.get(0).getPrice());
        assertEquals(2, items.get(0).getQuantity());
        assertEquals(3998, items.get(0).getItemAmount());
        assertEquals("SKU-A", items.get(0).getSkuCode());
        assertEquals("红/L", items.get(0).getSpecDesc());
        assertEquals(5000, items.get(1).getItemAmount());
        items.forEach(item -> assertEquals(saved.getOrderNo(), item.getOrderNo()));

        verify(skuMapper, times(1)).decreaseStock(SKU_A, 2);
        verify(skuMapper, times(1)).decreaseStock(SKU_B, 1);
        // 没勾选的行不能被结算，更不该扣库存
        verify(skuMapper, never()).decreaseStock(eq(SKU_UNCHECKED), anyInt());

        ArgumentCaptor<Wrapper<CartItem>> cartCaptor = wrapperCaptor();
        verify(cartMapper, times(1)).delete(cartCaptor.capture());
        String sql = sqlOf(cartCaptor.getValue());
        assertTrue(sql.contains("user_id"), "删除购物车行必须带 user_id：" + sql);
        assertTrue(paramsOf(cartCaptor.getValue()).containsValue(USER_ID), "user_id 取值必须是当前用户");
        assertTrue(paramsOf(cartCaptor.getValue()).containsValue(SKU_A)
                        && paramsOf(cartCaptor.getValue()).containsValue(SKU_B),
                "只删本次结算的两个 SKU：" + paramsOf(cartCaptor.getValue()));
        assertFalse(paramsOf(cartCaptor.getValue()).containsValue(SKU_UNCHECKED),
                "未勾选的行必须留在购物车里");

        // 事务提交后才发延迟消息（单测里没有事务上下文 → 直接发），bizKey 就是订单号
        verify(mqProducer, times(1)).sendAsync(eq(MqTopics.TRADE_ORDER_TIMEOUT), eq(saved.getOrderNo()),
                any(), anyInt());
    }

    @Test
    @DisplayName("地址不属于自己：直接拒绝，不建订单也不动库存")
    void createOrderRejectsForeignAddress() {
        when(addressMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertEquals("收货地址不存在或不属于当前用户", error.getMessage());
        verify(orderMapper, never()).insert(any(TradeOrder.class));
        verify(skuMapper, never()).decreaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("购物车里没有勾选的商品：拒绝下单")
    void createOrderRejectsEmptySelection() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(line(SKU_A, 1, 100, 0)));

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertEquals("购物车里没有勾选的商品", error.getMessage());
        verify(orderMapper, never()).insert(any(TradeOrder.class));
    }

    @Test
    @DisplayName("某规格库存不足：整单失败，错误信息指明是哪个规格，购物车与关单消息都不动")
    void createOrderFailsWholeOrderWhenAnyStockShort() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(
                line(SKU_A, 1, 1999, 1), line(SKU_B, 1, 5000, 1)));
        when(skuMapper.decreaseStock(SKU_A, 1)).thenReturn(1);
        // 第二条扣不动：说明这个规格被别人买光了
        when(skuMapper.decreaseStock(SKU_B, 1)).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertTrue(error.getMessage().startsWith("规格库存不足"), error.getMessage());
        assertTrue(error.getMessage().contains("SKU-B"), "错误信息要指明规格：" + error.getMessage());
        // 事务回滚由 Spring 负责；这里断言的是「不继续往下做副作用」
        verify(cartMapper, never()).delete(any());
        verify(mqProducer, never()).sendAsync(anyString(), anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("商品已下架（SPU status=0）：拒绝下单")
    void createOrderRejectsOffShelfProduct() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        CartLineView offShelf = line(SKU_A, 1, 1999, 1);
        offShelf.setProductStatus(0);
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(offShelf));

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertTrue(error.getMessage().startsWith("商品已下架"));
        verify(skuMapper, never()).decreaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("SKU 已下架（status=0）：同样拒绝，即便 SPU 还在售")
    void createOrderRejectsOffShelfSku() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        CartLineView offShelf = line(SKU_A, 1, 1999, 1);
        offShelf.setSkuStatus(ProductSku.STATUS_OFF);
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(offShelf));

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertTrue(error.getMessage().startsWith("商品已下架"));
        verify(orderMapper, never()).insert(any(TradeOrder.class));
    }

    @Test
    @DisplayName("未登录下单：401，不查地址也不查购物车")
    void createOrderRejectsAnonymous() {
        UserContext.clear();

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertEquals(401, error.getCode());
        verify(addressMapper, never()).selectOne(any());
        verify(cartMapper, never()).selectCartLines(any());
    }

    @Test
    @DisplayName("跨店结算：一单里混了两个店铺的商品 → 整单拒绝，不建单、不扣库存、不发关单消息")
    void createOrderRejectsMultipleMerchants() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        CartLineView otherStore = line(SKU_B, 1, 5000, 1);
        otherStore.setMerchantId(OTHER_MERCHANT_ID);
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(line(SKU_A, 1, 1999, 1), otherStore));

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertEquals("购物车里包含多个店铺的商品，请分开结算", error.getMessage());
        verify(orderMapper, never()).insert(any(TradeOrder.class));
        verify(skuMapper, never()).decreaseStock(anyLong(), anyInt());
        verify(mqProducer, never()).sendAsync(anyString(), anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("商家缺失的购物车行（联查丢了 merchant_id）：同样拒绝，不静默塞一个空商家进订单")
    void createOrderRejectsUnknownMerchant() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        CartLineView noMerchant = line(SKU_B, 1, 5000, 1);
        noMerchant.setMerchantId(null);
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(noMerchant));

        BizException error = assertThrows(BizException.class, () -> service.createOrder(7L));

        assertEquals("购物车里包含多个店铺的商品，请分开结算", error.getMessage());
        verify(orderMapper, never()).insert(any(TradeOrder.class));
        verify(skuMapper, never()).decreaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("我的订单：只查当前用户，倒序且限制 50 条")
    void myOrdersFiltersByUserAndLimits() {
        when(orderMapper.selectList(any())).thenReturn(List.of(order(SKU_A, TradeOrder.STATUS_PAID)));

        List<Map<String, Object>> result = service.myOrders();

        assertEquals(1, result.size());
        ArgumentCaptor<Wrapper<TradeOrder>> captor = orderCaptor();
        verify(orderMapper, times(1)).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("user_id"), "我的订单必须按 user_id 过滤：" + sql);
        assertTrue(sql.toLowerCase().contains("order by"), "必须按时间倒序：" + sql);
        assertTrue(sql.contains("limit 50"), "不做分页，按上限截断：" + sql);
        assertTrue(paramsOf(captor.getValue()).containsValue(USER_ID));
    }

    @Test
    @DisplayName("订单详情：订单不存在 404")
    void detailRejectsMissingOrder() {
        when(orderMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.detailOfMine("TR-NONE"));

        assertEquals(404, error.getCode());
    }

    @Test
    @DisplayName("订单详情：别人的订单 403，且不读明细")
    void detailRejectsOtherUsersOrder() {
        TradeOrder other = order(SKU_A, TradeOrder.STATUS_PAID);
        other.setUserId(9999L);
        when(orderMapper.selectOne(any())).thenReturn(other);

        BizException error = assertThrows(BizException.class, () -> service.detailOfMine(other.getOrderNo()));

        assertEquals(403, error.getCode());
        assertEquals("无权查看该订单", error.getMessage());
        verify(itemMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("订单详情：明细随详情一起返回")
    void detailIncludesItems() {
        TradeOrder mine = order(SKU_A, TradeOrder.STATUS_PAID);
        when(orderMapper.selectOne(any())).thenReturn(mine);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        Map<String, Object> vo = service.detailOfMine(mine.getOrderNo());

        assertEquals(mine.getOrderNo(), vo.get("orderNo"));
        List<?> items = (List<?>) vo.get("items");
        assertEquals(1, items.size());
        assertEquals("红/L", ((Map<?, ?>) items.get(0)).get("specDesc"));
        assertNotNull(vo.get("payDeadline"), "详情要带支付截止时间，前端据此显示倒计时");
    }

    @Test
    @DisplayName("支付：PENDING_PAY 走条件更新，成功置 PAID")
    void payMovesPendingToPaid() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.payIfPending(anyString(), anyString())).thenReturn(1);

        Map<String, Object> result = service.pay("TR-1");

        assertEquals(TradeOrder.STATUS_PAID, result.get("status"));
        ArgumentCaptor<String> tradeNo = ArgumentCaptor.forClass(String.class);
        verify(orderMapper, times(1)).payIfPending(eq("TR-1"), tradeNo.capture());
        assertTrue(tradeNo.getValue().startsWith("PAY"), "模拟支付流水号：" + tradeNo.getValue());
    }

    @Test
    @DisplayName("重复支付：已 PAID 视为幂等成功，不再改库")
    void payIsIdempotentWhenAlreadyPaid() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));

        Map<String, Object> result = service.pay("TR-1");

        assertEquals(TradeOrder.STATUS_PAID, result.get("status"));
        assertEquals("订单已支付，无需重复支付", result.get("message"));
        verify(orderMapper, never()).payIfPending(anyString(), anyString());
    }

    @Test
    @DisplayName("超时关单后的订单不能支付：不存在「复活」路径")
    void payRejectsClosedOrder() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_TIMEOUT));

        BizException error = assertThrows(BizException.class, () -> service.pay("TR-1"));

        assertEquals("订单已关闭（TIMEOUT），无法支付", error.getMessage());
        verify(orderMapper, never()).payIfPending(anyString(), anyString());
    }

    @Test
    @DisplayName("支付时被并发抢先：条件更新 0 行 → 提示刷新，而不是假装成功")
    void payDetectsConcurrentStateChange() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.payIfPending(anyString(), anyString())).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.pay("TR-1"));

        assertEquals("订单状态已变化，请刷新后查看", error.getMessage());
    }

    @Test
    @DisplayName("用户取消：条件更新 1 行后才回补库存")
    void cancelRestoresStockOnlyAfterConditionalUpdate() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.cancelIfPending("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        Map<String, Object> result = service.cancel("TR-1");

        assertEquals(TradeOrder.STATUS_CANCELLED, result.get("status"));
        verify(skuMapper, times(1)).increaseStock(SKU_A, 2);
    }

    @Test
    @DisplayName("已支付的订单不能取消：不碰库存")
    void cancelRejectsPaidOrder() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));

        BizException error = assertThrows(BizException.class, () -> service.cancel("TR-1"));

        assertTrue(error.getMessage().startsWith("只有待支付的订单可以取消"), error.getMessage());
        verify(orderMapper, never()).cancelIfPending(anyString());
        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("超时关单：只有 PENDING_PAY 命中条件更新才回补库存")
    void timeoutOrderRestoresStockWhenPending() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.timeoutIfPending("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        assertTrue(service.timeoutOrder("TR-1"));

        verify(skuMapper, times(1)).increaseStock(SKU_A, 2);
    }

    @Test
    @DisplayName("超时关单：已支付订单命中 0 行，绝不关单也绝不回补库存")
    void timeoutOrderSkipsPaidOrder() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));
        when(orderMapper.timeoutIfPending("TR-1")).thenReturn(0);

        assertFalse(service.timeoutOrder("TR-1"));

        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("超时关单：已取消订单命中 0 行，不回补第二遍")
    void timeoutOrderSkipsCancelledOrder() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_CANCELLED));
        when(orderMapper.timeoutIfPending("TR-1")).thenReturn(0);

        assertFalse(service.timeoutOrder("TR-1"));

        verify(skuMapper, never()).increaseStock(anyLong(), anyInt());
    }

    @Test
    @DisplayName("超时关单：订单不存在时返回 false，不抛异常（延迟消息可能先于订单可见）")
    void timeoutOrderToleratesMissingOrder() {
        when(orderMapper.selectOne(any())).thenReturn(null);

        assertFalse(service.timeoutOrder("TR-NONE"));

        verify(orderMapper, never()).timeoutIfPending(anyString());
    }

    @Test
    @DisplayName("确认收货：SHIPPED 走条件更新，成功置 COMPLETED")
    void confirmReceiptMovesShippedToCompleted() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_SHIPPED));
        when(orderMapper.confirmIfShipped("TR-1")).thenReturn(1);

        Map<String, Object> result = service.confirmReceipt("TR-1");

        assertEquals(TradeOrder.STATUS_COMPLETED, result.get("status"));
        assertEquals("已确认收货", result.get("message"));
        verify(orderMapper, times(1)).confirmIfShipped("TR-1");
    }

    @Test
    @DisplayName("确认收货：订单还没发货 → 条件更新命中 0 行就抛错，不先查状态（并发下以 WHERE 为准）")
    void confirmReceiptRejectsUnshippedOrder() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));
        when(orderMapper.confirmIfShipped("TR-1")).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.confirmReceipt("TR-1"));

        assertEquals("只有已发货的订单可以确认收货", error.getMessage());
        verify(orderMapper, times(1)).confirmIfShipped("TR-1");
    }

    @Test
    @DisplayName("确认收货：别人的订单 403，不碰状态")
    void confirmReceiptRejectsOtherUsersOrder() {
        TradeOrder other = order(SKU_A, TradeOrder.STATUS_SHIPPED);
        other.setUserId(9999L);
        when(orderMapper.selectOne(any())).thenReturn(other);

        BizException error = assertThrows(BizException.class, () -> service.confirmReceipt("TR-1"));

        assertEquals(403, error.getCode());
        assertEquals("无权操作该订单", error.getMessage());
        verify(orderMapper, never()).confirmIfShipped(anyString());
    }

    @Test
    @DisplayName("确认收货：条件更新 0 行（并发下已被退款单抢走）→ 提示状态已变化，而不是假装完成")
    void confirmReceiptDetectsConcurrentStateChange() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_SHIPPED));
        when(orderMapper.confirmIfShipped("TR-1")).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.confirmReceipt("TR-1"));

        assertEquals("只有已发货的订单可以确认收货", error.getMessage());
    }

    @Test
    @DisplayName("发货：本店 PAID 订单 → 条件更新，返回 SHIPPED")
    void shipMovesPaidToShipped() {
        switchToMerchant(MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));
        when(orderMapper.shipIfPaid("TR-1", "", "")).thenReturn(1);

        Map<String, Object> result = service.ship("TR-1", null, null);

        assertEquals(TradeOrder.STATUS_SHIPPED, result.get("status"));
        assertEquals("已发货", result.get("message"));
        assertEquals("TR-1", result.get("orderNo"));
        verify(orderMapper, times(1)).shipIfPaid("TR-1", "", "");
    }

    @Test
    @DisplayName("发货：不是本店的订单 → 403「无权操作该订单」，不发不查状态")
    void shipRejectsForeignMerchant() {
        switchToMerchant(OTHER_MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));

        BizException error = assertThrows(BizException.class, () -> service.ship("TR-1", null, null));

        assertEquals(403, error.getCode());
        assertEquals("无权操作该订单", error.getMessage());
        verify(orderMapper, never()).shipIfPaid(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("发货：订单不存在 404")
    void shipRejectsMissingOrder() {
        switchToMerchant(MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.ship("TR-NONE", null, null));

        assertEquals(404, error.getCode());
        assertEquals("订单不存在", error.getMessage());
    }

    @Test
    @DisplayName("发货：非 PAID（已发货/已取消）→ 条件更新 0 行，抛错而不是重复发货")
    void shipRejectsNonPaidOrder() {
        switchToMerchant(MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.shipIfPaid("TR-1", "", "")).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.ship("TR-1", null, null));

        assertEquals("只有已支付未发货的订单可以发货", error.getMessage());
    }

    @Test
    @DisplayName("商家订单列表：只查本店（merchant_id 过滤），倒序且限制 50 条")
    void merchantOrdersFiltersByMerchantAndLimits() {
        switchToMerchant(MERCHANT_ID);
        when(orderMapper.selectList(any())).thenReturn(List.of(order(SKU_A, TradeOrder.STATUS_PAID)));

        List<Map<String, Object>> result = service.merchantOrders();

        assertEquals(1, result.size());
        ArgumentCaptor<Wrapper<TradeOrder>> captor = orderCaptor();
        verify(orderMapper, times(1)).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("merchant_id"), "商家订单列表必须按 merchant_id 过滤：" + sql);
        assertTrue(sql.toLowerCase().contains("order by"), "必须按时间倒序：" + sql);
        assertTrue(sql.contains("limit 50"), "不做分页，按上限截断：" + sql);
        assertTrue(paramsOf(captor.getValue()).containsValue(MERCHANT_ID), "取的是当前商家：" + paramsOf(captor.getValue()));
        assertFalse(paramsOf(captor.getValue()).containsValue(USER_ID), "不能误按 user_id 过滤");
    }

    @Test
    @DisplayName("订单详情：带出发货与完成时间（与 payTime 同格式），未流转时是空串")
    void detailExposesShipAndFinishTime() {
        TradeOrder mine = order(SKU_A, TradeOrder.STATUS_COMPLETED);
        mine.setPayTime(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        mine.setShipTime(LocalDateTime.of(2026, 1, 3, 3, 4, 5));
        mine.setFinishTime(LocalDateTime.of(2026, 1, 4, 3, 4, 5));
        when(orderMapper.selectOne(any())).thenReturn(mine);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        Map<String, Object> vo = service.detailOfMine(mine.getOrderNo());

        assertEquals("2026-01-03T03:04:05", vo.get("shipTime"));
        assertEquals("2026-01-04T03:04:05", vo.get("finishTime"));

        mine.setShipTime(null);
        mine.setFinishTime(null);
        Map<String, Object> pending = service.detailOfMine(mine.getOrderNo());
        assertEquals("", pending.get("shipTime"));
        assertEquals("", pending.get("finishTime"));
    }

    @Test
    @DisplayName("退款申请入口委派给退款服务：订单侧不重复实现一套规则")
    void applyAfterSaleDelegates() {
        when(afterSaleService.apply("TR-1", "不想要了")).thenReturn(Map.of("status", AfterSale.STATUS_APPLIED));

        Map<String, Object> result = service.applyAfterSale("TR-1", "不想要了");

        assertEquals(AfterSale.STATUS_APPLIED, result.get("status"));
        verify(afterSaleService, times(1)).apply("TR-1", "不想要了");
    }


    // ==================== 状态推送：推给谁、推什么、失败路径不推 ====================

    @Test
    @DisplayName("支付成功后推 PAID 给订单所有者（不是当前登录用户）")
    void payNotifiesOwnerWithPaidStatus() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.payIfPending(anyString(), anyString())).thenReturn(1);

        service.pay("TR-1");

        verify(statusNotifier, times(1)).notify("TR-1", USER_ID, TradeOrder.STATUS_PAID);
    }

    @Test
    @DisplayName("支付失败（条件更新 0 行）不推：状态没变，推一帧出去只会让前端白刷新")
    void payDoesNotNotifyWhenConditionalUpdateMisses() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.payIfPending(anyString(), anyString())).thenReturn(0);

        assertThrows(BizException.class, () -> service.pay("TR-1"));

        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("重复支付（幂等返回）不推：库里状态没变")
    void alreadyPaidDoesNotNotifyAgain() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));

        service.pay("TR-1");

        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("取消订单推 CANCELLED；取消被拒（已支付）时不推")
    void cancelNotifiesOnlyWhenItReallyHappens() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.cancelIfPending("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        service.cancel("TR-1");
        verify(statusNotifier, times(1)).notify("TR-1", USER_ID, TradeOrder.STATUS_CANCELLED);

        reset(statusNotifier);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));
        assertThrows(BizException.class, () -> service.cancel("TR-1"));
        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("超时关单推 TIMEOUT 给订单所有者（这条链路没有登录用户，收消息的人只能从订单上取）")
    void timeoutNotifiesOrderOwner() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.timeoutIfPending("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        service.timeoutOrder("TR-1");

        verify(statusNotifier, times(1)).notify("TR-1", USER_ID, TradeOrder.STATUS_TIMEOUT);
    }

    @Test
    @DisplayName("超时关单命中 0 行（订单已支付/已取消）不推：那一单的状态不是这次改的")
    void timeoutSkipsNotificationWhenNothingChanged() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));
        when(orderMapper.timeoutIfPending("TR-1")).thenReturn(0);

        service.timeoutOrder("TR-1");

        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("发货推 SHIPPED 给买家（当前登录的是商家，推错人等于把订单状态发给无关的人）")
    void shipNotifiesBuyerNotMerchant() {
        switchToMerchant(MERCHANT_ID);
        TradeOrder paid = order(SKU_A, TradeOrder.STATUS_PAID);
        paid.setUserId(USER_ID);
        when(orderMapper.selectOne(any())).thenReturn(paid);
        when(orderMapper.shipIfPaid(eq("TR-1"), anyString(), anyString())).thenReturn(1);

        service.ship("TR-1", "顺丰", "SF123");

        verify(statusNotifier, times(1)).notify("TR-1", USER_ID, TradeOrder.STATUS_SHIPPED);
    }

    @Test
    @DisplayName("发货失败（订单不是 PAID）不推")
    void shipDoesNotNotifyWhenConditionalUpdateMisses() {
        switchToMerchant(MERCHANT_ID);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        when(orderMapper.shipIfPaid(eq("TR-1"), anyString(), anyString())).thenReturn(0);

        assertThrows(BizException.class, () -> service.ship("TR-1", "", ""));

        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("确认收货推 COMPLETED；未发货时推不出去（条件更新 0 行）")
    void confirmReceiptNotifiesOnlyOnSuccess() {
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_SHIPPED));
        when(orderMapper.confirmIfShipped("TR-1")).thenReturn(1);

        service.confirmReceipt("TR-1");
        verify(statusNotifier, times(1)).notify("TR-1", USER_ID, TradeOrder.STATUS_COMPLETED);

        reset(statusNotifier);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PAID));
        when(orderMapper.confirmIfShipped("TR-1")).thenReturn(0);
        assertThrows(BizException.class, () -> service.confirmReceipt("TR-1"));
        verifyNoInteractions(statusNotifier);
    }

    @Test
    @DisplayName("下单本身不推：PENDING_PAY 是用户自己刚建的单，他知道状态")
    void createOrderDoesNotNotify() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(line(SKU_A, 1, 1999, 1)));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        service.createOrder(7L);

        verifyNoInteractions(statusNotifier);
    }

    // ==================== 优惠券：无券路径不变 / 带券路径 ====================

    @Test
    @DisplayName("无券下单（红线）：pay_amount 恒等于 total_amount，每行 discount_amount 都是 0，且不碰任何券")
    void createOrderWithoutCouponKeepsPayEqualToTotalAndZeroDiscount() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(
                line(SKU_A, 2, 1999, 1), line(SKU_B, 1, 5000, 1)));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        // 走的是与改动前完全相同的入口：createOrder(Long)
        Map<String, Object> summary = service.createOrder(7L);

        assertEquals(8998, summary.get("totalAmount"), "商品总额不受运费影响");
        // 8998 < 9900 未包邮 → 实付 = 8998 + 1000，商品总额与运费各归各的账
        assertEquals(9998, summary.get("payAmount"));
        assertEquals(1000, summary.get("freightAmount"));
        assertEquals(0, summary.get("discountAmount"));

        ArgumentCaptor<TradeOrder> orderCaptor = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderMapper, times(1)).insert(orderCaptor.capture());
        TradeOrder saved = orderCaptor.getValue();
        assertEquals(8998, saved.getTotalAmount());
        // 无券订单：实付 = 商品总额 + 运费，且优惠恒为 0 —— 运费不参与券，是加项不是抵扣
        assertEquals(saved.getTotalAmount() + saved.getFreightAmount(), saved.getPayAmount(),
                "无券订单：实付 = 商品总额 + 运费（优惠恒为 0）");
        assertEquals(0, saved.getDiscountAmount());
        assertNull(saved.getUserCouponId(), "无券订单不允许挂上任何一张券");

        ArgumentCaptor<TradeOrderItem> itemCaptor = ArgumentCaptor.forClass(TradeOrderItem.class);
        verify(itemMapper, times(2)).insert(itemCaptor.capture());
        for (TradeOrderItem item : itemCaptor.getAllValues()) {
            assertEquals(0, item.getDiscountAmount(), "无券订单每一行的优惠都必须是 0");
            assertEquals(item.getItemAmount(), item.getPrice() * item.getQuantity(), "行小计不受优惠影响");
        }

        // 券服务一次都不该被调用 —— 这是「无券路径上没有任何新分支执行」最直接的证据
        verifyNoInteractions(couponService);
    }

    @Test
    @DisplayName("无券下单：仍然只发一条关单消息、bizKey 是订单号（消息投递时机与内容不变）")
    void createOrderWithoutCouponStillSendsExactlyOneTimeoutMessage() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(line(SKU_A, 1, 1999, 1)));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        Map<String, Object> summary = service.createOrder(7L);

        verify(mqProducer, times(1)).sendAsync(eq(MqTopics.TRADE_ORDER_TIMEOUT),
                eq((String) summary.get("orderNo")), any(), anyInt());
        verifyNoInteractions(couponService);
    }

    @Test
    @DisplayName("带券下单：实付 = 总额 − 面额，订单记下券 ID，券在订单落库后被条件更新锁定")
    void createOrderWithCouponSeparatesTotalAndPay() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(
                line(SKU_A, 2, 1999, 1), line(SKU_B, 1, 5000, 1)));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);
        when(couponService.requireUsable(eq(99L), eq(USER_ID), anyLong())).thenReturn(template(1000, 5000));

        service.createOrderWithCoupon(7L, 99L);

        ArgumentCaptor<TradeOrder> orderCaptor = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderMapper, times(1)).insert(orderCaptor.capture());
        TradeOrder saved = orderCaptor.getValue();
        assertEquals(8998, saved.getTotalAmount(), "商品总额不受优惠影响");
        // 实付 = 8998 − 1000（券）+ 1000（运费，未满包邮）：券只抵商品，运费照收
        assertEquals(8998, saved.getPayAmount(), "实付 = 8998 − 1000 + 1000");
        assertEquals(1000, saved.getFreightAmount(), "运费不参与优惠券，不因用券而减免");
        assertEquals(1000, saved.getDiscountAmount());
        assertEquals(99L, saved.getUserCouponId());
        // 锁定必须带订单号：退券时靠它证明「锁的是这一单」
        verify(couponService, times(1)).lock(99L, USER_ID, saved.getOrderNo());
    }

    @Test
    @DisplayName("带券下单：各行分摊之和恰好等于订单优惠，尾差落在最后一行")
    void createOrderWithCouponAllocatesDiscountAcrossItems() {
        // 3998 / 5000，总额 8998，优惠 1000：按比例应为 444.32… 与 555.67…，向下取整后尾差 1 分归最后一行
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(
                line(SKU_A, 2, 1999, 1), line(SKU_B, 1, 5000, 1)));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);
        when(couponService.requireUsable(eq(99L), eq(USER_ID), anyLong())).thenReturn(template(1000, 5000));

        service.createOrderWithCoupon(7L, 99L);

        ArgumentCaptor<TradeOrderItem> itemCaptor = ArgumentCaptor.forClass(TradeOrderItem.class);
        verify(itemMapper, times(2)).insert(itemCaptor.capture());
        List<TradeOrderItem> items = itemCaptor.getAllValues();
        int sum = items.get(0).getDiscountAmount() + items.get(1).getDiscountAmount();
        assertEquals(1000, sum, "各行分摊之和必须等于订单总优惠，一分不差");
        assertEquals(444, items.get(0).getDiscountAmount());
        assertEquals(556, items.get(1).getDiscountAmount(), "尾差 1 分归最后一行");
        // 分摊只影响优惠列，行小计仍是原价
        assertEquals(3998, items.get(0).getItemAmount());
        assertEquals(5000, items.get(1).getItemAmount());
    }

    @Test
    @DisplayName("带券下单：券校验失败（不满足门槛等）时整单失败，不插订单、不扣库存、不发关单消息")
    void createOrderWithCouponRejectsUnusableCoupon() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(line(SKU_A, 1, 1999, 1)));
        when(couponService.requireUsable(eq(99L), eq(USER_ID), anyLong()))
                .thenThrow(new BizException("订单金额未达到使用门槛（满 5000 分可用）"));

        BizException error = assertThrows(BizException.class,
                () -> service.createOrderWithCoupon(7L, 99L));

        assertTrue(error.getMessage().startsWith("订单金额未达到使用门槛"), error.getMessage());
        verify(orderMapper, never()).insert(any(TradeOrder.class));
        verify(skuMapper, never()).decreaseStock(anyLong(), anyInt());
        verify(mqProducer, never()).sendAsync(anyString(), anyString(), any(), anyInt());
        verify(couponService, never()).lock(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("带券下单：券被并发抢先锁走（lock 命中 0 行）→ 整单抛错，不扣库存也不发关单消息")
    void createOrderWithCouponFailsWhenLockLosesRace() {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(line(SKU_A, 1, 1999, 1)));
        when(couponService.requireUsable(eq(99L), eq(USER_ID), anyLong())).thenReturn(template(1000, 0));
        doThrow(new BizException("优惠券不可用，请重新选择"))
                .when(couponService).lock(eq(99L), eq(USER_ID), anyString());

        BizException error = assertThrows(BizException.class,
                () -> service.createOrderWithCoupon(7L, 99L));

        assertEquals("优惠券不可用，请重新选择", error.getMessage());
        verify(skuMapper, never()).decreaseStock(anyLong(), anyInt());
        verify(mqProducer, never()).sendAsync(anyString(), anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("券状态机：支付成功核销（LOCKED → USED），无券订单支付时不碰券服务")
    void payConsumesCouponOnlyWhenOrderHasOne() {
        TradeOrder withCoupon = order(SKU_A, TradeOrder.STATUS_PENDING_PAY);
        withCoupon.setUserCouponId(99L);
        when(orderMapper.selectOne(any())).thenReturn(withCoupon);
        when(orderMapper.payIfPending(anyString(), anyString())).thenReturn(1);

        service.pay("TR-1");

        verify(couponService, times(1)).consume(99L, USER_ID, "TR-1");

        reset(couponService);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        service.pay("TR-1");
        verifyNoInteractions(couponService);
    }

    @Test
    @DisplayName("券状态机：用户取消订单退券（LOCKED → UNUSED），无券订单取消时不碰券服务")
    void cancelReleasesCouponOnlyWhenOrderHasOne() {
        TradeOrder withCoupon = order(SKU_A, TradeOrder.STATUS_PENDING_PAY);
        withCoupon.setUserCouponId(99L);
        when(orderMapper.selectOne(any())).thenReturn(withCoupon);
        when(orderMapper.cancelIfPending("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        service.cancel("TR-1");

        verify(couponService, times(1)).release(99L, USER_ID, "TR-1");

        reset(couponService);
        when(orderMapper.selectOne(any())).thenReturn(order(SKU_A, TradeOrder.STATUS_PENDING_PAY));
        service.cancel("TR-1");
        verifyNoInteractions(couponService);
    }

    @Test
    @DisplayName("券状态机：超时关单退券；已不存在的订单不会退券")
    void timeoutOrderReleasesCoupon() {
        TradeOrder withCoupon = order(SKU_A, TradeOrder.STATUS_PENDING_PAY);
        withCoupon.setUserCouponId(99L);
        when(orderMapper.selectOne(any())).thenReturn(withCoupon);
        when(orderMapper.timeoutIfPending("TR-1")).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item(SKU_A, 2, 1999)));

        assertTrue(service.timeoutOrder("TR-1"));

        verify(couponService, times(1)).release(99L, USER_ID, "TR-1");
    }

    private CouponTemplate template(int discountAmount, int thresholdAmount) {
        CouponTemplate template = new CouponTemplate();
        template.setId(9L);
        template.setTitle("满减券");
        template.setDiscountAmount(discountAmount);
        template.setThresholdAmount(thresholdAmount);
        template.setTotalCount(10);
        template.setIssuedCount(0);
        template.setLimitPerUser(1);
        template.setStatus(CouponTemplate.STATUS_AVAILABLE);
        template.setStartTime(LocalDateTime.now().minusDays(1));
        template.setEndTime(LocalDateTime.now().plusDays(1));
        return template;
    }

    private void switchToMerchant(Long merchantId) {
        UserContext.set(new UserContext.LoginUser(merchantId, "MERCHANT", "127.0.0.1"));
    }

    private UserAddress address() {
        UserAddress address = new UserAddress();
        address.setId(7L);
        address.setUserId(USER_ID);
        address.setReceiverName("张三");
        address.setReceiverPhone("13800001111");
        address.setProvince("浙江省");
        address.setCity("杭州市");
        address.setDistrict("西湖区");
        address.setDetail("文一西路 1 号");
        return address;
    }

    private CartLineView line(Long skuId, int quantity, int price, int selected) {
        CartLineView view = new CartLineView();
        view.setSkuId(skuId);
        view.setQuantity(quantity);
        view.setSelected(selected);
        view.setPrice(price);
        view.setStock(100);
        view.setSkuCode(skuId.equals(SKU_A) ? "SKU-A" : "SKU-B");
        view.setSpecDesc(skuId.equals(SKU_A) ? "红/L" : "蓝/M");
        view.setSkuStatus(ProductSku.STATUS_ON);
        view.setProductId(5L);
        view.setMerchantId(MERCHANT_ID);
        view.setProductTitle("测试商品");
        view.setProductStatus(1);
        return view;
    }

    private TradeOrder order(Long skuId, String status) {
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

    private TradeOrderItem item(Long skuId, int quantity, int price) {
        TradeOrderItem item = new TradeOrderItem();
        item.setId(1L);
        item.setOrderNo("TR-1");
        item.setSkuId(skuId);
        item.setProductId(5L);
        item.setSkuCode("SKU-A");
        item.setSpecDesc("红/L");
        item.setPrice(price);
        item.setQuantity(quantity);
        item.setItemAmount(price * quantity);
        return item;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<CartItem>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<TradeOrder>> orderCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getSqlSegment();
    }

    private Map<String, Object> paramsOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
    }
}
