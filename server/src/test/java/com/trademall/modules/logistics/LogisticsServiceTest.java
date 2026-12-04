package com.trademall.modules.logistics;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.logistics.entity.OrderLogisticsTrace;
import com.trademall.modules.logistics.mapper.OrderLogisticsTraceMapper;
import com.trademall.modules.logistics.service.LogisticsService;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 物流轨迹的三条硬规则：
 * <ol>
 *   <li><b>看不了别人的物流</b>：轨迹里带着城市与时间，能拼出收件人的作息，比订单详情更敏感；</li>
 *   <li><b>没发货就没有物流</b>：SHIPPED / COMPLETED 之外一律拒绝，且拒绝要发生在写库之前；</li>
 *   <li><b>追加轨迹不改订单状态</b>：状态只由发货与确认收货推进，轨迹只是旁证。</li>
 * </ol>
 *
 * <p>「并发下唯一闸门是 SQL 里的状态条件」这件事没法用 Mock 证明（内嵌 SELECT 在真库上才跑），
 * 所以这里断言的是<b>调用的是那条带条件的语句</b> + <b>它返回 0 行时抛错而不是假装成功</b>。
 */
class LogisticsServiceTest {

    private static final Long USER_ID = 7001L;
    private static final Long OTHER_USER_ID = 7002L;
    private static final Long MERCHANT_ID = 8001L;
    private static final Long OTHER_MERCHANT_ID = 8002L;
    private static final String ORDER_NO = "TR-9001";

    private final OrderLogisticsTraceMapper traceMapper = mock(OrderLogisticsTraceMapper.class);
    private final TradeOrderMapper orderMapper = mock(TradeOrderMapper.class);

