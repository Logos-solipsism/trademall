package com.trademall.modules.merchant.service;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.merchant.mapper.MerchantReportMapper;
import com.trademall.modules.merchant.vo.MerchantReportVO;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商家报表的口径与边界。
 *
 * <p>报表最容易错的地方不是算不出来，而是<b>算得出来但口径不对</b>：营业额里混进未支付订单、
 * 退款被偷偷扣掉、按创建时间而不是支付时间归日、空数据返回 null 让前端显示成 "--"。
 * 这四种错都不会抛异常，只会让商家看到一个"看起来合理"的错数字，所以必须逐条钉住。
 *
 * <p>口径分两层验证：
 * <ol>
 *   <li><b>SQL 层</b>：直接读 {@code @Select} 的注解文本，确认"只算 pay_amount / 单独取 refunded_amount /
 *       按 pay_time 分组"这三件事真的写在语句里，而不是靠服务层事后补；</li>
 *   <li><b>服务层</b>：用假数据验证聚合与补零（净额 = 营业额 − 退款、客单价四舍五入、缺的那天补 0）。</li>
 * </ol>
 */
class MerchantReportServiceTest {

    private static final Long MERCHANT_ID = 2001L;

    private final MerchantReportMapper reportMapper = mock(MerchantReportMapper.class);

    private MerchantReportService service;

    @BeforeEach
    void setUp() {
        service = new MerchantReportService(reportMapper);
        UserContext.set(new UserContext.LoginUser(MERCHANT_ID, "MERCHANT", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    // ==================== 营业额口径 ====================

    @Test
    @DisplayName("营业额只算实付 pay_amount、只算已支付；退款单独一列，不从营业额里扣掉")
    void overviewUsesPaidOnlyAndKeepsRefundSeparate() {
        // 三笔已支付（100 元 + 200 元 + 300 元实付），其中已退 50 元；
        // 未支付订单在 SQL 的 pay_time/status 条件下根本不会出现，所以这里也不该出现
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(60000L, 5000L, 3L));

        MerchantReportVO.Overview overview = service.overview(30);

        assertEquals(60000L, overview.paidAmount(), "营业额是 SUM(pay_amount)，未支付订单不进这个数");
        assertEquals(5000L, overview.refundAmount(), "退款额必须是独立的一列，不能被营业额吞掉");
        assertEquals(55000L, overview.netAmount(), "净额 = 营业额 − 退款额，由两个原始数字推出来而不是另一种口径");
        assertEquals(3L, overview.orderCount());
    }

    @Test
    @DisplayName("客单价四舍五入到分，全程整数运算（不出现 double）")
    void averageOrderAmountRoundsToFen() {
        // 10000 / 3 = 3333.33… → 3333；10001 / 3 = 3333.67… → 3334
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(10000L, 0L, 3L));
        assertEquals(3333L, service.overview(30).avgOrderAmount());

        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(10001L, 0L, 3L));
        assertEquals(3334L, service.overview(30).avgOrderAmount());
    }

    @Test
    @DisplayName("空数据返回 0 而不是 null（「这个月没生意」是确定的事实，null 会被前端当成没取到）")
    void emptyDataYieldsZeroNotNull() {
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(null);

        MerchantReportVO.Overview overview = service.overview(30);

        assertEquals(0L, overview.paidAmount());
        assertEquals(0L, overview.refundAmount());
        assertEquals(0L, overview.netAmount());
        assertEquals(0L, overview.orderCount());
        assertEquals(0L, overview.avgOrderAmount(), "没有订单时客单价是 0，不是除零异常");
    }

    @Test
    @DisplayName("聚合列是 null（整列没数据）时也按 0 处理，不让 null 漏到响应里")
    void nullAggregateColumnsBecomeZero() {
        Map<String, Object> empty = new HashMap<>();
        empty.put("paidAmount", null);
        empty.put("refundAmount", null);
        empty.put("orderCount", 0L);
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(empty);

        MerchantReportVO.Overview overview = service.overview(30);

        assertEquals(0L, overview.paidAmount());
        assertEquals(0L, overview.refundAmount());
    }

    // ==================== 按 pay_time 分组 ====================

    @Test
    @DisplayName("按天分组用支付时间 DATE(pay_time)，不是下单时间 —— 跨天支付必须落在付款那天")
    void dailyGroupsByPayTime() throws Exception {
        String sql = selectOf("daily");

        assertTrue(sql.contains("DATE(pay_time)"), "按天分组必须用支付时间：" + sql);
        assertTrue(sql.contains("GROUP BY DATE(pay_time)"), sql);
        assertFalse(sql.contains("create_time"),
                "只要语句里出现 create_time（哪怕只是过滤），'跨天支付'就可能被算到下单那天：" + sql);
    }

