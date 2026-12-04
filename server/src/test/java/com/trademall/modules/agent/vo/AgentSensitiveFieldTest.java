package com.trademall.modules.agent.vo;

import tools.jackson.databind.ObjectMapper;
import com.trademall.common.exception.BizException;
import com.trademall.modules.agent.service.AgentCatalogQueryService;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import com.trademall.modules.product.mapper.ProductMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 对外只读契约的脱敏闸。
 *
 * <p>这几条断言盯着的是「字段能不能出现在响应里」，而不是「这个类长什么样」：
 * <ul>
 *   <li>用反射读 record 组件名，是因为 VO 是 record —— 组件即序列化契约，只要组件不存在，
 *       任何序列化器都不可能凭空写出这个键；反过来，如果有人把地址加回 record，哪怕暂时
 *       在 Service 里没赋值，这里也会立刻红；</li>
 *   <li>序列化断言走真实 {@link ObjectMapper}，是为了挡住「字段存在但值为 null、以后被填上」
 *       之外的另一种情况：Getter 派生出的额外属性；</li>
 *   <li>退款单 status 白名单断言，是因为透传非法值会让下游把「参数写错」误读成「没有退款」。</li>
 * </ul>
 */
class AgentSensitiveFieldTest {

    private static final String RECEIVER_NAME = "张三丰";
    private static final String RECEIVER_PHONE = "13812345678";
    private static final String PROVINCE = "浙江省";
    private static final String CITY = "杭州市";
    private static final String DISTRICT = "西湖区";
    private static final String DETAIL = "文三路 478 号华星时代广场 A 座 1801 室";

    private final ProductMapper productMapper = mock(ProductMapper.class);
    private final ProductSkuMapper productSkuMapper = mock(ProductSkuMapper.class);
    private final TradeOrderMapper tradeOrderMapper = mock(TradeOrderMapper.class);
    private final TradeOrderItemMapper tradeOrderItemMapper = mock(TradeOrderItemMapper.class);
    private final AfterSaleMapper afterSaleMapper = mock(AfterSaleMapper.class);

    private final AgentCatalogQueryService service = new AgentCatalogQueryService(
            productMapper, productSkuMapper, tradeOrderMapper, tradeOrderItemMapper, afterSaleMapper);

