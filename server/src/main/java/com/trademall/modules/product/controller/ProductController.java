package com.trademall.modules.product.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.result.R;
import com.trademall.modules.favorite.service.BrowseHistoryRecorder;
import com.trademall.modules.product.service.ProductService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "商品（买家侧）")
@RestController
@RequestMapping("/api/product")
@RequiredArgsConstructor
public class ProductController {

    private final ProductService productService;
    private final BrowseHistoryRecorder browseHistoryRecorder;

    /**
     * 在售商品列表，可按类目筛选。
     *
     * <p>{@code categoryId} 传任意一级类目都会<b>包含其全部子类目</b>下的商品
     * （实现方式见 {@code ProductService#listOnline} 的注释）。不传 = 不筛选，
     * 与改动前逐条等价 —— 老前端不改代码也不会坏。
     */
    @Operation(summary = "在售商品列表", description = "categoryId 可选；传任意一级类目都会包含其全部子类目下的商品")
    @GetMapping("/list")
    public R<List<Map<String, Object>>> list(@RequestParam(required = false) Long categoryId) {
        return R.ok(productService.listOnline(categoryId));
    }

    /**
     * 商品详情。<b>顺带记一条浏览足迹</b>，但这条足迹不可能拖慢本次请求：
     *
     * <p>1) 身份与商品 ID 在<b>请求线程</b>上取好，再交给 {@link BrowseHistoryRecorder}；
     * {@code UserContext} 是 ThreadLocal，池线程里读不到，必须在交出控制权之前取值。
     *
     * <p>2) 提交之后<b>立刻</b>返回，不等写入完成 —— 详情本身已经有一次数据库往返，
     * 再同步插一条足迹就是它的两倍，而足迹只影响「我的足迹」这个低频页面。
     *
     * <p>3) 未登录（userId 为 null）直接跳过：足迹属于「我的」页面，没有身份就归不了属；
     * 但商品详情是公开页面，为了记足迹让游客看到 401 是本末倒置。
     *
     * <p>顺序也重要：<b>先取详情，成功了才记足迹</b>。商品不存在 / 已下架时
     * {@code detail} 会抛 BizException，此时足迹一行都不该落 —— 不能让「点了下架商品」
     * 在足迹里留下一条指向不存在商品的记录。
     */
    @Operation(summary = "商品详情")
    @GetMapping("/{id}")
    public R<Map<String, Object>> detail(@PathVariable Long id) {
        Map<String, Object> detail = productService.detail(id);
        browseHistoryRecorder.record(UserContext.userId(), id);
        return R.ok(detail);
    }
}
