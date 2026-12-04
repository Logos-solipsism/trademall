package com.trademall.modules.trade.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.result.R;
import com.trademall.modules.auth.entity.SysUser;
import com.trademall.modules.logistics.service.LogisticsService;
import com.trademall.modules.trade.service.TradeOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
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
    private final LogisticsService logisticsService;

    @Operation(summary = "本店订单列表（最新 50 条）")
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list() {
        requireMerchant();
        return R.ok(tradeOrderService.merchantOrders());
    }

    /**
     * 发货（PAID→SHIPPED），可同时登记快递公司与运单号。
     *
     * <p>请求体可以整个不传（自送 / 无需物流），此时快递两列落成空串 —— 这是合法的一种发货方式。
     * 传了就必须成对：「只填公司」与「只填单号」都会被服务层拒掉，因为两种都只是
     * 「看起来有物流、实际查不到」的假数据。
     */
    @Operation(summary = "发货（PAID→SHIPPED）", description = "expressCompany 与 trackingNo 要么都填、要么都不填（都不填表示自送/无需物流）")
    @PostMapping("/{orderNo}/ship")
    public R<Map<String, Object>> ship(@PathVariable String orderNo,
                                       @RequestBody(required = false) ShipRequest request) {
        requireMerchant();
        ShipRequest body = request == null ? new ShipRequest(null, null) : request;
        return R.ok(tradeOrderService.ship(orderNo, body.expressCompany(), body.trackingNo()));
    }

    /**
     * 追加一条物流轨迹（仅 SHIPPED / COMPLETED）。
     *
     * <p><b>追加轨迹不改变订单状态</b>：状态只由发货与确认收货推进。让这里顺手改状态会立刻
     * 破坏状态机的唯一性 —— 补录一条三天前的轨迹时，难道要把已完成的订单退回 SHIPPED？
     *
     * <p>与发货放在同一个控制器：两者是履约域的相邻动作，同一个商家、同一套权限判定。
     */
    @Operation(summary = "追加物流轨迹（仅已发货/已完成）",
            description = "不改变订单状态；traceTime 不传取当前时间，statusDesc 必填")
    @PostMapping("/{orderNo}/logistics")
    public R<Map<String, Object>> appendTrace(@PathVariable String orderNo,
                                              @RequestBody TraceRequest request) {
        requireMerchant();
        return R.ok(logisticsService.append(orderNo, request.traceTime(),
                request.statusDesc(), request.location()));
    }

    /** 两个字段都可空：都空就是自送，不是漏填 */
    public record ShipRequest(String expressCompany, String trackingNo) {
    }

    /** statusDesc 必填由服务层判定，提示语与其它接口保持同一风格；traceTime 可空 = 现在 */
    public record TraceRequest(@DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime traceTime,
                               String statusDesc, String location) {
    }

    private void requireMerchant() {
        if (!SysUser.ROLE_MERCHANT.equals(UserContext.role())) {
            throw new BizException(403, "只有商家账号可以执行该操作");
        }
    }
}