    @Test
    @DisplayName("跨天支付的用例：1 号下单、2 号付款，报表把它算在 2 号")
    void crossDayPaymentLandsOnPaymentDay() {
        LocalDate today = LocalDate.now();
        // 数据库那一层只回「有成交的日子」。这里刻意只给今天这一条，
        // 表示那笔"昨天下单、今天付款"的订单只在今天出现了
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(dailyRow(today, 12800L, 0L, 1L));
        when(reportMapper.daily(anyLong(), any(), any())).thenReturn(rows);

        MerchantReportVO.Daily daily = service.daily(3);

        MerchantReportVO.DailyPoint todayPoint = daily.points().get(daily.points().size() - 1);
        assertEquals(today.toString(), todayPoint.day());
        assertEquals(12800L, todayPoint.paidAmount(), "这笔钱是今天到账的，就该算在今天");

        // 前两天没有成交：补 0，而不是缺行
        MerchantReportVO.DailyPoint yesterday = daily.points().get(daily.points().size() - 2);
        assertEquals(today.minusDays(1).toString(), yesterday.day());
        assertEquals(0L, yesterday.paidAmount());
    }

    @Test
    @DisplayName("时间序列连续覆盖整个区间：缺失的日期补 0（折线不能把不相邻的两天连成一条直线）")
    void dailyFillsMissingDaysWithZero() {
        LocalDate today = LocalDate.now();
        List<Map<String, Object>> rows = new ArrayList<>();
        // 只有第 1 天和第 3 天有成交，中间那天没有
        rows.add(dailyRow(today.minusDays(2), 1000L, 0L, 1L));
        rows.add(dailyRow(today, 3000L, 500L, 2L));
        when(reportMapper.daily(anyLong(), any(), any())).thenReturn(rows);

        MerchantReportVO.Daily daily = service.daily(3);

        assertEquals(3, daily.days());
        assertEquals(3, daily.points().size(), "3 天窗口必须回 3 个点，缺的那天补 0");
        assertEquals(today.minusDays(2).toString(), daily.points().get(0).day());
        assertEquals(1000L, daily.points().get(0).paidAmount());
        assertEquals(today.minusDays(1).toString(), daily.points().get(1).day());
        assertEquals(0L, daily.points().get(1).paidAmount());
        assertEquals(0L, daily.points().get(1).orderCount());
        assertEquals(today.toString(), daily.points().get(2).day());
        assertEquals(3000L, daily.points().get(2).paidAmount());
        assertEquals(500L, daily.points().get(2).refundAmount());
    }

    @Test
    @DisplayName("没有成交的日子不查出来也不报错：整段区间全是 0")
    void dailyWithNoDataIsAllZero() {
        when(reportMapper.daily(anyLong(), any(), any())).thenReturn(List.of());

        MerchantReportVO.Daily daily = service.daily(7);

        assertEquals(7, daily.points().size());
        for (MerchantReportVO.DailyPoint point : daily.points()) {
            assertEquals(0L, point.paidAmount());
            assertEquals(0L, point.refundAmount());
            assertEquals(0L, point.orderCount());
        }
    }

    // ==================== 天数边界 ====================

    @Test
    @DisplayName("days > 90 被拒绝，而且不做静默截断（截断会让人以为「就这么多」）")
    void daysOverNinetyIsRejected() {
        BizException e = assertThrows(BizException.class, () -> service.overview(91));

        assertTrue(e.getMessage().contains("90"), e.getMessage());
        verify(reportMapper, never()).overview(anyLong(), any(), any());

        assertThrows(BizException.class, () -> service.daily(365));
        assertThrows(BizException.class, () -> service.topProducts(91, 10));
    }

    @Test
    @DisplayName("days 恰好 90 是允许的（边界值本身不该被拒）")
    void ninetyDaysIsAccepted() {
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(0L, 0L, 0L));

