package com.trademall.modules.seckill;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.trademall.common.context.UserContext;
import com.trademall.common.mq.MqProducer;
import com.trademall.common.mq.MqTopics;
import com.trademall.modules.activity.entity.FlashActivity;
import com.trademall.modules.activity.mapper.FlashActivityMapper;
import com.trademall.modules.activity.service.ActivityCacheVO;
import com.trademall.modules.activity.service.ActivityService;
import com.trademall.modules.coupon.service.CouponService;
import com.trademall.modules.order.entity.SeckillOrder;
import com.trademall.modules.order.mapper.SeckillOrderMapper;
import com.trademall.modules.order.service.OrderService;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.seckill.service.OrderStateNotifier;
import com.trademall.modules.seckill.service.SeckillService;
import com.trademall.modules.seckill.service.SeckillStockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 秒杀不参与优惠券 —— 这条商业规则在代码里的三个落点，逐条钉死。
 *
 * <p>规则本身：抢购价已经是平台补贴后的价格，再叠一张券等于同一件商品被补贴两次。
 *
 * <p>为什么用反射断言「依赖里没有优惠券」而不是只断言金额：
 * 断言金额只能证明<b>今天</b>这张券没被用掉；一旦将来有人往 {@code SeckillService} 或
 * {@code OrderService} 里注入 {@code CouponService}，金额断言仍然会绿（因为新代码可能只在某个
 * 分支里用券），而"这个类根本没有优惠券依赖"会立刻变红 —— 它挡住的是意图，不只是结果。
 */
class SeckillCouponExclusionTest {

    private static final Long USER_ID = 9003L;
    private static final Long ACTIVITY_ID = 9001L;

    private final ActivityService activityService = mock(ActivityService.class);
    private final SeckillStockService stockService = mock(SeckillStockService.class);
    private final OrderService orderService = mock(OrderService.class);
    private final OrderStateNotifier stateNotifier = mock(OrderStateNotifier.class);
    private final MqProducer mqProducer = mock(MqProducer.class);

    private final SeckillOrderMapper seckillOrderMapper = mock(SeckillOrderMapper.class);
    private final FlashActivityMapper activityMapper = mock(FlashActivityMapper.class);
    private final ProductMapper productMapper = mock(ProductMapper.class);

    @AfterEach
    void clear() {
        UserContext.clear();
    }

    private SeckillService seckillService() {
        return new SeckillService(activityService, stockService, orderService, stateNotifier, mqProducer);
    }

    private OrderService orderService() {
        OrderService service = new OrderService(seckillOrderMapper, activityMapper, productMapper,
                mock(SeckillStockService.class));
        ReflectionTestUtils.setField(service, "orderTimeoutSeconds", 30);
        return service;
    }

    // ==================== 结构层：依赖里根本没有券 ====================

    @Test
    @DisplayName("SeckillService 的依赖里没有 CouponService —— 秒杀链路上无处附着优惠券逻辑")
    void seckillServiceHasNoCouponDependency() {
        List<Class<?>> types = Arrays.stream(SeckillService.class.getDeclaredConstructors())
                .flatMap(ctor -> Arrays.stream(ctor.getParameterTypes()))
                .toList();
        assertFalse(types.contains(CouponService.class),
                "SeckillService 不允许注入 CouponService，实际依赖：" + types);
        // 也不允许出现"任何带 Coupon 的依赖"：换个名字注入同样等于把券挂上秒杀链路
        assertTrue(types.stream().noneMatch(type -> type.getSimpleName().contains("Coupon")),
                "SeckillService 的依赖里出现了 Coupon 相关类型：" + types);
    }

    @Test
    @DisplayName("SeckillService#seckill 只有一个入参（activityId）：调用方没有地方能把券塞进来")
    void seckillEntryPointTakesNoCouponArgument() {
        List<Method> entries = Arrays.stream(SeckillService.class.getMethods())
                .filter(m -> m.getName().equals("seckill"))
                .toList();
        assertEquals(1, entries.size(), "抢购入口只应有一个");
        Class<?>[] params = entries.get(0).getParameterTypes();
        assertEquals(1, params.length, "抢购入口只接收 activityId，不接受 couponId：" + Arrays.toString(params));
        assertEquals(Long.class, params[0]);
    }

