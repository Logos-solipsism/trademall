package com.trademall.modules.merchant.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.result.R;
import com.trademall.modules.auth.entity.SysUser;
import com.trademall.modules.merchant.service.MerchantReportService;
import com.trademall.modules.merchant.vo.MerchantReportVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 商家统计报表接口。
 *
 * <p>与 {@code MerchantController} 分成两个控制器的理由：那个类是"商家后台的增删改"（商品、活动、
 * 规格、类目、券），这里是<b>纯只读聚合</b>。两者的改动理由与性能特征完全不同 ——
 * 报表要走全表聚合，将来如需单独限流/缓存，边界已经在这里划好了。
 *
 * <p>权限：三个端点都走 {@code requireMerchant()}。商家能看到的是<b>自己店铺</b>的数据，
 * 而 merchant_id 直接取 {@code UserContext}（见 {@code MerchantReportService}），
 * 请求里没有、也不接受任何商家参数 —— 能指定商家就等于能看同行的营业额。
 *
 * <p>口径（只算实付 / 不含未支付 / 退款单列 / 按支付时间分组 / 服务器本地时区）写在
 * {@code MerchantReportMapper} 的类注释里，这里不重复，避免两处说法将来漂移。
 */
@Tag(name = "商家-统计报表")
@RestController
@RequestMapping("/api/merchant/report")
@RequiredArgsConstructor
public class MerchantReportController {

    /** 参数默认值与上限都在服务层（{@code MerchantReportService}），控制器不做第二套校验 */
    private static final String DAYS_DESC = "统计最近多少天（1~90，默认 30）；超过 90 直接拒绝，不做静默截断";

    private final MerchantReportService reportService;

    @Operation(summary = "经营总览：营业额 / 退款额 / 订单数 / 客单价", description = DAYS_DESC)
    @GetMapping("/overview")
    public R<MerchantReportVO.Overview> overview(
            @RequestParam(name = "days", required = false) Integer days) {
        requireMerchant();
        return R.ok(reportService.overview(days));
    }

    @Operation(summary = "销量 Top N", description = DAYS_DESC + "；limit 默认 10，最多 50，按件数倒序")
    @GetMapping("/top-products")
    public R<List<MerchantReportVO.TopProduct>> topProducts(
            @RequestParam(name = "days", required = false) Integer days,
            @RequestParam(name = "limit", required = false) Integer limit) {
        requireMerchant();
        return R.ok(reportService.topProducts(days, limit));
    }

    @Operation(summary = "按天时间序列（前端画折线）",
            description = DAYS_DESC + "；按支付时间归日，没有成交的那天补 0 而不是缺行")
    @GetMapping("/daily")
    public R<MerchantReportVO.Daily> daily(
            @RequestParam(name = "days", required = false) Integer days) {
        requireMerchant();
        return R.ok(reportService.daily(days));
    }

    /** 与其它商家接口同一判定：前端藏菜单只是体验，接口这一层必须自己挡 */
    private void requireMerchant() {
        if (!SysUser.ROLE_MERCHANT.equals(UserContext.role())) {
            throw new BizException(403, "只有商家账号可以执行该操作");
        }
    }
}
