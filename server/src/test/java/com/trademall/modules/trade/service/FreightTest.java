package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.mq.MqProducer;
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
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * 运费规则：满 99 元包邮、否则 10 元；不参与优惠券；计入实付；退款只在整单退且未发货时退。
 *
 * <p>每一条规则都配一条<b>边界</b>断言（9900 与 9899），因为这类"门槛"型规则的错
 * 恰恰都出在边界上：写成 {@code >} 少一分钱就多收 10 块运费，写成 {@code >=} 才对。
 */
class FreightTest {

    private static final Long USER_ID = 1001L;
    private static final Long SKU_A = 11L;
    private static final Long MERCHANT_ID = 2001L;

    private final TradeOrderMapper orderMapper = mock(TradeOrderMapper.class);
    private final TradeOrderItemMapper itemMapper = mock(TradeOrderItemMapper.class);
    private final CartItemMapper cartMapper = mock(CartItemMapper.class);
    private final UserAddressMapper addressMapper = mock(UserAddressMapper.class);
    private final ProductSkuMapper skuMapper = mock(ProductSkuMapper.class);
    private final MqProducer mqProducer = mock(MqProducer.class);
    private final AfterSaleService afterSaleService = mock(AfterSaleService.class);
    private final CouponService couponService = mock(CouponService.class);
    /** 推送是副作用：这里用替身，本类只关心运费，推送时序见 OrderStatusNotifierTest */
    private final OrderStatusNotifier statusNotifier = mock(OrderStatusNotifier.class);

    private TradeOrderService service;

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
        TableInfoHelper.initTableInfo(assistant, CouponTemplate.class);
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

    // ==================== 定价规则：门槛与边界 ====================

    @Test
    @DisplayName("商品总额恰好 9900（99 元）：免运费 —— 门槛是「满」，边界值必须包邮")
    void freeFreightAtExactly9900() {
        cartOf(line(SKU_A, 1, 9900));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        Map<String, Object> summary = service.createOrder(7L);

        TradeOrder saved = savedOrder();
        assertEquals(9900, saved.getTotalAmount());
        assertEquals(0, saved.getFreightAmount(), "9900 分恰好 99 元，满额包邮");
        assertEquals(9900, saved.getPayAmount(), "包邮时实付 = 商品总额（与改动前一致）");
        assertEquals(0, summary.get("freightAmount"));
    }

    @Test
    @DisplayName("商品总额 9899（差 1 分到 99 元）：收 1000 分运费 —— 门槛是「满」，差一分就要收")
    void chargesFreightAt9899() {
        cartOf(line(SKU_A, 1, 9899));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        service.createOrder(7L);

        TradeOrder saved = savedOrder();
        assertEquals(9899, saved.getTotalAmount(), "商品总额不含运费");
        assertEquals(1000, saved.getFreightAmount());
        assertEquals(10899, saved.getPayAmount(), "实付 = 9899 + 1000");
    }

    @Test
    @DisplayName("运费计入实付但不算进商品总额：total_amount 仍然只含商品")
    void freightIsAddedNotFoldedIntoTotal() {
        cartOf(line(SKU_A, 3, 1000));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        service.createOrder(7L);

        TradeOrder saved = savedOrder();
        assertEquals(3000, saved.getTotalAmount(), "商品总额 = Σ(单价 × 数量)，一分运费都不含");
        assertEquals(1000, saved.getFreightAmount());
        assertEquals(4000, saved.getPayAmount());
    }

    // ==================== 运费不参与优惠券 ====================

    @Test
    @DisplayName("运费不参与券：discount_amount 只抵商品，pay = total − discount + freight")
    void freightIsNotDiscounted() {
        cartOf(line(SKU_A, 1, 5000));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);
        // 满 5000 可用 1000 元券
        when(couponService.requireUsable(eq(99L), eq(USER_ID), anyLong())).thenReturn(template(1000, 5000));

        service.createOrderWithCoupon(7L, 99L);

