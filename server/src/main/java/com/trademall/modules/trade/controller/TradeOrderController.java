package com.trademall.modules.trade.controller;

import com.trademall.common.result.R;
import com.trademall.modules.trade.service.TradeOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 普通订单（购物车结算）接口。<b>没有任何一个方法接收 userId</b>：
 * 下单、查询、支付、取消、退款申请全都用 UserContext 里的当前用户，
 * 请求体里带 userId 等于把越权入口交给调用方。
 */
@Tag(name = "普通订单")
@RestController
@RequestMapping("/api/order/trade")
@RequiredArgsConstructor
public class TradeOrderController {

    private final TradeOrderService tradeOrderService;

    @Operation(summary = "结算购物车中已勾选的行（下单）")
    @PostMapping
    public R<Map<String, Object>> create(@RequestBody @Validated CreateRequest request) {
        return R.ok(tradeOrderService.createOrder(request.addressId()));
    }

    @Operation(summary = "我的普通订单（最新 50 条）")
    @GetMapping("/mine")
    public R<List<Map<String, Object>>> mine() {
        return R.ok(tradeOrderService.myOrders());
    }

    @Operation(summary = "订单详情")
    @GetMapping("/{orderNo}")
    public R<Map<String, Object>> detail(@PathVariable String orderNo) {
        return R.ok(tradeOrderService.detailOfMine(orderNo));
    }

    @Operation(summary = "模拟支付")
    @PostMapping("/{orderNo}/pay")
    public R<Map<String, Object>> pay(@PathVariable String orderNo) {
        return R.ok(tradeOrderService.pay(orderNo));
    }

    @Operation(summary = "取消订单（仅待支付）")
    @PostMapping("/{orderNo}/cancel")
    public R<Map<String, Object>> cancel(@PathVariable String orderNo) {
        return R.ok(tradeOrderService.cancel(orderNo));
    }

    @Operation(summary = "确认收货（仅已发货）")
    @PostMapping("/{orderNo}/confirm")
    public R<Map<String, Object>> confirmReceipt(@PathVariable String orderNo) {
        return R.ok(tradeOrderService.confirmReceipt(orderNo));
    }

    @Operation(summary = "申请退款（整单，一单一申请）")
    @PostMapping("/{orderNo}/after-sale")
    public R<Map<String, Object>> applyAfterSale(@PathVariable String orderNo,
                                                 @RequestBody @Validated AfterSaleRequest request) {
        return R.ok(tradeOrderService.applyAfterSale(orderNo, request.reason()));
    }

    public record CreateRequest(@NotNull Long addressId) {
    }

    public record AfterSaleRequest(String reason) {
    }
}
