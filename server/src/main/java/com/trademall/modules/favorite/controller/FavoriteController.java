package com.trademall.modules.favorite.controller;

import com.trademall.common.result.R;
import com.trademall.modules.favorite.service.FavoriteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 收藏 / 浏览记录。
 *
 * <p>两个前缀放在同一个控制器里，是因为它们共享同一套身份来源与同一套「自己看自己的」
 * 校验：<b>没有任何一个方法接收 userId</b>，全部走 {@code UserContext}。
 * 把 userId 放进请求参数就等于把越权入口交给调用方（见 AGENTS.md 第 7 条）。
 */
@Tag(name = "收藏与足迹")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class FavoriteController {

    private final FavoriteService favoriteService;

    /**
     * 收藏。重复收藏是<b>幂等成功</b>（返回 added=false），不是 4xx：
     * 用户刷新页面、双击按钮都会触发重复收藏，把它当成错误只会让前端多写一条无意义的处理分支。
     */
    @Operation(summary = "收藏商品", description = "重复收藏幂等：added=false 表示早就收藏过，收藏数不会再加")
    @PostMapping("/favorite/{productId}")
    public R<Map<String, Object>> favorite(@PathVariable Long productId) {
        boolean added = favoriteService.favorite(productId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("productId", productId);
        data.put("favorited", true);
        data.put("added", added);
        return R.ok(data);
    }

    @Operation(summary = "取消收藏", description = "没收藏过也返回成功（removed=false），不会把计数减成负数")
    @DeleteMapping("/favorite/{productId}")
    public R<Map<String, Object>> unfavorite(@PathVariable Long productId) {
        boolean removed = favoriteService.unfavorite(productId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("productId", productId);
        data.put("favorited", false);
        data.put("removed", removed);
        return R.ok(data);
    }

    @Operation(summary = "我的收藏（收藏时间倒序，带商品信息）")
    @GetMapping("/favorite/list")
    public R<Map<String, Object>> favorites(@RequestParam(defaultValue = "1") int page) {
        return R.ok(favoriteService.list(page));
    }

    @Operation(summary = "我的浏览记录（最近浏览在前，同一商品只出现一次）")
    @GetMapping("/browse/history")
    public R<Map<String, Object>> history(@RequestParam(defaultValue = "1") int page) {
        return R.ok(favoriteService.history(page));
    }
}
