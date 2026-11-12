package com.trademall.modules.product.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.exception.BizException;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品详情：列表里能出现的商品，详情页也必须能取到；反过来，任何「看不到」的商品都只能得到同一句话，
 * 否则详情接口就成了探测商品库存在性的接口。
 */
class ProductServiceTest {

    private final ProductMapper productMapper = mock(ProductMapper.class);

    private final ProductService service = new ProductService(productMapper);

    /** 没有 Spring 上下文时 MyBatis-Plus 的 lambda 列缓存是空的，手动注册表信息后 lambdaQuery 才能生成 SQL */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Product.class);
    }

    @Test
    @DisplayName("在售商品返回列表同款字段，并带上 description")
    void detailReturnsFieldsOfListPlusDescription() {
        when(productMapper.selectById(7L)).thenReturn(product(1, "春季卫衣"));

        Map<String, Object> vo = service.detail(7L);

        assertEquals(7L, vo.get("id"));
        assertEquals("春季卫衣", vo.get("title"));
        assertEquals("加厚纯棉", vo.get("description"));
        assertEquals(Integer.valueOf(19900), vo.get("originPrice"));
        assertEquals("#4f7cff", vo.get("coverColor"));
        assertEquals(Integer.valueOf(1), vo.get("status"));
    }

    @Test
    @DisplayName("查不到时抛「商品不存在」，不返回 null 让前端拿到空壳")
    void detailRejectsUnknownId() {
        when(productMapper.selectById(7L)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.detail(7L));

        assertEquals("商品不存在", error.getMessage());
        assertEquals(400, error.getCode());
    }

    @Test
    @DisplayName("已逻辑删除的商品：selectById 被 @TableLogic 过滤成 null，同样按不存在处理")
    void detailRejectsLogicallyDeletedProduct() {
        when(productMapper.selectById(7L)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.detail(7L));

        assertEquals("商品不存在", error.getMessage());
    }

    @Test
    @DisplayName("下架商品（status != 1）不给详情，提示语与不存在保持一致")
    void detailRejectsOffShelfProduct() {
        when(productMapper.selectById(7L)).thenReturn(product(0, "已下架卫衣"));

        BizException error = assertThrows(BizException.class, () -> service.detail(7L));

        assertEquals("商品不存在", error.getMessage());
    }

    @Test
    @DisplayName("id 为 null 时直接报不存在，不把 null 传给 mapper")
    void detailRejectsNullIdWithoutQuery() {
        BizException error = assertThrows(BizException.class, () -> service.detail(null));

        assertEquals("商品不存在", error.getMessage());
        verify(productMapper, never()).selectById(null);
    }

    @Test
    @DisplayName("详情是只读操作：成功路径不产生任何写库调用")
    void detailIsReadOnly() {
        when(productMapper.selectById(7L)).thenReturn(product(1, "春季卫衣"));

        service.detail(7L);

        verify(productMapper, never()).insert(any(Product.class));
        verify(productMapper, never()).updateById(any(Product.class));
        verify(productMapper, never()).deleteById(anyLong());
    }

    private Product product(Integer status, String title) {
        Product product = new Product();
        product.setId(7L);
        product.setMerchantId(3L);
        product.setTitle(title);
        product.setDescription("加厚纯棉");
        product.setOriginPrice(19900);
        product.setCoverColor("#4f7cff");
        product.setStatus(status);
        return product;
    }
}