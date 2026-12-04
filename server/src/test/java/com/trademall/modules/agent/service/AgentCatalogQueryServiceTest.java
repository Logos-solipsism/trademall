package com.trademall.modules.agent.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.exception.BizException;
import com.trademall.modules.agent.vo.AgentAfterSaleVO;
import com.trademall.modules.agent.vo.AgentProductDetailVO;
import com.trademall.modules.agent.vo.AgentProductVO;
import com.trademall.modules.agent.vo.AgentTradeOrderVO;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 商品目录 / 普通订单 / 退款单的只读查询。
 *
 * <p>这里守三件容易在后续重构里悄悄坏掉的事：
 * <ol>
 *   <li><b>分页排序稳定</b>：下游按 offset 灌全量索引，顺序一漂就会漏数据；</li>
 *   <li><b>不出现 N+1</b>：本页 N 个商品只允许一次 SKU 批量查询，断言的是调用次数而不是响应内容 ——
 *       只要有人把它改成 for 循环里逐条查，测试立刻红；</li>
 *   <li><b>不写库</b>：四个 Mapper 上除了 select 之外不允许出现任何交互。</li>
 * </ol>
 */
class AgentCatalogQueryServiceTest {

    private final ProductMapper productMapper = mock(ProductMapper.class);
    private final ProductSkuMapper productSkuMapper = mock(ProductSkuMapper.class);
    private final TradeOrderMapper tradeOrderMapper = mock(TradeOrderMapper.class);
    private final TradeOrderItemMapper tradeOrderItemMapper = mock(TradeOrderItemMapper.class);
    private final AfterSaleMapper afterSaleMapper = mock(AfterSaleMapper.class);

    private final AgentCatalogQueryService service = new AgentCatalogQueryService(
            productMapper, productSkuMapper, tradeOrderMapper, tradeOrderItemMapper, afterSaleMapper);

