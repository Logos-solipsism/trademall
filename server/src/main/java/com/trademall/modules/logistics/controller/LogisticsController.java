package com.trademall.modules.logistics.controller;

import com.trademall.common.result.R;
import com.trademall.modules.logistics.service.LogisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 买家侧：查一个订单的物流轨迹。
 *
 * <p>路径是 {@code /api/order/{orderNo}/logistics} 而不是另起一个 {@code /api/logistics}：
 * 物流是订单的子资源，归属校验的语义（「这是不是你的订单」）挂在同一个前缀下才读得通，
 * 而且与订单详情 {@code /api/order/{orderNo}} 是一眼可见的父子关系。
 *
 * <p>它读的是普通订单（{@code trade_order}）—— 也就是唯一有发货动作的那条链路。
 * 秒杀订单（{@code seckill_order}）没有发货与快递概念，所以这里查不到它，返回的是 404：
 * 给它伪造一套物流比明确说「这单没有物流」更糟。
 *
 * <p>商家侧的追加接口不在这里，挂在 {@code /api/merchant/order/{orderNo}/logistics}
 * （见 {@code MerchantTradeOrderController}）：履约写操作与买家读操作分开限流、分开审阅。
 */
@Tag(name = "物流轨迹")
@RestController
@RequestMapping("/api/order")
@RequiredArgsConstructor
public class LogisticsController {

    private final LogisticsService logisticsService;

    @Operation(summary = "我的订单的物流轨迹（按时间正序）",
            description = "只能查自己的订单：订单不存在 404，不是本人的 403")
    @GetMapping("/{orderNo}/logistics")
    public R<Map<String, Object>> traces(@PathVariable String orderNo) {
        return R.ok(logisticsService.tracesOfMine(orderNo));
    }
}
