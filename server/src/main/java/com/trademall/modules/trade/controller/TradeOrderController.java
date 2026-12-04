package com.trademall.modules.trade.controller;

import com.trademall.common.result.R;
import com.trademall.modules.trade.service.AfterSaleService;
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
    private final AfterSaleService afterSaleService;

    @Operation(summary = "结算购物车中已勾选的行（下单，可带一张优惠券）")
    @PostMapping
    public R<Map<String, Object>> create(@RequestBody @Validated CreateRequest request) {
        // userCouponId 为空即无券下单：走的是与改动前完全相同的路径
        return R.ok(tradeOrderService.createOrderWithCoupon(request.addressId(), request.userCouponId()));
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

    @Operation(summary = "申请部分退款（按订单行、按件退，一单可多次）")
    @PostMapping("/{orderNo}/refund")
    public R<Map<String, Object>> applyPartialRefund(
            @PathVariable String orderNo,
            @RequestBody @Validated PartialRefundRequest request) {
        // 控制器 DTO 与服务层入参是两个类型：控制器只负责入参校验与解包，
        // 服务层不接受 HTTP 结构，也就不会被"加一个请求字段"牵着改规则
        List<AfterSaleService.PartialRefundRequest.ItemLine> lines = request.items().stream()
                .map(line -> new AfterSaleService.PartialRefundRequest.ItemLine(
                        line.orderItemId(), line.quantity()))
                .toList();
        return R.ok(afterSaleService.applyPartial(orderNo,
                new AfterSaleService.PartialRefundRequest(request.reason(), lines)));
    }

    /** 只收「哪一行 + 几件」：金额由服务端按订单快照算，客户端传金额等于把定价权交出去 */
    public record PartialRefundRequest(String reason, List<Line> items) {
        public record Line(Long orderItemId, Integer quantity) {
        }
    }

    /** userCouponId 可空：不传 / 传 null 就是无券下单，与改动前的请求体完全兼容 */
    public record CreateRequest(@NotNull Long addressId, Long userCouponId) {
    }

    public record AfterSaleRequest(String reason) {
    }
}
