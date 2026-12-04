package com.trademall.modules.cart.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.cart.entity.CartItem;
import com.trademall.modules.cart.mapper.CartItemMapper;
import com.trademall.modules.cart.vo.CartLineView;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 购物车：数量边界、SKU 可售判定、同 SKU 累加、以及最要紧的一条 ——
 * 每个写操作的条件里都必须带 user_id，否则任何人都能改别人的车。
 */
class CartServiceTest {

    private static final Long USER_ID = 1001L;

    private final CartItemMapper cartMapper = mock(CartItemMapper.class);
    private final ProductSkuMapper skuMapper = mock(ProductSkuMapper.class);

    private CartService service;

    /** 没有 Spring 上下文时 MyBatis-Plus 的 lambda 列缓存是空的，手动把表信息注册进去才能生成 SQL 片段 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, CartItem.class);
    }

    @BeforeEach
    void setUp() {
        service = new CartService(cartMapper, skuMapper);
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("数量 0 被拒：购物车不允许存在 0 件")
    void addRejectsZeroQuantity() {
        BizException error = assertThrows(BizException.class, () -> service.add(11L, 0));

        assertEquals("购买数量需在 1~99 之间", error.getMessage());
        verify(cartMapper, never()).insert(any(CartItem.class));
    }

    @Test
    @DisplayName("数量 100 被拒：单 SKU 上限 99")
    void addRejectsQuantityAboveMax() {
        BizException error = assertThrows(BizException.class, () -> service.add(11L, 100));

        assertEquals("购买数量需在 1~99 之间", error.getMessage());
        verify(cartMapper, never()).insert(any(CartItem.class));
    }

    @Test
    @DisplayName("SKU 已下架则不能加购")
    void addRejectsOffShelfSku() {
        when(skuMapper.selectById(11L)).thenReturn(sku(ProductSku.STATUS_OFF, 100));

        BizException error = assertThrows(BizException.class, () -> service.add(11L, 1));

        assertEquals("商品已下架", error.getMessage());
        verify(cartMapper, never()).insert(any(CartItem.class));
    }

    @Test
    @DisplayName("库存不足当场报错，不放用户去结算页才发现")
    void addRejectsWhenStockNotEnough() {
        when(skuMapper.selectById(11L)).thenReturn(sku(ProductSku.STATUS_ON, 2));
        when(cartMapper.selectOne(any())).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.add(11L, 3));

        assertEquals("库存不足", error.getMessage());
        verify(cartMapper, never()).insert(any(CartItem.class));
    }

    @Test
    @DisplayName("首次加购：写入的 user_id 来自上下文，默认勾选")
    void addInsertsWithContextUserId() {
        when(skuMapper.selectById(11L)).thenReturn(sku(ProductSku.STATUS_ON, 10));
        when(cartMapper.selectOne(any())).thenReturn(null);

        service.add(11L, 2);

        ArgumentCaptor<CartItem> captor = ArgumentCaptor.forClass(CartItem.class);
        verify(cartMapper).insert(captor.capture());
        CartItem saved = captor.getValue();
        assertEquals(USER_ID, saved.getUserId());
        assertEquals(Long.valueOf(11L), saved.getSkuId());
        assertEquals(Integer.valueOf(2), saved.getQuantity());
        assertEquals(Integer.valueOf(1), saved.getSelected());
    }

    @Test
    @DisplayName("同 SKU 再次加购是累加，不是新增一行")
    void addAccumulatesExistingLine() {
        when(skuMapper.selectById(11L)).thenReturn(sku(ProductSku.STATUS_ON, 10));
        CartItem exist = new CartItem();
        exist.setId(77L);
        exist.setUserId(USER_ID);
        exist.setSkuId(11L);
        exist.setQuantity(3);
        when(cartMapper.selectOne(any())).thenReturn(exist);

        service.add(11L, 2);

        ArgumentCaptor<CartItem> captor = ArgumentCaptor.forClass(CartItem.class);
        verify(cartMapper).updateById(captor.capture());
        assertEquals(Integer.valueOf(5), captor.getValue().getQuantity());
        verify(cartMapper, never()).insert(any(CartItem.class));
    }

    @Test
    @DisplayName("累加超过 99 抛错而不是静默截断到 99")
    void addRejectsOverflowInsteadOfTruncating() {
        when(skuMapper.selectById(11L)).thenReturn(sku(ProductSku.STATUS_ON, 1000));
        CartItem exist = new CartItem();
        exist.setId(77L);
        exist.setQuantity(98);
        when(cartMapper.selectOne(any())).thenReturn(exist);

        BizException error = assertThrows(BizException.class, () -> service.add(11L, 5));

        assertEquals("购物车数量已达上限", error.getMessage());
        verify(cartMapper, never()).updateById(any(CartItem.class));
        verify(cartMapper, never()).insert(any(CartItem.class));
    }

    @Test
    @DisplayName("列表价格库存取自联查实时值，下架时 skuAvailable=false")
    void listMarksUnavailableSku() {
        CartLineView offShelf = line(ProductSku.STATUS_OFF, 10, 1);
        CartLineView inStock = line(ProductSku.STATUS_ON, 3, 2);
        when(cartMapper.selectCartLines(USER_ID)).thenReturn(List.of(offShelf, inStock));

        List<Map<String, Object>> list = service.list();

        assertEquals(2, list.size());
        assertEquals(Boolean.FALSE, list.get(0).get("skuAvailable"));
        assertEquals(Boolean.TRUE, list.get(1).get("skuAvailable"));
        assertEquals(Integer.valueOf(1999), list.get(0).get("price"));
        assertEquals(Integer.valueOf(3), list.get(1).get("stock"));
    }

    @Test
    @DisplayName("改数量命中 0 行说明这条不在当前用户车里，抛错而不是当成功")
    void updateQuantityFailsWhenNoRowMatched() {
        when(cartMapper.update(any(), any())).thenReturn(0);

        BizException error = assertThrows(BizException.class, () -> service.updateQuantity(11L, 3));

        assertEquals("购物车中没有该商品", error.getMessage());
    }

    @Test
    @DisplayName("改数量 / 勾选 / 删除 / 清空的条件里都带 user_id")
    void writeOperationsAlwaysFilterByUserId() {
        when(cartMapper.update(any(), any())).thenReturn(1);

        service.updateQuantity(11L, 3);
        service.updateSelected(11L, false);
        service.remove(11L);
        service.clear();

        ArgumentCaptor<Wrapper<CartItem>> captor = wrapperCaptor();
        verify(cartMapper, org.mockito.Mockito.times(2)).update(any(), captor.capture());
        verify(cartMapper, org.mockito.Mockito.times(2)).delete(captor.capture());
        captor.getAllValues().forEach(wrapper -> {
            String sql = sqlOf(wrapper);
            assertTrue(sql.contains("user_id"), "缺少 user_id 条件：" + sql);
            assertTrue(paramsOf(wrapper).containsValue(USER_ID),
                    "user_id 取值不是当前登录用户：" + paramsOf(wrapper));
        });
    }

    @Test
    @DisplayName("未登录时一律 401，不读也不写")
    void rejectsAnonymousAccess() {
        UserContext.clear();

        BizException error = assertThrows(BizException.class, () -> service.list());

        assertEquals(401, error.getCode());
        verify(cartMapper, never()).selectCartLines(any());
    }

    private ProductSku sku(Integer status, int stock) {
        ProductSku sku = new ProductSku();
        sku.setId(11L);
        sku.setProductId(5L);
        sku.setPrice(1999);
        sku.setStock(stock);
        sku.setStatus(status);
        return sku;
    }

    private CartLineView line(Integer skuStatus, int stock, int quantity) {
        CartLineView view = new CartLineView();
        view.setSkuId(11L);
        view.setQuantity(quantity);
        view.setSelected(1);
        view.setPrice(1999);
        view.setStock(stock);
        view.setSkuStatus(skuStatus);
        view.setProductId(5L);
        view.setProductTitle("测试商品");
        return view;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<CartItem>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<CartItem> wrapper) {
        return ((AbstractWrapper<CartItem, ?, ?>) wrapper).getSqlSegment();
    }

    private Map<String, Object> paramsOf(Wrapper<CartItem> wrapper) {
        return ((AbstractWrapper<CartItem, ?, ?>) wrapper).getParamNameValuePairs();
    }
}