    private static List<String> componentNames(Class<?> type) {
        return Arrays.stream(type.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
    }

    @Test
    @DisplayName("订单 VO 的 record 组件里不含收货人五项（receiverName/receiverPhone/province/city/district/detail）")
    void tradeOrderVoHasNoAddressComponents() {
        List<String> forbidden = List.of("receiverName", "receiverPhone", "province", "city", "district", "detail");

        List<String> orderComponents = componentNames(AgentTradeOrderVO.class).stream()
                .map(name -> name.toLowerCase(Locale.ROOT)).toList();
        List<String> itemComponents = componentNames(AgentTradeOrderItemVO.class).stream()
                .map(name -> name.toLowerCase(Locale.ROOT)).toList();

        for (String field : forbidden) {
            String lower = field.toLowerCase(Locale.ROOT);
            assertFalse(orderComponents.contains(lower), "AgentTradeOrderVO 不允许有组件 " + field + "，实际 " + orderComponents);
            assertFalse(itemComponents.contains(lower), "AgentTradeOrderItemVO 不允许有组件 " + field + "，实际 " + itemComponents);
        }
    }

    @Test
    @DisplayName("订单 VO 的组件集合与设计一致（多一个少一个都要重新审视脱敏口径）")
    void tradeOrderVoComponentsAreExactlyTheContract() {
        assertEqualsList(
                List.of("orderNo", "userId", "merchantId", "totalAmount", "payAmount",
                        "status", "createTime", "payTime", "shipTime", "finishTime", "items"),
                componentNames(AgentTradeOrderVO.class));
        assertEqualsList(
                List.of("skuId", "productId", "skuCode", "specDesc", "price", "quantity", "itemAmount"),
                componentNames(AgentTradeOrderItemVO.class));
        assertEqualsList(
                List.of("afterSaleNo", "orderNo", "userId", "merchantId", "amount",
                        "reason", "status", "remark", "refundTime", "createTime"),
                componentNames(AgentAfterSaleVO.class));
        // 后三个组件是追加的（兼容变更）：它们必须排在<b>末尾</b>。
        // record 的组件顺序就是序列化顺序，把新字段插到中间会改变既有字段的位置，
        // 而那正是下游 Python ProductDoc 按位置/顺序解析时最容易踩的坑。
        assertEqualsList(
                List.of("id", "title", "description", "originPrice", "coverColor",
                        "status", "createTime", "skuCount", "minPrice",
                        "categoryId", "ratingAvg", "reviewCount"),
                componentNames(AgentProductVO.class));
        assertEqualsList(
                List.of("skuId", "skuCode", "specDesc", "price", "stock"),
                componentNames(AgentSkuVO.class));
    }

    private static void assertEqualsList(List<String> expected, List<String> actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }

    @Test
    @DisplayName("带真实手机号与详细地址的订单，序列化后的 JSON 查不到手机号与地址原文")
    void serializedTradeOrderJsonLeaksNoAddress() throws Exception {
        TradeOrder order = new TradeOrder();
        order.setOrderNo("TR202601010000001");
        order.setUserId(9003L);
        order.setMerchantId(77L);
        order.setTotalAmount(39900);
        order.setPayAmount(39900);
        order.setStatus(TradeOrder.STATUS_PAID);
        order.setCreateTime(LocalDateTime.of(2026, 1, 2, 10, 0, 0));
        order.setPayTime(LocalDateTime.of(2026, 1, 2, 10, 5, 0));
        // 订单实体上确实带着敏感信息：脱敏必须发生在 VO 边界，而不是靠"库里没有"
        order.setReceiverName(RECEIVER_NAME);
        order.setReceiverPhone(RECEIVER_PHONE);
        order.setProvince(PROVINCE);
        order.setCity(CITY);
        order.setDistrict(DISTRICT);
        order.setDetail(DETAIL);

        TradeOrderItem item = new TradeOrderItem();
        item.setId(1L);
        item.setOrderNo("TR202601010000001");
        item.setSkuId(101L);
        item.setProductId(22L);
        item.setSkuCode("SKU-101");
        item.setSpecDesc("黑色 / 256G");
        item.setPrice(39900);
        item.setQuantity(1);
        item.setItemAmount(39900);

        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderItemMapper.selectList(any())).thenReturn(List.of(item));

        List<AgentTradeOrderVO> result = service.tradeOrders(9003L, null);
        String json = new ObjectMapper().writeValueAsString(result);

        assertTrue(json.contains("TR202601010000001"), json);
        assertTrue(json.contains("SKU-101"), json);
        for (String secret : List.of(RECEIVER_NAME, RECEIVER_PHONE, PROVINCE, CITY, DISTRICT, DETAIL)) {
            assertFalse(json.contains(secret), "响应 JSON 里不允许出现 " + secret + "：" + json);
        }
    }

    @Test
    @DisplayName("退款单 status 白名单：PAID 被拒，四个合法值全部放行")
    void afterSaleStatusWhitelist() {
        BizException ex = assertThrows(BizException.class, () -> service.afterSales(null, null, "PAID"));
        org.junit.jupiter.api.Assertions.assertEquals(
                "status 只能是 APPLIED/APPROVED/REJECTED/REFUNDED", ex.getMessage());

        when(afterSaleMapper.selectList(any())).thenReturn(List.of());
        for (String status : List.of(AfterSale.STATUS_APPLIED, AfterSale.STATUS_APPROVED,
                AfterSale.STATUS_REJECTED, AfterSale.STATUS_REFUNDED)) {
            assertDoesNotThrow(() -> service.afterSales(null, null, status), status);
        }
    }

    @Test
    @DisplayName("退款单 status 白名单：秒杀订单状态 PAID/PENDING_PAY 等一律拒绝")
    void afterSaleRejectsEveryNonAfterSaleStatus() {
        for (String status : List.of(TradeOrder.STATUS_PENDING_PAY, TradeOrder.STATUS_PAID,
                TradeOrder.STATUS_SHIPPED, TradeOrder.STATUS_COMPLETED,
                TradeOrder.STATUS_CANCELLED, TradeOrder.STATUS_TIMEOUT,
                TradeOrder.STATUS_REFUNDED.toLowerCase(Locale.ROOT))) {
            BizException ex = assertThrows(BizException.class, () -> service.afterSales(9003L, null, status), status);
            org.junit.jupiter.api.Assertions.assertEquals(
                    "status 只能是 APPLIED/APPROVED/REJECTED/REFUNDED", ex.getMessage());
        }
    }
}
