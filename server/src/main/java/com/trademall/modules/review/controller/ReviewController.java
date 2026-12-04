package com.trademall.modules.review.controller;

import com.trademall.common.result.R;
import com.trademall.modules.review.service.ReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 商品评价。
 *
 * <p>提交接口的请求体里<b>没有 userId</b>：评价人只能来自 {@code UserContext}（见 AGENTS.md 第 7 条）。
 * 这是与 {@code /api/agent/**} 同一条纪律 —— 用户身份永远不是客户端能声明的字段。
 */
@Tag(name = "商品评价")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ReviewController {

    private final ReviewService reviewService;

    @Operation(summary = "提交评价",
            description = "只允许评价已完成的订单行；同一订单行只能评一次（唯一索引兜底）；提交后同步累加商品评分聚合")
    @PostMapping("/review")
    public R<Map<String, Object>> submit(@RequestBody @Validated ReviewRequest request) {
        return R.ok(reviewService.submit(request.orderItemId(), request.rating(),
                request.content(), request.images(), request.anonymous()));
    }

    @Operation(summary = "商品评价列表", description = "按 createTime DESC, id DESC 分页；size 上限 50")
    @GetMapping("/product/{id}/reviews")
    public R<Map<String, Object>> page(@PathVariable Long id,
                                       @RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "10") int size) {
        return R.ok(reviewService.page(id, page, size));
    }

    /**
     * rating 在这里就卡住 1~5，Service 里再卡一次：注解挡住的是「明显不合法的请求」，
     * Service 里那道挡的是「任何绕过 Controller 的调用」—— 业务规则不该只活在一层。
     */
    public record ReviewRequest(@NotNull Long orderItemId,
                                @NotNull @Min(1) @Max(5) Integer rating,
                                String content,
                                String images,
                                Boolean anonymous) {
    }
}
