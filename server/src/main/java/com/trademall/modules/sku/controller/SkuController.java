package com.trademall.modules.sku.controller;

import com.trademall.common.result.R;
import com.trademall.modules.sku.service.SkuService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 买家侧只看在售 SKU。放在独立控制器里而不是塞进 ProductController ——
 * 商品详情是既有链路，SKU 是新增维度，混在一起改一处就是在动一处线上逻辑。
 */
@Tag(name = "商品规格")
@RestController
@RequestMapping("/api/product")
@RequiredArgsConstructor
public class SkuController {

    private final SkuService skuService;

    @Operation(summary = "某商品的在售规格列表")
    @GetMapping("/{productId}/skus")
    public R<List<Map<String, Object>>> listByProduct(@PathVariable Long productId) {
        return R.ok(skuService.listByProduct(productId));
    }
}
