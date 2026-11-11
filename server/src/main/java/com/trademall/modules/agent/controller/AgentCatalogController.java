package com.trademall.modules.agent.controller;

import com.trademall.common.result.R;
import com.trademall.modules.agent.service.AgentCatalogQueryService;
import com.trademall.modules.agent.vo.AgentAfterSaleVO;
import com.trademall.modules.agent.vo.AgentProductDetailVO;
import com.trademall.modules.agent.vo.AgentProductVO;
import com.trademall.modules.agent.vo.AgentTradeOrderVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 商品目录 / 普通订单 / 退款单的只读接口（外部 Agent 服务）。
 *
 * <p>为什么和 {@link AgentController} 分成两个类：那个类的构造器是
 * {@code AgentController(AgentQueryService)}，被 {@code AgentControllerTest} 与
 * {@code AgentAuthWiringTest} 直接 {@code new} 出来。把新服务塞进去会让两条与本次改动
 * 无关的测试编译不过；而按业务域拆开（活动+秒杀订单 / 商品+普通订单+退款）本来也更清楚。
 * 两个类共用 {@code /api/agent} 前缀，对调用方仍是同一组接口。
 *
 * <p>与 {@link AgentController} 同样遵守三条约定：<b>全部 GET</b>、<b>全部只读</b>、
 * <b>统一走既有 R</b>。鉴权由 {@code AgentAuthInterceptor} 拦在 {@code /api/agent/**} 上，
 * 这里不重复实现。
 */
@Tag(name = "Agent 只读接口（外部服务）")
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentCatalogController {

    private final AgentCatalogQueryService agentCatalogQueryService;

    @Operation(summary = "商品目录（只读，分页）",
            description = "供下游按 offset 增量拉取建索引；只返回在售商品，按 id ASC 稳定排序，附带 skuCount 与 minPrice")
    @GetMapping("/products")
    public R<List<AgentProductVO>> products(@RequestParam(required = false) String keyword,
                                            @RequestParam(defaultValue = "20") int limit,
                                            @RequestParam(defaultValue = "0") int offset) {
        return R.ok(agentCatalogQueryService.products(keyword, limit, offset));
    }

    @Operation(summary = "商品详情（只读）", description = "商品本体 + 在售 SKU（price ASC, id ASC）；不存在/下架/删除一律业务错误")
    @GetMapping("/products/{productId}")
    public R<AgentProductDetailVO> productDetail(@PathVariable Long productId) {
        return R.ok(agentCatalogQueryService.productDetail(productId));
    }

    @Operation(summary = "普通订单查询（只读）",
            description = "userId 与 orderNo 至少给一个，都给取交集；返回订单元信息与商品明细，不含收货信息")
    @GetMapping("/trade-orders")
    public R<List<AgentTradeOrderVO>> tradeOrders(@RequestParam(required = false) Long userId,
                                                   @RequestParam(required = false) String orderNo) {
        return R.ok(agentCatalogQueryService.tradeOrders(userId, orderNo));
    }

    @Operation(summary = "退款单查询（只读）",
            description = "userId / orderNo / status 至少给一个；status 只接受 APPLIED/APPROVED/REJECTED/REFUNDED")
    @GetMapping("/after-sales")
    public R<List<AgentAfterSaleVO>> afterSales(@RequestParam(required = false) Long userId,
                                                @RequestParam(required = false) String orderNo,
                                                @RequestParam(required = false) String status) {
        return R.ok(agentCatalogQueryService.afterSales(userId, orderNo, status));
    }
}
