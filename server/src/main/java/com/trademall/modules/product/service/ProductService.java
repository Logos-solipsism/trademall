package com.trademall.modules.product.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.category.service.CategoryService;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ProductService {

    /**
     * 商品列表一次最多返回多少条：不做分页，先按上限截断（与改动前一致）。
     *
     * <p>提成常量是因为「按类目筛选」之后这个上限的意义变了 —— 它现在是<b>单个类目之内</b>的
     * 截断上限，而不是全站前 50；把它写死在方法体里，改的人会以为自己在改一个无关的魔法数字。
     */
    private static final int LIST_LIMIT = 50;

    private final ProductMapper productMapper;
    private final CategoryService categoryService;

    /**
     * 买家侧：在售商品，可按类目筛选。
     *
     * <p><b>「传二级类目能查到三级类目下的商品」是怎么做到的：</b>
     * 先用 {@link CategoryService#subtreeIds(Long)} 把那棵子树展开成一个 ID 列表
     * （逐层向下取，最多 {@code MAX_LEVEL - 1} 次查询就收敛），再用一条
     * {@code category_id IN (...)} 把商品一次查回来。因此无论传的是一级、二级还是三级类目，
     * 拿到的都是「这一类目及其全部后代」的商品，而库往返恒为「展开 1~2 次 + 商品 1 次」，
     * 不会因为类目下的商品数变多而多一次查询。
     *
     * <p>被否决的两种写法：
     * <ul>
     *   <li><b>只按 category_id = ? 精确匹配</b>：那样传二级类目会得到空列表，
     *       而真实电商里「二级类目下的商品」几乎全都挂在三级 —— 这不是 bug，是需求没做完；</li>
     *   <li><b>join product_category 递归 CTE</b>：能一次查完，但子树的形状与筛选结果就只能在
     *       真库上验证，而本机没有 MySQL，纯单测跑不了（见 CategoryService 类注释第 1 条）。</li>
     * </ul>
     *
     * <p>{@code categoryId} 为 null / 0 时不筛选，行为与改动前逐条一致：
     * 老客户端不传这个参数时，拿到的仍是「全站在售商品前 50」。
     */
    public List<Map<String, Object>> listOnline(Long categoryId) {
        List<Long> categoryIds = categoryService.subtreeIds(categoryId);
        return productMapper.selectList(Wrappers.<Product>lambdaQuery()
                        .eq(Product::getStatus, 1)
                        // 空列表 = 不筛选；非空 = 只取这棵子树下的商品。
                        // 注意这里刻意<b>不</b>把 categoryId=0（未归类）也纳入：传了类目却把未归类商品
                        // 一起捞出来，等于告诉用户这个类目下有 200 件商品，点进去 190 件都不是这一类的。
                        .in(!categoryIds.isEmpty(), Product::getCategoryId, categoryIds)
                        .orderByDesc(Product::getCreateTime)
                        .last("limit " + LIST_LIMIT))
                .stream().map(this::toVO).toList();
    }

    /** 商家侧：我店铺的商品 */
    public List<Map<String, Object>> mine() {
        Long merchantId = requireUserId();
        return productMapper.selectList(Wrappers.<Product>lambdaQuery()
                        .eq(Product::getMerchantId, merchantId)
                        .orderByDesc(Product::getCreateTime))
                .stream().map(this::toVO).toList();
    }

    /**
     * 买家侧：单个商品详情。
     *
     * <p>下架商品与不存在的商品返回同一句提示：详情页对未登录也应有意义，
     * 区分「不存在」和「已下架」只会把商品库的存在性暴露给任何调用方。
     */
    public Map<String, Object> detail(Long id) {
        Product product = id == null ? null : productMapper.selectById(id);
        if (product == null || !Integer.valueOf(1).equals(product.getStatus())) {
            throw new BizException("商品不存在");
        }
        return toVO(product);
    }

    /**
     * 创建商品。
     *
     * <p>新增的 {@code categoryId} 是<b>可选</b>参数：不传 = 未归类（{@link Product#NO_CATEGORY}），
     * 传了就必须是可用的类目 —— 否则商品会挂在一个树上根本看不见的节点下面，
     * 表现为「后台明明选了类目，买家侧按类目却搜不到」，这种问题极难从现象反推原因。
     */
    public Long create(String title, String description, Integer originPrice, String coverColor,
                       Long categoryId) {
        Long merchantId = requireUserId();
        categoryService.requireUsable(categoryId);
        Product product = new Product();
        product.setMerchantId(merchantId);
        product.setTitle(title);
        product.setDescription(description == null ? "" : description);
        product.setOriginPrice(originPrice);
        product.setCoverColor(coverColor == null || coverColor.isBlank() ? "#4f7cff" : coverColor);
        product.setStatus(1);
        product.setCategoryId(categoryId == null ? Product.NO_CATEGORY : categoryId);
        // 聚合的初值必须是 0/0 而不是「查一次评价表算出来」：新建商品必然没有评价，
        // 而 choose-then-write 在这里只会给并发留下一个不必要的窗口。
        product.setRatingAvg(0);
        product.setReviewCount(0);
        // 收藏数同样是「新建即 0」：新商品必然没人收藏过，显式写 0 而不是依赖 DDL 默认值，
        // 与 ratingAvg / reviewCount 同一口径 —— 聚合列的初值是业务事实，应该能被断言
        product.setFavoriteCount(0);
        product.setCreateTime(LocalDateTime.now());
        product.setUpdateTime(LocalDateTime.now());
        productMapper.insert(product);
        return product.getId();
    }

    /**
     * 商品 VO。
     *
     * <p>{@code ratingAvg}（分×10 的整数）与 {@code reviewCount} 直接取聚合列：
     * 详情/列表都不做「实时 count(*)」，所以这两个数字的<b>唯一事实来源</b>是
     * {@code ProductMapper#applyRatingDelta} 维护的那两列。这也意味着它们可能因为历史原因
     * 与 product_review 的真实行数不一致 —— 那是数据修复脚本的事，不是在这里每次全表重算。
     */
    private Map<String, Object> toVO(Product product) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", product.getId());
        vo.put("title", product.getTitle());
        vo.put("description", product.getDescription());
        vo.put("originPrice", product.getOriginPrice());
        vo.put("coverColor", product.getCoverColor());
        vo.put("status", product.getStatus());
        vo.put("categoryId", product.getCategoryId());
        vo.put("ratingAvg", product.getRatingAvg());
        vo.put("reviewCount", product.getReviewCount());
        // 收藏数只做展示，不参与任何排序或检索（本批明确不做「猜你喜欢」，算法不在这一批）
        vo.put("favoriteCount", product.getFavoriteCount() == null ? 0 : product.getFavoriteCount());
        return vo;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