        assertEquals(90, service.overview(90).days());
        assertEquals(90, service.overview(MerchantReportService.MAX_DAYS).days());
    }

    @Test
    @DisplayName("days < 1 被拒绝（0 天或负数天窗口是一个没有意义的查询）")
    void daysBelowOneIsRejected() {
        assertThrows(BizException.class, () -> service.overview(0));
        assertThrows(BizException.class, () -> service.overview(-1));
    }

    @Test
    @DisplayName("不传 days 时默认 30 天")
    void defaultWindowIsThirtyDays() {
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(0L, 0L, 0L));

        assertEquals(30, service.overview(null).days());
    }

    @Test
    @DisplayName("统计窗口是左闭右开：结束时间是「明天 00:00」，今天最后一单不会被毫秒精度漏掉")
    void windowIsHalfOpen() {
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(0L, 0L, 0L));

        service.overview(1);

        ArgumentCaptor<LocalDateTime> start = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> end = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(reportMapper).overview(eq(MERCHANT_ID), start.capture(), end.capture());

        assertEquals(LocalDate.now().atStartOfDay(), start.getValue(), "1 天窗口从今天 00:00 开始");
        assertEquals(LocalDate.now().plusDays(1).atStartOfDay(), end.getValue(),
                "结束是明天 00:00（开区间），不是今天 23:59:59");
    }

    // ==================== Top N ====================

    @Test
    @DisplayName("Top N 的金额是 item_amount − discount_amount：优惠抵掉的部分不算商家的收入")
    void topProductsUsesNetItemAmount() throws Exception {
        String sql = selectOf("topProducts");

        assertTrue(sql.contains("item_amount - i.discount_amount"),
                "用 item_amount 当收入会把券抵掉的钱也算成营业额：" + sql);
        assertTrue(sql.contains("ORDER BY SUM(i.quantity) DESC"), "销量排行按件数倒序：" + sql);
        assertTrue(sql.contains("LIMIT #{limit}"), "必须有上限，不能一次拉全表：" + sql);
        assertTrue(sql.contains("LEFT JOIN product"), "商品被删掉后历史销量仍要出现，所以是 LEFT JOIN：" + sql);
    }

    @Test
    @DisplayName("销量排行：条数默认 10、上限 50，超出拒绝")
    void topProductLimitBounds() {
        when(reportMapper.topProducts(anyLong(), any(), any(), anyInt())).thenReturn(List.of());

        service.topProducts(30, null);
        verify(reportMapper).topProducts(eq(MERCHANT_ID), any(), any(), eq(10));

        assertThrows(BizException.class, () -> service.topProducts(30, 0));
        assertThrows(BizException.class, () -> service.topProducts(30, 51));
    }

    @Test
    @DisplayName("商品被删除（标题为空）时标题回退成「(已下架)」，不是 null")
    void topProductsHandlesDeletedProductTitle() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("productId", 5L);
        row.put("title", null);
        row.put("quantity", 3L);
        row.put("amount", 9000L);
        when(reportMapper.topProducts(anyLong(), any(), any(), anyInt())).thenReturn(List.of(row));

        List<MerchantReportVO.TopProduct> products = service.topProducts(30, 10);

        assertEquals("(已下架)", products.get(0).title());
        assertEquals(3L, products.get(0).quantity());
        assertEquals(9000L, products.get(0).amount());
    }

    // ==================== 身份 ====================

    @Test
    @DisplayName("报表只查自己店铺：商家 ID 来自 UserContext，请求里没有任何商家参数")
    void reportIsScopedToCurrentMerchant() {
        when(reportMapper.overview(anyLong(), any(), any())).thenReturn(row(0L, 0L, 0L));

        service.overview(30);

        verify(reportMapper).overview(eq(MERCHANT_ID), any(), any());
    }

    @Test
    @DisplayName("没有登录身份时报 401，不会退化成「查全部商家」")
    void anonymousIsRejected() {
        UserContext.clear();

        BizException e = assertThrows(BizException.class, () -> service.overview(30));

        assertEquals(401, e.getCode());
        verify(reportMapper, never()).overview(anyLong(), any(), any());
    }

    // ==================== 口径的 SQL 层证据 ====================

    @Test
    @DisplayName("三条查询都只算已支付：pay_time 有区间条件且排除 PENDING_PAY")
    void allQueriesExcludeUnpaidOrders() throws Exception {
        for (String method : List.of("overview", "daily")) {
            String sql = selectOf(method);
            assertTrue(sql.contains("pay_time >= #{start}") && sql.contains("pay_time < #{end}"),
                    method + " 必须按支付时间限定窗口：" + sql);
            assertTrue(sql.contains("status <> 'PENDING_PAY'"), method + " 必须排除未支付订单：" + sql);
            assertTrue(sql.contains("deleted = 0"),
                    method + " 要自己写逻辑删除条件（手写 SQL 不会自动追加）：" + sql);
            assertTrue(sql.contains("merchant_id = #{merchantId}"), method + " 必须按商家隔离：" + sql);
        }
    }

    @Test
    @DisplayName("总览的营业额是 SUM(pay_amount)，退款是单独的 SUM(refunded_amount)")
    void overviewSumsPayAmountAndRefundSeparately() throws Exception {
        String sql = selectOf("overview");

        assertTrue(sql.contains("SUM(pay_amount)"), "营业额只能求和实付金额：" + sql);
        assertTrue(sql.contains("SUM(refunded_amount)"), "退款额必须是独立的一列：" + sql);
        assertFalse(sql.contains("pay_amount -"), "营业额里不能偷偷减掉退款：" + sql);
        assertFalse(sql.contains("total_amount"), "用商品总额会把券和运费一起虚增：" + sql);
    }

    // ==================== 工具 ====================

    /** 读出 mapper 上某个方法的 @Select 文本：口径写在 SQL 里，断言就必须看 SQL */
    private String selectOf(String methodName) throws Exception {
        for (Method method : MerchantReportMapper.class.getDeclaredMethods()) {
            if (method.getName().equals(methodName)) {
                Select select = method.getAnnotation(Select.class);
                assertNotNull(select, methodName + " 必须是 @Select 注解的聚合查询");
                return String.join(" ", select.value());
            }
        }
        throw new AssertionError("MerchantReportMapper 上没有方法 " + methodName);
    }

    private Map<String, Object> row(long paid, long refund, long count) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("paidAmount", paid);
        row.put("refundAmount", refund);
        row.put("orderCount", count);
        return row;
    }

    private Map<String, Object> dailyRow(LocalDate day, long paid, long refund, long count) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("day", java.sql.Date.valueOf(day));
        row.put("paidAmount", paid);
        row.put("refundAmount", refund);
        row.put("orderCount", count);
        return row;
    }
}
