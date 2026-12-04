package com.trademall.modules.category.controller;

import com.trademall.common.result.R;
import com.trademall.modules.category.entity.ProductCategory;
import com.trademall.modules.category.service.CategoryService;
import com.trademall.modules.category.vo.CategoryNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 商品类目（买家侧，只读）。
 *
 * <p>只读是刻意的：类目的写操作全部在商家后台（{@code MerchantController}）背后，
 * 买家侧接口多一个写通道，就多一个「谁能改导航结构」的问题要回答。
 */
@Tag(name = "商品类目（买家侧）")
@RestController
@RequestMapping("/api/category")
@RequiredArgsConstructor
public class CategoryController {

    private final CategoryService categoryService;

    @Operation(summary = "完整三级类目树", description = "一次查库 + 内存组树，不含停用类目；children 恒非 null")
    @GetMapping("/tree")
    public R<List<CategoryNode>> tree() {
        return R.ok(categoryService.tree());
    }

    @Operation(summary = "某个类目的直接子类目", description = "不含停用类目；类目不存在时返回空列表而不是报错")
    @GetMapping("/{id}/children")
    public R<List<ProductCategory>> children(@PathVariable Long id) {
        return R.ok(categoryService.children(id));
    }
}
