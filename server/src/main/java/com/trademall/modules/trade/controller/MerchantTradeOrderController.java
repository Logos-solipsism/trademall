package com.trademall.modules.trade.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.result.R;
import com.trademall.modules.auth.entity.SysUser;
import com.trademall.modules.trade.service.TradeOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 商家侧订单履约接口（发货）。
 *
 * <p>发货属于履约域写操作，与退款审批（{@link MerchantAfterSaleController}）分成两个 controller：
 * 两者的改动边界不同，分开放也好在网关层按端点各自限流。
 *
 * <p>看不到、也发不了别人家的货：列表按订单 merchant_id 过滤，发货前再比对一次订单 merchant_id，
 * 两条路都拦。
 */
@Tag(name = "商家-订单发货")
@RestController
@RequestMapping("/api/merchant/order")
@RequiredArgsConstructor
public class MerchantTradeOrderController {

    private final TradeOrderService tradeOrderService;

    @Operation(summary = "本店订单列表（最新 50 条）")
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list() {
        requireMerchant();
        return R.ok(tradeOrderService.merchantOrders());
    }

    @Operation(summary = "发货（PAID→SHIPPED）")
    @PostMapping("/{orderNo}/ship")
    public R<Map<String, Object>> ship(@PathVariable String orderNo) {
        requireMerchant();
        return R.ok(tradeOrderService.ship(orderNo));
    }

    private void requireMerchant() {
        if (!SysUser.ROLE_MERCHANT.equals(UserContext.role())) {
            throw new BizException(403, "只有商家账号可以执行该操作");
        }
    }
}
