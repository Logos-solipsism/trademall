package com.trademall.modules.trade.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.result.R;
import com.trademall.modules.auth.entity.SysUser;
import com.trademall.modules.trade.service.AfterSaleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 商家侧退款审批接口。
 *
 * <p>单独一个 controller（不往既有 MerchantController 里加方法）：退款审批属于交易域的写操作，
 * 和商品/活动管理的改动边界不同，分开放也好在网关层单独限流。
 *
 * <p>看不到、也处理不了别人家的退款单：列表按 merchant_id 过滤，
 * 审批前再用订单自己的 merchant_id 校验一次归属，两条路都拦。
 */
@Tag(name = "商家-退款审批")
@RestController
@RequestMapping("/api/merchant/after-sale")
@RequiredArgsConstructor
public class MerchantAfterSaleController {

    private final AfterSaleService afterSaleService;

    @Operation(summary = "本店退款申请列表")
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list() {
        requireMerchant();
        return R.ok(afterSaleService.merchantList());
    }

    @Operation(summary = "同意退款（APPLIED→APPROVED→REFUNDED）")
    @PostMapping("/{afterSaleNo}/approve")
    public R<Map<String, Object>> approve(@PathVariable String afterSaleNo) {
        requireMerchant();
        return R.ok(afterSaleService.approve(afterSaleNo));
    }

    @Operation(summary = "驳回退款（APPLIED→REJECTED，终态）")
    @PostMapping("/{afterSaleNo}/reject")
    public R<Map<String, Object>> reject(@PathVariable String afterSaleNo,
                                         @RequestBody(required = false) RejectRequest request) {
        requireMerchant();
        return R.ok(afterSaleService.reject(afterSaleNo, request == null ? null : request.remark()));
    }

    @Operation(summary = "本店部分退款申请列表")
    @GetMapping("/refund/list")
    public R<List<Map<String, Object>>> refundList() {
        requireMerchant();
        return R.ok(afterSaleService.merchantRefundList());
    }

    @Operation(summary = "同意部分退款（APPLIED→APPROVED→REFUNDED，按结果决定订单是否转 REFUNDED）")
    @PostMapping("/refund/{refundNo}/approve")
    public R<Map<String, Object>> approveRefund(@PathVariable String refundNo) {
        requireMerchant();
        return R.ok(afterSaleService.approvePartial(refundNo));
    }

    @Operation(summary = "驳回部分退款（APPLIED→REJECTED，并把申请时占住的件数放回可退余量）")
    @PostMapping("/refund/{refundNo}/reject")
    public R<Map<String, Object>> rejectRefund(@PathVariable String refundNo,
                                               @RequestBody(required = false) RejectRequest request) {
        requireMerchant();
        return R.ok(afterSaleService.rejectPartial(refundNo, request == null ? null : request.remark()));
    }

    private void requireMerchant() {
        if (!SysUser.ROLE_MERCHANT.equals(UserContext.role())) {
            throw new BizException(403, "只有商家账号可以执行该操作");
        }
    }

    public record RejectRequest(String remark) {
    }
}
