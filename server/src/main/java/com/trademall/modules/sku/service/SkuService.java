package com.trademall.modules.sku.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * SKU 读写。本服务<b>不做扣库存业务</b>：扣减由下一步的订单服务直接调 {@link ProductSkuMapper#decreaseStock}，
 * 这里只负责商品维度的校验与展示。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkuService {

    private final ProductSkuMapper skuMapper;
    private final ProductMapper productMapper;
    private final ObjectMapper objectMapper;

    /** 买家侧：某个 SPU 下在售的 SKU */
    public List<Map<String, Object>> listByProduct(Long productId) {
        return skuMapper.selectList(Wrappers.<ProductSku>lambdaQuery()
                        .eq(ProductSku::getProductId, productId)
                        .eq(ProductSku::getStatus, ProductSku.STATUS_ON)
                        .orderByAsc(ProductSku::getId))
                .stream().map(this::toVO).toList();
    }

    /**
     * 商家侧：自己名下全部 SPU 的 SKU。
     * 先按 merchant_id 捞出 SPU，再按 product_id 捞 SKU —— 而不是「先把 SKU 全捞出来再过滤」，
     * 否则别人家的 SKU 也会进内存，一旦哪天多加一行 map 就漏出去了。
     */
    public List<Map<String, Object>> listMine() {
        Long merchantId = requireUserId();
        List<Long> productIds = productMapper.selectList(Wrappers.<Product>lambdaQuery()
                        .eq(Product::getMerchantId, merchantId)
                        .select(Product::getId))
                .stream().map(Product::getId).toList();
        if (productIds.isEmpty()) {
            return List.of();
        }
        return skuMapper.selectList(Wrappers.<ProductSku>lambdaQuery()
                        .in(ProductSku::getProductId, productIds)
                        .orderByAsc(ProductSku::getProductId)
                        .orderByAsc(ProductSku::getId))
                .stream().map(this::toVO).toList();
    }

    /** 商家创建 SKU */
    public Long create(Long productId, String skuCode, Map<String, String> spec,
                       Integer price, Integer stock) {
        Long merchantId = requireUserId();
        Product product = productMapper.selectById(productId);
        if (product == null || !merchantId.equals(product.getMerchantId())) {
            throw new BizException(403, "无权为该商品创建 SKU");
        }
        if (skuCode == null || skuCode.isBlank()) {
            throw new BizException("规格编码不能为空");
        }
        if (price == null || price <= 0) {
            throw new BizException("售价必须大于 0");
        }
        if (stock == null || stock < 0) {
            throw new BizException("库存不能小于 0");
        }
        // 前置查一次：让正常并发下的重复请求拿到友好提示，而不是一条 SQL 异常
        Long duplicated = skuMapper.selectCount(Wrappers.<ProductSku>lambdaQuery()
                .eq(ProductSku::getProductId, productId)
                .eq(ProductSku::getSkuCode, skuCode));
        if (duplicated != null && duplicated > 0) {
            throw new BizException("同款商品下规格编码不能重复");
        }

        ProductSku sku = new ProductSku();
        sku.setProductId(productId);
        sku.setSkuCode(skuCode.trim());
        sku.setSpecJson(writeSpec(spec));
        sku.setSpecDesc(describeSpec(spec));
        sku.setPrice(price);
        sku.setStock(stock);
        sku.setLockedStock(0);
        sku.setStatus(ProductSku.STATUS_ON);
        sku.setVersion(0);
        sku.setCreateTime(LocalDateTime.now());
        sku.setUpdateTime(LocalDateTime.now());
        try {
            skuMapper.insert(sku);
        } catch (DuplicateKeyException e) {
            // 兜底：并发下两个请求同时通过了前置查询，唯一索引 uk_product_sku_code 会拦下第二个
            log.warn("SKU 编码重复被唯一索引拦下 productId={}, skuCode={}", productId, skuCode);
            throw new BizException("同款商品下规格编码不能重复");
        }
        return sku.getId();
    }

    /** 商家改价 / 改库存 / 上下架（只覆盖传入的字段，null 表示不改） */
    public void update(Long skuId, Integer price, Integer stock, Integer status) {
        Long merchantId = requireUserId();
        ProductSku sku = skuMapper.selectById(skuId);
        if (sku == null) {
            throw new BizException("SKU 不存在");
        }
        Product product = productMapper.selectById(sku.getProductId());
        if (product == null || !merchantId.equals(product.getMerchantId())) {
            throw new BizException(403, "无权修改该 SKU");
        }
        if (price != null && price <= 0) {
            throw new BizException("售价必须大于 0");
        }
        if (stock != null && stock < 0) {
            throw new BizException("库存不能小于 0");
        }
        if (status != null && !Objects.equals(status, ProductSku.STATUS_ON)
                && !Objects.equals(status, ProductSku.STATUS_OFF)) {
            throw new BizException("状态只能是 1（在售）或 0（下架）");
        }
        ProductSku patch = new ProductSku();
        patch.setId(skuId);
        patch.setPrice(price);
        patch.setStock(stock);
        patch.setStatus(status);
        patch.setUpdateTime(LocalDateTime.now());
        skuMapper.updateById(patch);
    }

    /** 规格 Map → JSON（保持插入顺序，方便商家对照） */
    private String writeSpec(Map<String, String> spec) {
        if (spec == null || spec.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(spec);
        } catch (JsonProcessingException e) {
            throw new BizException("规格格式不正确");
        }
    }

    /** 规格 Map → 展示串，如 {"颜色":"黑","尺码":"42"} → "黑 / 42" */
    private String describeSpec(Map<String, String> spec) {
        if (spec == null || spec.isEmpty()) {
            return "";
        }
        return spec.values().stream().collect(Collectors.joining(" / "));
    }

    private Map<String, Object> toVO(ProductSku sku) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", sku.getId());
        vo.put("productId", sku.getProductId());
        vo.put("skuCode", sku.getSkuCode());
        vo.put("specDesc", sku.getSpecDesc());
        vo.put("specJson", sku.getSpecJson());
        vo.put("price", sku.getPrice());
        vo.put("stock", sku.getStock());
        vo.put("status", sku.getStatus());
        return vo;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
