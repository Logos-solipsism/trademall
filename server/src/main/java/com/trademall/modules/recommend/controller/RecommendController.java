package com.trademall.modules.recommend.controller;

import com.trademall.common.result.R;
import com.trademall.modules.recommend.service.RecommendationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 买家侧：商品推荐。
 *
 * <p>接口本身没有任何逻辑，一切都在 {@link RecommendationService} 里 —— 这正是这批设计的目的：
 * 控制器 → 服务 → 一条索引查询，请求路径上没有计算的位置。
 *
 * <p>用户身份<b>只来自 {@code UserContext}</b>（由 JWT 拦截器写入），
 * 不接受任何 {@code userId} 请求参数 —— 见 AGENTS.md 第 7 条，
 * 否则任何人都能看别人的推荐（而推荐是「买过什么」的侧信道）。
 */
@Tag(name = "商品推荐（买家侧）")
@RestController
@RequestMapping("/api/recommend")
@RequiredArgsConstructor
public class RecommendController {

    private final RecommendationService recommendationService;

    /**
     * 我的推荐，分页；个性化结果为空时自动返回热销榜（{@code fallback=true}）。
     *
     * @param limit 条数，默认 20，上限 50（越界钳位，不报错）
     * @param page  页码，从 1 开始
     */
    @Operation(summary = "商品推荐", description = "离线算好、在线只查；结果为空时自动兜底为热销榜（fallback=true）")
    @GetMapping
    public R<Map<String, Object>> recommend(@RequestParam(required = false) Integer limit,
                                            @RequestParam(required = false) Integer page) {
        return R.ok(recommendationService.recommend(
                limit == null ? RecommendationService.DEFAULT_LIMIT : limit,
                page == null ? 1 : page));
    }
}