    private final LogisticsService service = new LogisticsService(traceMapper, orderMapper);

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, TradeOrder.class);
        TableInfoHelper.initTableInfo(assistant, OrderLogisticsTrace.class);
        TableInfoHelper.initTableInfo(assistant, Product.class);
    }

    @BeforeEach
    void setUp() {
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    // ==================== 买家查：归属校验 ====================

    @Test
    @DisplayName("买家查自己的物流：带出快递信息与轨迹，轨迹按时间正序")
    void ownerSeesOwnTracesInChronologicalOrder() {
        TradeOrder order = order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED);
        order.setExpressCompany("顺丰速运");
        order.setTrackingNo("SF1234567890");
        when(orderMapper.selectOne(any())).thenReturn(order);
        when(traceMapper.selectList(any())).thenReturn(List.of(
                trace("2026-01-03T09:00:00", "【杭州转运中心】已发出"),
                trace("2026-01-02T18:00:00", "【杭州转运中心】已收入")));

        Map<String, Object> vo = service.tracesOfMine(ORDER_NO);

        assertEquals("顺丰速运", vo.get("expressCompany"));
        assertEquals("SF1234567890", vo.get("trackingNo"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> traces = (List<Map<String, Object>>) vo.get("traces");
        assertEquals(2, traces.size());

        // 排序必须交给 SQL：物流是一条时间线，倒序读等于把故事讲反
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<OrderLogisticsTrace>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(traceMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment().toUpperCase();
        assertTrue(sql.contains("ORDER BY TRACE_TIME ASC"), "轨迹必须按时间正序：" + sql);
        assertTrue(sql.contains("ORDER BY TRACE_TIME ASC , ID ASC")
                        || sql.contains("ID ASC"),
                "同一秒内的两条轨迹要有稳定次序（补录时很常见）：" + sql);
    }

    @Test
    @DisplayName("看别人的物流：403，且一条轨迹都不查（拒绝要发生在读数据之前）")
    void cannotSeeOthersTraces() {
        when(orderMapper.selectOne(any())).thenReturn(order(OTHER_USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED));

        BizException error = assertThrows(BizException.class, () -> service.tracesOfMine(ORDER_NO));

        assertEquals(403, error.getCode());
        assertEquals("无权查看该订单的物流", error.getMessage());
        verify(traceMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("订单不存在：404（而不是空轨迹列表 —— 那会让调用方以为「这单还没物流」）")
    void missingOrderIs404() {
        when(orderMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.tracesOfMine(ORDER_NO));

        assertEquals(404, error.getCode());
        verify(traceMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("未登录查物流：401")
    void anonymousCannotSeeTraces() {
        UserContext.clear();

        assertEquals(401, assertThrows(BizException.class, () -> service.tracesOfMine(ORDER_NO)).getCode());
    }

    @Test
    @DisplayName("没发货的订单：物流页返回空轨迹 + 空快递信息，不报错（「还没发货」本身是有效答案）")
    void paidOrderHasNoTracesYet() {
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_PAID));
        when(traceMapper.selectList(any())).thenReturn(List.of());

        Map<String, Object> vo = service.tracesOfMine(ORDER_NO);

        assertEquals("", vo.get("expressCompany"));
        assertEquals("", vo.get("trackingNo"));
        assertEquals(TradeOrder.STATUS_PAID, vo.get("orderStatus"));
        assertTrue(((List<?>) vo.get("traces")).isEmpty());
    }

    // ==================== 商家追加 ====================

    @Test
    @DisplayName("未发货（PAID）不能追加轨迹：一条都不写库 —— 没发货就没有物流")
    void cannotAppendTraceBeforeShipping() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_PAID));

        BizException error = assertThrows(BizException.class,
                () -> service.append(ORDER_NO, null, "已揽收", "杭州"));

        assertTrue(error.getMessage().contains("只有已发货的订单可以追加物流轨迹"), error.getMessage());
        verify(traceMapper, never()).insertIfShipped(anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("PENDING_PAY / CANCELLED / REFUNDED 同样拒绝追加：只有 SHIPPED 与 COMPLETED 有物流")
    void appendRejectsEveryNonShippedStatus() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));

        for (String status : List.of(TradeOrder.STATUS_PENDING_PAY, TradeOrder.STATUS_CANCELLED,
                TradeOrder.STATUS_TIMEOUT, TradeOrder.STATUS_REFUNDED)) {
            when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, status));
            assertThrows(BizException.class,
                    () -> service.append(ORDER_NO, null, "已揽收", "杭州"), status);
        }
        verify(traceMapper, never()).insertIfShipped(anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("已发货可以追加：走的是带状态条件的那条 INSERT（并发语义靠它，不靠先查后插）")
    void appendedWhenShipped() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED));
        when(traceMapper.insertIfShipped(anyString(), any(), anyString(), anyString())).thenReturn(1);
        when(traceMapper.selectList(any())).thenReturn(List.of());

        service.append(ORDER_NO, LocalDateTime.of(2026, 1, 5, 9, 0, 0), "【杭州】已揽收", "杭州");

        // 只有带 WHERE status IN ('SHIPPED','COMPLETED') 的那条语句能保证「查与写之间被退款」也不出错
        verify(traceMapper, times(1)).insertIfShipped(
                anyString(), any(), anyString(), anyString());
        // 追加轨迹不动订单状态：整个方法里没有一次订单写入
        verify(orderMapper, never()).shipIfPaid(anyString(), anyString(), anyString());
        verify(orderMapper, never()).confirmIfShipped(anyString());
    }

    @Test
    @DisplayName("已完成（COMPLETED）的订单仍可补录轨迹：补录历史轨迹是常态，不该被状态挡掉")
    void appendAllowedOnCompleted() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_COMPLETED));
        when(traceMapper.insertIfShipped(anyString(), any(), anyString(), anyString())).thenReturn(1);
        when(traceMapper.selectList(any())).thenReturn(List.of());

        service.append(ORDER_NO, null, "已签收", "杭州");

        verify(traceMapper, times(1)).insertIfShipped(anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("读到已发货、写入时状态却被改掉（发货后退款）：0 行 → 报错，而不是假装追加成功")
    void appendDetectsConcurrentStateChange() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED));
        when(traceMapper.insertIfShipped(anyString(), any(), anyString(), anyString())).thenReturn(0);

        BizException error = assertThrows(BizException.class,
                () -> service.append(ORDER_NO, null, "已揽收", "杭州"));

        assertTrue(error.getMessage().contains("订单状态已变化"), error.getMessage());
    }

    @Test
    @DisplayName("别的商家不能给这单追加轨迹：403，且一条都不写")
    void foreignMerchantCannotAppend() {
        UserContext.set(new UserContext.LoginUser(OTHER_MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED));

        BizException error = assertThrows(BizException.class,
                () -> service.append(ORDER_NO, null, "已揽收", "杭州"));

        assertEquals(403, error.getCode());
        verify(traceMapper, never()).insertIfShipped(anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("状态描述必填且限长：空串与超长都要在写库前拒掉（超长在 MySQL 上会截断成查不到的脏数据）")
    void statusDescIsValidated() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED));

        assertEquals("状态描述不能为空",
                assertThrows(BizException.class, () -> service.append(ORDER_NO, null, "  ", "杭州")).getMessage());
        assertEquals("状态描述不能超过 100 字",
                assertThrows(BizException.class,
                        () -> service.append(ORDER_NO, null, "x".repeat(101), "杭州")).getMessage());
        verify(traceMapper, never()).insertIfShipped(anyString(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("不填 traceTime 时取当前时间：商家最常见的操作是「刚扫完就录」，不该逼他手打时间")
    void traceTimeDefaultsToNow() {
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
        when(orderMapper.selectOne(any())).thenReturn(order(USER_ID, MERCHANT_ID, TradeOrder.STATUS_SHIPPED));
        when(traceMapper.insertIfShipped(anyString(), any(), anyString(), anyString())).thenReturn(1);
        when(traceMapper.selectList(any())).thenReturn(List.of());

        LocalDateTime before = LocalDateTime.now().minusSeconds(1);
        service.append(ORDER_NO, null, "已揽收", "杭州");

        ArgumentCaptor<LocalDateTime> timeCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(traceMapper).insertIfShipped(anyString(), timeCaptor.capture(), anyString(), anyString());
        assertTrue(timeCaptor.getValue().isAfter(before), "未传时间时应取当前时间：" + timeCaptor.getValue());
    }

    private TradeOrder order(Long userId, Long merchantId, String status) {
        TradeOrder order = new TradeOrder();
        order.setOrderNo(ORDER_NO);
        order.setUserId(userId);
        order.setMerchantId(merchantId);
        order.setStatus(status);
        order.setCreateTime(LocalDateTime.of(2026, 1, 1, 10, 0, 0));
        return order;
    }

    private OrderLogisticsTrace trace(String time, String desc) {
        OrderLogisticsTrace trace = new OrderLogisticsTrace();
        trace.setOrderNo(ORDER_NO);
        trace.setTraceTime(LocalDateTime.parse(time));
        trace.setStatusDesc(desc);
        trace.setLocation("杭州");
        trace.setCreateTime(LocalDateTime.parse(time));
        return trace;
    }
}
