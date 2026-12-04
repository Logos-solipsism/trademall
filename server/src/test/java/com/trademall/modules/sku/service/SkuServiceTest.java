package com.trademall.modules.sku.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import tools.jackson.databind.ObjectMapper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SKU 服务：商家归属校验、编码唯一、分单位金额、规格序列化与展示串。
 * 全部 mock，不连 MySQL / Redis。
 */
class SkuServiceTest {

    private final ProductSkuMapper skuMapper = mock(ProductSkuMapper.class);
    private final ProductMapper productMapper = mock(ProductMapper.class);

    private SkuService service;

    /** 没有 Spring 上下文时 MyBatis-Plus 的 lambda 列缓存是空的，手动把表信息注册进去才能生成 SQL 片段 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, ProductSku.class);
        TableInfoHelper.initTableInfo(assistant, Product.class);
    }

    @BeforeEach
    void setUp() {
        service = new SkuService(skuMapper, productMapper, new ObjectMapper());
        UserContext.set(new UserContext.LoginUser(1001L, "MERCHANT", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("买家侧只返回在售 SKU，价格以分返回")
    void listByProductReturnsOnSaleSkus() {
        ProductSku on = sku(11L, 1, 1999, 8);
        when(skuMapper.selectList(any())).thenReturn(List.of(on));

        List<Map<String, Object>> list = service.listByProduct(5L);

        assertEquals(1, list.size());
        assertEquals(11L, list.get(0).get("id"));
        assertEquals(Integer.valueOf(1999), list.get(0).get("price"));
        assertEquals("黑 / 42", list.get(0).get("specDesc"));
        ArgumentCaptor<Wrapper<ProductSku>> captor = wrapperCaptor();
        verify(skuMapper).selectList(captor.capture());
        assertTrue(sqlOf(captor.getValue()).contains("status"));
    }

    @Test
    @DisplayName("商家为别人家的商品建 SKU 被 403 拦住")
    void createRejectsForeignProduct() {
        when(productMapper.selectById(5L)).thenReturn(product(2002L));

        BizException error = assertThrows(BizException.class,
                () -> service.create(5L, "RED-42", Map.of("颜色", "红"), 1999, 10));

        assertEquals(403, error.getCode());
        assertEquals("无权为该商品创建 SKU", error.getMessage());
        verify(skuMapper, never()).insert(any(ProductSku.class));
    }

    @Test
    @DisplayName("售价小于等于 0 被拒：金额是分，0 分等于白送")
    void createRejectsNonPositivePrice() {
        when(productMapper.selectById(5L)).thenReturn(product(1001L));

        BizException error = assertThrows(BizException.class,
                () -> service.create(5L, "RED-42", Map.of("颜色", "红"), 0, 10));

        assertEquals("售价必须大于 0", error.getMessage());
        verify(skuMapper, never()).insert(any(ProductSku.class));
    }

    @Test
    @DisplayName("同款商品下规格编码重复被拒（前置查询命中）")
    void createRejectsDuplicatedSkuCode() {
        when(productMapper.selectById(5L)).thenReturn(product(1001L));
        when(skuMapper.selectCount(any())).thenReturn(1L);

        BizException error = assertThrows(BizException.class,
                () -> service.create(5L, "RED-42", Map.of("颜色", "红"), 1999, 10));

        assertEquals("同款商品下规格编码不能重复", error.getMessage());
        verify(skuMapper, never()).insert(any(ProductSku.class));
    }

    @Test
    @DisplayName("创建成功：spec_json 落库、spec_desc 用斜杠拼接、初始状态在售")
    void createWritesSpecJsonAndDesc() {
        when(productMapper.selectById(5L)).thenReturn(product(1001L));
        when(skuMapper.selectCount(any())).thenReturn(0L);
        Map<String, String> spec = new LinkedHashMap<>();
        spec.put("颜色", "黑");
        spec.put("尺码", "42");

        service.create(5L, "BLACK-42", spec, 1999, 10);

        ArgumentCaptor<ProductSku> captor = ArgumentCaptor.forClass(ProductSku.class);
        verify(skuMapper).insert(captor.capture());
        ProductSku saved = captor.getValue();
        assertEquals("{\"颜色\":\"黑\",\"尺码\":\"42\"}", saved.getSpecJson());
        assertEquals("黑 / 42", saved.getSpecDesc());
        assertEquals(Integer.valueOf(1999), saved.getPrice());
        assertEquals(Integer.valueOf(10), saved.getStock());
        assertEquals(Integer.valueOf(0), saved.getLockedStock());
        assertEquals(ProductSku.STATUS_ON, saved.getStatus());
        assertEquals(Long.valueOf(5L), saved.getProductId());
    }

    @Test
    @DisplayName("改别人家 SKU 被 403 拦住")
    void updateRejectsForeignSku() {
        when(skuMapper.selectById(11L)).thenReturn(sku(11L, 1, 1999, 8));
        when(productMapper.selectById(5L)).thenReturn(product(2002L));

        BizException error = assertThrows(BizException.class,
                () -> service.update(11L, 2999, null, null));

        assertEquals(403, error.getCode());
        assertEquals("无权修改该 SKU", error.getMessage());
        verify(skuMapper, never()).updateById(any(ProductSku.class));
    }

    @Test
    @DisplayName("只改价格时库存与状态保持 null，不被覆盖成 0")
    void updateOnlyTouchesProvidedFields() {
        when(skuMapper.selectById(11L)).thenReturn(sku(11L, 1, 1999, 8));
        when(productMapper.selectById(5L)).thenReturn(product(1001L));

        service.update(11L, 2999, null, null);

        ArgumentCaptor<ProductSku> captor = ArgumentCaptor.forClass(ProductSku.class);
        verify(skuMapper).updateById(captor.capture());
        ProductSku patch = captor.getValue();
        assertEquals(11L, patch.getId());
        assertEquals(Integer.valueOf(2999), patch.getPrice());
        assertNull(patch.getStock());
        assertNull(patch.getStatus());
    }

    @Test
    @DisplayName("商家没有任何商品时不查 SKU 表，直接返回空列表")
    void listMineShortCircuitsWithoutProducts() {
        when(productMapper.selectList(any())).thenReturn(List.of());

        assertTrue(service.listMine().isEmpty());
        verify(skuMapper, never()).selectList(any());
    }

    private ProductSku sku(Long id, int status, int price, int stock) {
        ProductSku sku = new ProductSku();
        sku.setId(id);
        sku.setProductId(5L);
        sku.setSkuCode("BLACK-42");
        sku.setSpecDesc("黑 / 42");
        sku.setSpecJson("{\"颜色\":\"黑\"}");
        sku.setPrice(price);
        sku.setStock(stock);
        sku.setStatus(status);
        return sku;
    }

    private Product product(Long merchantId) {
        Product product = new Product();
        product.setId(5L);
        product.setMerchantId(merchantId);
        return product;
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Wrapper<ProductSku>> wrapperCaptor() {
        return ArgumentCaptor.forClass(Wrapper.class);
    }

    private String sqlOf(Wrapper<ProductSku> wrapper) {
        return ((AbstractWrapper<ProductSku, ?, ?>) wrapper).getSqlSegment();
    }
}