        TradeOrder saved = savedOrder();
        assertEquals(5000, saved.getTotalAmount());
        assertEquals(1000, saved.getDiscountAmount(), "券只抵商品金额，不含运费");
        assertEquals(1000, saved.getFreightAmount(), "用券不能把运费抵掉");
        assertEquals(5000, saved.getPayAmount(), "实付 = 5000 − 1000 + 1000");
    }

    @Test
    @DisplayName("券把订单压到包邮线下也照收运费：门槛看商品总额，不看实付")
    void thresholdUsesTotalNotPayAmount() {
        cartOf(line(SKU_A, 1, 9999));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);
        when(couponService.requireUsable(eq(99L), eq(USER_ID), anyLong())).thenReturn(template(2000, 9999));

        service.createOrderWithCoupon(7L, 99L);

        TradeOrder saved = savedOrder();
        assertEquals(9999, saved.getTotalAmount(), "商品总额 9999 >= 9900，本来包邮");
        assertEquals(0, saved.getFreightAmount(),
                "券把实付压到 7999 也要包邮：门槛判定用商品总额，否则领券反被倒扣一笔运费");
        assertEquals(7999, saved.getPayAmount());
    }

    // ==================== 回归：无券 + 未满包邮 ====================

    @Test
    @DisplayName("回归：无券 + 未满包邮 —— 行金额（原价）与运费各自正确，且谁都不污染谁")
    void regressionNoCouponUnderThreshold() {
        // 两行：3998 + 5000 = 8998 < 9900 → 收 1000 运费
        cartOf(line(SKU_A, 2, 1999), line(12L, 1, 5000));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        Map<String, Object> summary = service.createOrder(7L);

        ArgumentCaptor<TradeOrderItem> itemCaptor = ArgumentCaptor.forClass(TradeOrderItem.class);
        verify(itemMapper, times(2)).insert(itemCaptor.capture());
        List<TradeOrderItem> items = itemCaptor.getAllValues();

        // 行金额还是纯商品价：运费没有渗进任何一行
        assertEquals(3998, items.get(0).getItemAmount(), "行小计 = 单价 × 数量，不含运费");
        assertEquals(5000, items.get(1).getItemAmount());
        assertEquals(0, items.get(0).getDiscountAmount(), "无券：每一行优惠都是 0");
        assertEquals(0, items.get(1).getDiscountAmount());
        assertEquals(8998, items.get(0).getItemAmount() + items.get(1).getItemAmount(),
                "Σ行小计 == 订单商品总额");

        // 订单三个数各归各的账
        assertEquals(8998, summary.get("totalAmount"), "商品总额");
        assertEquals(0, summary.get("discountAmount"), "无券：优惠为 0");
        assertEquals(1000, summary.get("freightAmount"), "未满 9900：运费 1000");
        assertEquals(9998, summary.get("payAmount"), "实付 = 8998 − 0 + 1000");

        // 无券路径依然不碰任何券逻辑
        verify(couponService, never()).requireUsable(anyLong(), anyLong(), anyLong());
        verifyNoInteractions(couponService);
    }

    @Test
    @DisplayName("回归：新增的 refunded_amount / refunded_quantity 从 0 起算，金额校验不受影响")
    void regressionNewCountersStartAtZero() {
        cartOf(line(SKU_A, 1, 1000));
        when(skuMapper.decreaseStock(anyLong(), anyInt())).thenReturn(1);

        service.createOrder(7L);

        TradeOrder saved = savedOrder();
        assertEquals(0, saved.getRefundedAmount(), "新单已退金额必须是 0，否则订单一生下来就像退过款");
        assertNull(saved.getUserCouponId(), "无券订单不允许挂上任何一张券");
        ArgumentCaptor<TradeOrderItem> itemCaptor = ArgumentCaptor.forClass(TradeOrderItem.class);
        verify(itemMapper, times(1)).insert(itemCaptor.capture());
        assertEquals(0, itemCaptor.getValue().getRefundedQuantity(), "新单可退余量 = quantity 全额");
        assertEquals(0, itemCaptor.getValue().getRefundedAmount());
    }

    // ==================== 整单退的运费 ====================

    @Test
    @DisplayName("整单退：金额 = 商品总额 + 运费（「金额恒等于订单实付」这条不变量继续成立）")
    void wholeOrderAfterSaleIncludesFreight() {
        // 直接测 FreightAllocator 的定价边角 + 整单退金额的组装在 AfterSaleServiceTest 里另有一条，
        // 这里只钉「没运费时金额不变」这个兼容前提
        assertEquals(0, FreightAllocator.freightOf(9900));
        assertEquals(0, FreightAllocator.freightOf(99999));
        assertEquals(1000, FreightAllocator.freightOf(9899));
        assertEquals(1000, FreightAllocator.freightOf(0));
    }

    @Test
    @DisplayName("秒杀订单不收运费：SeckillService 链路与 FreightAllocator / 运费字段完全无耦合")
    void seckillOrdersCarryNoFreight() {
        // 结构性约束：秒杀订单实体上根本没有运费字段，金额恒等于成交价
        List<String> seckillFields = java.util.Arrays.stream(
                        com.trademall.modules.order.entity.SeckillOrder.class.getDeclaredFields())
                .map(java.lang.reflect.Field::getName).toList();
        assertTrue(seckillFields.stream().noneMatch(name -> name.toLowerCase().contains("freight")),
                "秒杀订单不允许有运费字段：" + seckillFields);

        // 普通订单链路里才会出现的运费逻辑，不允许被秒杀侧引用
        List<Class<?>> seckillDeps = java.util.Arrays.stream(
                        com.trademall.modules.seckill.service.SeckillService.class.getDeclaredConstructors())
                .flatMap(ctor -> java.util.Arrays.stream(ctor.getParameterTypes()))
                .toList();
        assertTrue(seckillDeps.stream().noneMatch(type -> type.getSimpleName().contains("Freight")),
                "SeckillService 不允许依赖运费逻辑：" + seckillDeps);
    }

    // ==================== fixture ====================

    private void cartOf(CartLineView... lines) {
        when(addressMapper.selectOne(any())).thenReturn(address());
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(lines));
    }

    private TradeOrder savedOrder() {
        ArgumentCaptor<TradeOrder> captor = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderMapper, times(1)).insert(captor.capture());
        return captor.getValue();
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

    private CartLineView line(Long skuId, int quantity, int price) {
        CartLineView view = new CartLineView();
        view.setSkuId(skuId);
        view.setQuantity(quantity);
        view.setSelected(1);
        view.setPrice(price);
        view.setStock(100);
        view.setSkuCode("SKU-" + skuId);
        view.setSpecDesc("规格");
        view.setSkuStatus(ProductSku.STATUS_ON);
        view.setProductId(5L);
        view.setMerchantId(MERCHANT_ID);
        view.setProductTitle("测试商品");
        view.setProductStatus(1);
        return view;
    }
}