    /**
     * MyBatis-Plus 的 lambda 列名缓存要靠 TableInfoHelper 预置，而纯单测不起 Spring 容器 ——
     * 不预置的话 {@code getSqlSegment()} 会抛 "can not find lambda cache"。
     * 这一段只建立实体元数据，不连库，也不改变被测代码的任何行为。
     */
    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        for (Class<?> entity : List.of(Product.class, ProductSku.class, TradeOrder.class,
                TradeOrderItem.class, AfterSale.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), entity);
        }
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<Product>> productCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<ProductSku>> skuCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<TradeOrder>> tradeOrderCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<TradeOrderItem>> itemCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<AfterSale>> afterSaleCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getSqlSegment().replaceAll("\\s+", " ").toUpperCase();
    }

    private Map<String, Object> paramsOf(Wrapper<?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
    }

    private Product product(long id, String title, int status) {
        Product product = new Product();
        product.setId(id);
        product.setTitle(title);
        product.setDescription("描述-" + id);
        product.setOriginPrice(59900);
        product.setCoverColor("#1E90FF");
        product.setStatus(status);
        product.setCreateTime(LocalDateTime.of(2026, 1, 1, 10, 0, 0));
        return product;
    }

    private ProductSku sku(long id, long productId, int price, int status) {
        ProductSku sku = new ProductSku();
        sku.setId(id);
        sku.setProductId(productId);
        sku.setSkuCode("SKU-" + id);
        sku.setSpecDesc("规格-" + id);
        sku.setPrice(price);
        sku.setStock(10);
        sku.setStatus(status);
        return sku;
    }

    private TradeOrder tradeOrder(String orderNo, LocalDateTime createTime) {
        TradeOrder order = new TradeOrder();
        order.setOrderNo(orderNo);
        order.setUserId(9003L);
        order.setMerchantId(77L);
        order.setTotalAmount(39900);
        order.setPayAmount(39900);
        order.setStatus(TradeOrder.STATUS_PAID);
        order.setCreateTime(createTime);
        order.setPayTime(createTime);
        return order;
    }

    private TradeOrderItem item(long id, String orderNo, long skuId) {
        TradeOrderItem item = new TradeOrderItem();
        item.setId(id);
        item.setOrderNo(orderNo);
        item.setSkuId(skuId);
        item.setProductId(22L);
        item.setSkuCode("SKU-" + skuId);
        item.setSpecDesc("规格-" + skuId);
        item.setPrice(39900);
        item.setQuantity(1);
        item.setItemAmount(39900);
        return item;
    }

    private AfterSale afterSale(String no, String status) {
        AfterSale afterSale = new AfterSale();
        afterSale.setAfterSaleNo(no);
        afterSale.setOrderNo("TO-1");
        afterSale.setUserId(9003L);
        afterSale.setMerchantId(77L);
        afterSale.setAmount(39900);
        afterSale.setReason("不想要了");
        afterSale.setStatus(status);
        afterSale.setRemark("已沟通");
        afterSale.setRefundTime(LocalDateTime.of(2026, 1, 3, 9, 0, 0));
        afterSale.setCreateTime(LocalDateTime.of(2026, 1, 2, 9, 0, 0));
        return afterSale;
    }

    @Test
    @DisplayName("商品目录：offset 与 limit 拼进 SQL，排序必须是 ORDER BY id ASC")
    void productsApplyOffsetAndStableOrder() {
        when(productMapper.selectList(any())).thenReturn(List.of(product(3L, "商品-3", 1)));

        service.products(null, 10, 20);

        ArgumentCaptor<Wrapper<Product>> captor = productCaptor();
        verify(productMapper).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("LIMIT 10 OFFSET 20"), sql);
        assertTrue(sql.contains("ORDER BY ID ASC"), sql);
    }

    @Test
    @DisplayName("商品目录：offset 传负数按 0，绝不把 -1 拼进 SQL")
    void productsNormalizeNegativeOffset() {
        when(productMapper.selectList(any())).thenReturn(List.of());

        service.products(null, 20, -1);

        ArgumentCaptor<Wrapper<Product>> captor = productCaptor();
        verify(productMapper).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("OFFSET 0"), sql);
        assertTrue(service.products(null, 20, -5).isEmpty());
    }

    @Test
    @DisplayName("商品目录：聚合 minPrice 与 skuCount（同商品多个在售 SKU 取最低价）")
    void productsAggregateMinPriceAndSkuCount() {
        when(productMapper.selectList(any())).thenReturn(List.of(product(1L, "商品-1", 1)));
        when(productSkuMapper.selectList(any())).thenReturn(List.of(
                sku(101L, 1L, 39900, 1), sku(102L, 1L, 29900, 1)));

        List<AgentProductVO> result = service.products("商品", 20, 0);

        assertEquals(1, result.size());
        AgentProductVO vo = result.get(0);
        assertEquals(1L, vo.id());
        assertEquals("商品-1", vo.title());
        assertEquals(2, vo.skuCount());
        assertEquals(29900, vo.minPrice());
        assertEquals("2026-01-01T10:00:00", vo.createTime());
    }

    @Test
    @DisplayName("商品目录：categoryId / ratingAvg / reviewCount 原样透传，评分是分×10 的整数（不是浮点）")
    void productsExposeCategoryAndRating() {
        Product row = product(1L, "商品-1", 1);
        row.setCategoryId(303L);
        row.setRatingAvg(47);
        row.setReviewCount(9);
        when(productMapper.selectList(any())).thenReturn(List.of(row));
        when(productSkuMapper.selectList(any())).thenReturn(List.of(sku(101L, 1L, 29900, 1)));

        AgentProductVO vo = service.products(null, 20, 0).get(0);

        assertEquals(303L, vo.categoryId());
        assertEquals(47, vo.ratingAvg());
        assertEquals(9, vo.reviewCount());
        // 透传不额外查库：这三个值来自 product 行本身，多一次查询就是给全量索引灌数据时白加一次往返
        verify(productMapper, times(1)).selectList(any());
        verifyNoMoreInteractions(productMapper);
    }

    @Test
    @DisplayName("商品目录：没有在售 SKU 时 minPrice 为 null、skuCount 为 0，而不是 0 元")
    void productsWithoutOnSaleSkuHaveNullMinPrice() {
        when(productMapper.selectList(any())).thenReturn(List.of(product(2L, "商品-2", 1)));
        when(productSkuMapper.selectList(any())).thenReturn(List.of());

        AgentProductVO vo = service.products(null, 20, 0).get(0);

        assertEquals(0, vo.skuCount());
        assertNull(vo.minPrice());
    }

    @Test
    @DisplayName("商品目录：只取在售商品，查询条件带 status=1 且不清洗 deleted（交给 @TableLogic）")
    void productsOnlyQueryOnSale() {
        when(productMapper.selectList(any())).thenReturn(List.of());

        service.products(null, 20, 0);

        ArgumentCaptor<Wrapper<Product>> captor = productCaptor();
        verify(productMapper).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("STATUS ="), sql);
        // 1 是绑定参数而不是字面量：确认 status=1 真的被绑进去了
        assertTrue(paramsOf(captor.getValue()).containsValue(1), sql);
    }

    @Test
    @DisplayName("商品目录：N 个商品只批量查 1 次 SKU（防 N+1 回归）")
    void productsLoadSkusInOneBatch() {
        when(productMapper.selectList(any())).thenReturn(List.of(
                product(1L, "商品-1", 1), product(2L, "商品-2", 1), product(3L, "商品-3", 1)));
        when(productSkuMapper.selectList(any())).thenReturn(List.of(
                sku(101L, 1L, 39900, 1), sku(201L, 2L, 49900, 1), sku(301L, 3L, 59900, 1)));

        List<AgentProductVO> result = service.products(null, 20, 0);

        assertEquals(3, result.size());
        // 三个商品、一次往返：这条断言就是"禁止逐商品回查"的可执行版本
        verify(productSkuMapper, times(1)).selectList(any());
        verifyNoMoreInteractions(productSkuMapper);
        assertEquals(List.of(39900, 49900, 59900), result.stream().map(AgentProductVO::minPrice).toList());
    }

    @Test
    @DisplayName("商品详情：不存在 -> BizException，且不去查 SKU")
    void productDetailMissingIsRejected() {
        when(productMapper.selectOne(any())).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.productDetail(404L));

        assertEquals("商品不存在", ex.getMessage());
        verify(productSkuMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("商品详情：productId 为 null 同样按不存在处理")
    void productDetailNullIdIsRejected() {
        assertThrows(BizException.class, () -> service.productDetail(null));
        verify(productMapper, never()).selectOne(any());
    }

    @Test
    @DisplayName("商品详情：只返回在售 SKU，按 price ASC, id ASC 排序")
    void productDetailOnlyOnSaleSkus() {
        when(productMapper.selectOne(any())).thenReturn(product(1L, "商品-1", 1));
        when(productSkuMapper.selectList(any())).thenReturn(List.of(
                sku(102L, 1L, 29900, 1), sku(101L, 1L, 39900, 1)));

        AgentProductDetailVO detail = service.productDetail(1L);

        assertEquals(List.of(102L, 101L), detail.skus().stream().map(s -> s.skuId()).toList());
        assertEquals("SKU-102", detail.skus().get(0).skuCode());
        assertEquals("规格-102", detail.skus().get(0).specDesc());
        ArgumentCaptor<Wrapper<ProductSku>> captor = skuCaptor();
        verify(productSkuMapper).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("STATUS ="), sql);
        assertTrue(sql.contains("ORDER BY PRICE ASC,ID ASC"), sql);
    }

    @Test
    @DisplayName("普通订单：userId 与 orderNo 都不给 -> BizException，不做全表扫描")
    void tradeOrdersWithoutFilterAreRejected() {
        BizException ex = assertThrows(BizException.class, () -> service.tradeOrders(null, "  "));

        assertEquals("userId 与 orderNo 至少提供一个", ex.getMessage());
        verify(tradeOrderMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("普通订单：两个条件都给取交集，不是二选一")
    void tradeOrdersIntersectFilters() {
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());
        when(tradeOrderItemMapper.selectList(any())).thenReturn(List.of());

        service.tradeOrders(9003L, "TO-1");

        ArgumentCaptor<Wrapper<TradeOrder>> captor = tradeOrderCaptor();
        verify(tradeOrderMapper).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("USER_ID ="), sql);
        assertTrue(sql.contains("ORDER_NO ="), sql);
        assertTrue(sql.contains("LIMIT 100"), sql);
    }

    @Test
    @DisplayName("普通订单：两条订单三条明细，items 按 orderNo 正确分组且不串单")
    void tradeOrderItemsAreGroupedByOrderNo() {
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(
                tradeOrder("TO-1", LocalDateTime.of(2026, 1, 2, 10, 0, 0)),
                tradeOrder("TO-2", LocalDateTime.of(2026, 1, 1, 10, 0, 0))));
        when(tradeOrderItemMapper.selectList(any())).thenReturn(List.of(
                item(1L, "TO-1", 101L), item(2L, "TO-1", 102L), item(3L, "TO-2", 201L)));

        List<AgentTradeOrderVO> result = service.tradeOrders(9003L, null);

        assertEquals(2, result.size());
        assertEquals(2, result.get(0).items().size());
        assertEquals(1, result.get(1).items().size());
        assertEquals("TO-1", result.get(0).orderNo());
        assertEquals(List.of(101L, 102L), result.get(0).items().stream().map(i -> i.skuId()).toList());
        assertEquals(List.of(201L), result.get(1).items().stream().map(i -> i.skuId()).toList());
        // 两单只查一次明细：分组在内存里做
        ArgumentCaptor<Wrapper<TradeOrderItem>> captor = itemCaptor();
        verify(tradeOrderItemMapper, times(1)).selectList(captor.capture());
        assertTrue(sqlOf(captor.getValue()).contains("ORDER_NO IN"), sqlOf(captor.getValue()));
    }

    @Test
    @DisplayName("普通订单：查不到返回空列表，且不再去打明细表")
    void tradeOrdersEmptyShortCircuits() {
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());

        assertTrue(service.tradeOrders(404L, null).isEmpty());
        verify(tradeOrderItemMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("普通订单：时间字段 ISO 格式化，未发生的时间输出空串")
    void tradeOrderTimeFields() {
        TradeOrder order = tradeOrder("TO-1", LocalDateTime.of(2026, 1, 2, 10, 0, 0));
        order.setShipTime(null);
        order.setFinishTime(LocalDateTime.of(2026, 1, 5, 8, 30, 0));
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderItemMapper.selectList(any())).thenReturn(List.of());

        AgentTradeOrderVO vo = service.tradeOrders(9003L, null).get(0);

        assertEquals("2026-01-02T10:00:00", vo.createTime());
        assertEquals("2026-01-02T10:00:00", vo.payTime());
        assertEquals("", vo.shipTime());
        assertEquals("2026-01-05T08:30:00", vo.finishTime());
        assertNotNull(vo.items());
        assertTrue(vo.items().isEmpty());
    }

    @Test
    @DisplayName("退款单：三个条件都不给 -> BizException")
    void afterSalesWithoutFilterAreRejected() {
        BizException ex = assertThrows(BizException.class, () -> service.afterSales(null, " ", null));

        assertEquals("userId、orderNo、status 至少提供一个", ex.getMessage());
        verify(afterSaleMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("退款单：status 非白名单值（PAID）当场报错，且不发 SQL")
    void afterSalesRejectUnknownStatus() {
        BizException ex = assertThrows(BizException.class, () -> service.afterSales(null, null, "PAID"));

        assertEquals("status 只能是 APPLIED/APPROVED/REJECTED/REFUNDED", ex.getMessage());
        verify(afterSaleMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("退款单：四个合法状态都能查，条件绑进 SQL")
    void afterSalesAcceptEveryLegalStatus() {
        for (String status : List.of(AfterSale.STATUS_APPLIED, AfterSale.STATUS_APPROVED,
                AfterSale.STATUS_REJECTED, AfterSale.STATUS_REFUNDED)) {
            when(afterSaleMapper.selectList(any())).thenReturn(List.of(afterSale("AS-1", status)));

            List<AgentAfterSaleVO> result = service.afterSales(9003L, "TO-1", status);

            assertEquals(1, result.size());
            assertEquals(status, result.get(0).status());
        }
        ArgumentCaptor<Wrapper<AfterSale>> captor = afterSaleCaptor();
        verify(afterSaleMapper, times(4)).selectList(captor.capture());
        String sql = sqlOf(captor.getValue());
        assertTrue(sql.contains("USER_ID ="), sql);
        assertTrue(sql.contains("ORDER_NO ="), sql);
        assertTrue(sql.contains("STATUS ="), sql);
    }

    @Test
    @DisplayName("退款单：字段完整映射，refundTime 未发生时为 null -> 空串")
    void afterSaleFieldsAreMapped() {
        AfterSale row = afterSale("AS-2026-1", AfterSale.STATUS_REFUNDED);
        row.setRefundTime(null);
        when(afterSaleMapper.selectList(any())).thenReturn(List.of(row));

        AgentAfterSaleVO vo = service.afterSales(null, null, AfterSale.STATUS_REFUNDED).get(0);

        assertEquals("AS-2026-1", vo.afterSaleNo());
        assertEquals("TO-1", vo.orderNo());
        assertEquals(9003L, vo.userId());
        assertEquals(77L, vo.merchantId());
        assertEquals(39900, vo.amount());
        assertEquals("不想要了", vo.reason());
        assertEquals("已沟通", vo.remark());
        assertEquals("", vo.refundTime());
        assertEquals("2026-01-02T09:00:00", vo.createTime());
    }

    @Test
    @DisplayName("只读：四个 Mapper 上只有 selectXxx，没有任何写交互")
    void readOnlyOnlySelects() {
        when(productMapper.selectList(any())).thenReturn(List.of(product(1L, "商品-1", 1)));
        when(productSkuMapper.selectList(any())).thenReturn(List.of(sku(101L, 1L, 39900, 1)));
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(tradeOrder("TO-1", LocalDateTime.now())));
        when(tradeOrderItemMapper.selectList(any())).thenReturn(List.of(item(1L, "TO-1", 101L)));
        when(afterSaleMapper.selectList(any())).thenReturn(List.of(afterSale("AS-1", AfterSale.STATUS_APPLIED)));

        service.products(null, 20, 0);
        service.tradeOrders(9003L, null);
        service.afterSales(9003L, null, null);

        verify(productMapper).selectList(any());
        verifyNoMoreInteractions(productMapper);
        verify(productSkuMapper).selectList(any());
        verifyNoMoreInteractions(productSkuMapper);
        verify(tradeOrderMapper).selectList(any());
        verifyNoMoreInteractions(tradeOrderMapper);
        verify(tradeOrderItemMapper).selectList(any());
        verifyNoMoreInteractions(tradeOrderItemMapper);
        verify(afterSaleMapper).selectList(any());
        verifyNoMoreInteractions(afterSaleMapper);
    }
}