    @Test
    @DisplayName("OrderService（秒杀订单创建方）的依赖里也没有 CouponService")
    void orderServiceHasNoCouponDependency() {
        Constructor<?>[] ctors = OrderService.class.getDeclaredConstructors();
        List<Class<?>> types = Arrays.stream(ctors)
                .flatMap(ctor -> Arrays.stream(ctor.getParameterTypes()))
                .toList();
        assertTrue(types.stream().noneMatch(type -> type.getSimpleName().contains("Coupon")),
                "秒杀订单的创建方不允许依赖优惠券：" + types);
    }

    @Test
    @DisplayName("SeckillOrder 实体上没有 userCouponId / discountAmount 字段 —— 券在数据库层就挂不上去")
    void seckillOrderHasNoCouponColumns() {
        List<String> fields = Arrays.stream(SeckillOrder.class.getDeclaredFields())
                .map(java.lang.reflect.Field::getName)
                .toList();
        assertFalse(fields.contains("userCouponId"), "秒杀订单不允许有券 ID 字段：" + fields);
        assertFalse(fields.contains("discountAmount"), "秒杀订单不允许有优惠字段：" + fields);
    }

    // ==================== 金额层：实付恒等于成交价 ====================

    @Test
    @DisplayName("秒杀订单 VO：pay_amount 恒等于 total_amount，且 discount_amount 恒为 0")
    void seckillOrderAmountsAreNeverDiscounted() {
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo("FM1");
        order.setUserId(USER_ID);
        order.setActivityId(ACTIVITY_ID);
        order.setProductId(9001L);
        order.setFlashPrice(39900);
        order.setStatus(SeckillOrder.STATUS_PENDING_PAY);
        order.setCreateTime(LocalDateTime.now());

        FlashActivity activity = new FlashActivity();
        activity.setId(ACTIVITY_ID);
        activity.setTitle("限时抢购");
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(productMapper.selectById(9001L)).thenReturn(null);

        Map<String, Object> vo = orderService().toVO(order);

        assertEquals(39900, vo.get("payAmount"));
        assertEquals(vo.get("totalAmount"), vo.get("payAmount"), "秒杀订单实付必须恒等于总额，不参与任何抵扣");
        assertEquals(0, vo.get("discountAmount"), "秒杀订单不允许有优惠");
        assertEquals(39900, vo.get("flashPrice"));
    }

    @Test
    @DisplayName("秒杀下单：不投递任何与优惠券相关的消息，MQ 只有一条「抢购下单」事件")
    void seckillPublishesNoCouponEvent() {
        UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
        when(activityService.detailForSeckill(ACTIVITY_ID)).thenReturn(activityVO());
        when(activityService.currentDbStock(ACTIVITY_ID)).thenReturn(100);
        when(stockService.trySeckill(ACTIVITY_ID, USER_ID, 1)).thenReturn(9L);

        Map<String, Object> response = seckillService().seckill(ACTIVITY_ID);

        assertEquals("QUEUING", response.get("state"));
        // 全链路只发一条抢购下单消息（三个参数的重载 = 无延迟档位），
        // 没有任何第二条消息（券的锁定 / 核销事件）被投递
        verify(mqProducer, org.mockito.Mockito.times(1))
                .sendAsync(org.mockito.ArgumentMatchers.eq(MqTopics.ORDER_CREATE),
                        any(), any());
        verify(mqProducer, never()).sendAsync(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
    }

    private ActivityCacheVO activityVO() {
        LocalDateTime now = LocalDateTime.now();
        return new ActivityCacheVO(
                ACTIVITY_ID, 9001L, 2001L, "限时抢购", "测试商品", "描述",
                39900, 89900, "#4f7cff", 100, 1,
                now.minusMinutes(10).format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                now.plusHours(1).format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                FlashActivity.STATUS_ONLINE);
    }
}
