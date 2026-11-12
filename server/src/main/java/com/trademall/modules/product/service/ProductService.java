package com.trademall.modules.product.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ProductService {

    private final ProductMapper productMapper;

    /** 买家侧：在售商品 */
    public List<Map<String, Object>> listOnline() {
        return productMapper.selectList(Wrappers.<Product>lambdaQuery()
                        .eq(Product::getStatus, 1)
                        .orderByDesc(Product::getCreateTime)
                        .last("limit 50"))
                .stream().map(this::toVO).toList();
    }

    /** 商家侧：我店铺的商品 */
    public List<Map<String, Object>> mine() {
        Long merchantId = requireUserId();
        return productMapper.selectList(Wrappers.<Product>lambdaQuery()
                        .eq(Product::getMerchantId, merchantId)
                        .orderByDesc(Product::getCreateTime))
                .stream().map(this::toVO).toList();
    }

    /**
     * 买家侧：单个商品详情。
     *
     * <p>下架商品与不存在的商品返回同一句提示：详情页对未登录也应有意义，
     * 区分「不存在」和「已下架」只会把商品库的存在性暴露给任何调用方。
     */
    public Map<String, Object> detail(Long id) {
        Product product = id == null ? null : productMapper.selectById(id);
        if (product == null || !Integer.valueOf(1).equals(product.getStatus())) {
            throw new BizException("商品不存在");
        }
        return toVO(product);
    }

    public Long create(String title, String description, Integer originPrice, String coverColor) {
        Long merchantId = requireUserId();
        Product product = new Product();
        product.setMerchantId(merchantId);
        product.setTitle(title);
        product.setDescription(description == null ? "" : description);
        product.setOriginPrice(originPrice);
        product.setCoverColor(coverColor == null || coverColor.isBlank() ? "#4f7cff" : coverColor);
        product.setStatus(1);
        product.setCreateTime(LocalDateTime.now());
        product.setUpdateTime(LocalDateTime.now());
        productMapper.insert(product);
        return product.getId();
    }

    private Map<String, Object> toVO(Product product) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", product.getId());
        vo.put("title", product.getTitle());
        vo.put("description", product.getDescription());
        vo.put("originPrice", product.getOriginPrice());
        vo.put("coverColor", product.getCoverColor());
        vo.put("status", product.getStatus());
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