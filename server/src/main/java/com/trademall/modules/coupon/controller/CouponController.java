package com.trademall.modules.coupon.controller;

import com.trademall.common.result.R;
import com.trademall.modules.coupon.service.CouponService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 买家侧优惠券接口。<b>没有任何一个方法接收 userId</b>：
 * 领券、查券都只认 UserContext 里的当前用户，请求体里带 userId 等于把越权入口交给调用方
 * （与 {@code TradeOrderController} 同一套约定）。
 *
 * <p>商家发券走 {@code /api/merchant/coupon}，不放这里：
 * 买家接口与商家接口的鉴权口径不同，混在同一个控制器里迟早会漏掉一次角色校验。
 */
@Tag(name = "优惠券（买家侧）")
@RestController
@RequestMapping("/api/coupon")
@RequiredArgsConstructor
public class CouponController {

    private final CouponService couponService;

    @Operation(summary = "领券中心：当前可领取的券")
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list() {
        return R.ok(couponService.availableTemplates());
    }

    @Operation(summary = "领取优惠券（受到发放总量与每人限领的双重约束）")
    @PostMapping("/{templateId}/claim")
    public R<Map<String, Object>> claim(@PathVariable Long templateId) {
        return R.ok(couponService.claim(templateId));
    }

    @Operation(summary = "我的优惠券（可按 status 过滤：UNUSED/LOCKED/USED）")
    @GetMapping("/mine")
    public R<List<Map<String, Object>>> mine(@RequestParam(required = false) String status) {
        return R.ok(couponService.myCoupons(status));
    }
}
