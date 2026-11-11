package com.trademall.modules.cart.controller;

import com.trademall.common.result.R;
import com.trademall.modules.cart.service.CartService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 购物车接口。<b>没有任何一个方法接收 userId</b>：用户身份一律从 UserContext 取，
 * 请求体里带 userId 的写法等于把越权入口交给调用方。
 */
@Tag(name = "购物车")
@RestController
@RequestMapping("/api/cart")
@RequiredArgsConstructor
public class CartController {

    private final CartService cartService;

    @Operation(summary = "我的购物车（价格库存实时）")
    @GetMapping
    public R<List<Map<String, Object>>> list() {
        return R.ok(cartService.list());
    }

    @Operation(summary = "加入购物车（同规格累加）")
    @PostMapping
    public R<Void> add(@RequestBody @Validated AddRequest request) {
        cartService.add(request.skuId(), request.quantity());
        return R.ok();
    }

    @Operation(summary = "修改数量")
    @PutMapping("/{skuId}")
    public R<Void> updateQuantity(@PathVariable Long skuId, @RequestBody @Validated QuantityRequest request) {
        cartService.updateQuantity(skuId, request.quantity());
        return R.ok();
    }

    @Operation(summary = "勾选 / 取消勾选")
    @PutMapping("/{skuId}/selected")
    public R<Void> updateSelected(@PathVariable Long skuId, @RequestBody @Validated SelectedRequest request) {
        cartService.updateSelected(skuId, request.selected());
        return R.ok();
    }

    @Operation(summary = "删除一行")
    @DeleteMapping("/{skuId}")
    public R<Void> remove(@PathVariable Long skuId) {
        cartService.remove(skuId);
        return R.ok();
    }

    @Operation(summary = "清空购物车")
    @DeleteMapping
    public R<Void> clear() {
        cartService.clear();
        return R.ok();
    }

    public record AddRequest(@NotNull Long skuId, @NotNull Integer quantity) {
    }

    public record QuantityRequest(@NotNull Integer quantity) {
    }

    public record SelectedRequest(@NotNull Boolean selected) {
    }
}
