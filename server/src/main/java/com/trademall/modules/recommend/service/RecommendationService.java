package com.trademall.modules.recommend.service;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.recommend.entity.UserRecommendation;
import com.trademall.modules.recommend.mapper.UserRecommendationMapper;
import com.trademall.modules.recommend.vo.RecommendProduct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 商品推荐的<b>在线侧</b>（Gorse 里的 server 角色：只做在线读，一次计算都不做）。
 *
 * <p><b>「只查不算」不是靠自觉，是靠依赖：</b>本类只注入 {@link UserRecommendationMapper}，
 * 而信号表（{@code trade_order} / {@code user_favorite} / {@code user_browse_history}）的
 * Mapper 一个都不在它的字段里 —— 想「顺手现算一下」的人连方法都调不到。
 * 计算全部在 {@link RecommendationJob} 里离线完成，两边只通过 {@code user_recommendation} 这张表见面。
 * 这条边界有 {@code RecommendationServiceTest} 的 {@code verify} 断言钉住。
 *
 * <p><b>一次请求的往返次数固定为 2</b>：① 按 {@code idx_user_score} 取前 N 行结果；
 * ② 一次 {@code id IN (...)} 批量取商品。与页大小无关，也不随数据量增长 ——
 * 这正是「离线算好」换来的东西：请求路径上没有任何聚合、任何 join、任何相似度计算。
 *
 * <p><b>为什么空结果要回热销榜，而不是返回空列表</b>：空列表的含义是「没有推荐」，
 * 而用户想要的只是「看点东西」。新用户没信号、老用户这轮还没算到、推荐行指向的商品全下架了，
 * 这几种情况都会让个性化结果为空，但它们都不该表现为一个空白页面。
 * 热销榜是<b>离线写好的</b>（{@code user_id = 0}），所以兜底同样是一次索引点查，不是现算。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecommendationService {

    /** 分页默认条数（public：控制器要用它填默认值，重写一份 20 只会多一个会漂移的数字） */
    public static final int DEFAULT_LIMIT = 20;

    /** 分页上限：与收藏/足迹列表的 50 一致，避免「拉一页把整张结果表读出来」 */
    static final int MAX_LIMIT = 50;

    private final UserRecommendationMapper recommendationMapper;

    /**
     * 取当前登录用户的推荐，个性化结果为空时自动退回热销榜。
     *
     * <p>分页是「在已经算好的前 50 条里翻页」（{@code OFFSET}），不是重新计算：
     * 一个用户的结果集合在下一轮任务之前是固定的，翻页自然稳定。
     * 注意 OFFSET 深翻会退化成扫描，但结果表每用户最多 50 条，翻不到第 3 页。
     *
     * @param limit 条数，上限 {@value #MAX_LIMIT}，越界钳位而不是报错（前端多要几条不该是 400）
     * @param page  页码，从 1 开始；小于 1 视为 1
     */
    public Map<String, Object> recommend(int limit, int page) {
        Long userId = requireUserId();
        int size = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        int current = Math.max(page, 1);
        long offset = (long) (current - 1) * size;

        List<UserRecommendation> rows = recommendationMapper.selectTop(userId, size, offset);
        boolean fallback = false;
        if (rows.isEmpty() && current == 1) {
            // 只有第一页才兜底：第 2 页空说明用户已经翻过个性化结果了，
            // 这时再塞热销榜会让他看到「第 2 页突然换了一批没关系的东西」
            fallback = true;
            rows = recommendationMapper.selectTop(UserRecommendation.HOT_USER_ID, size, 0);
        }
        List<Map<String, Object>> list = attachProducts(rows);
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("page", current);
        vo.put("size", size);
        // fallback 必须对外可见：它是「这批结果是兜底的」这一事实，前端据此显示"大家都在买"
        vo.put("fallback", fallback);
        vo.put("list", list);
        return vo;
    }

    /**
     * 给推荐行批量补上商品信息（<b>一次查询，不做 N+1</b>）。
     *
     * <p>逐条 {@code selectById} 在 50 条一页时是 51 次往返，而一次 {@code IN (...)} 恒为 1 次。
     *
     * <p><b>商品已被删除时丢掉这一行</b>（而不是留个空壳）：推荐位与「我的收藏」不一样 ——
     * 收藏是用户自己的东西，收藏过的东西不该凭空消失；而推荐是我们塞给他的，
     * 塞一个连标题都没有的空位没有意义。已下架（{@code status != 1}）的仍然保留并标
     * {@code available=false}：它还能看详情，只是不能买。
     */
    private List<Map<String, Object>> attachProducts(List<UserRecommendation> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<Long> productIds = rows.stream().map(UserRecommendation::getProductId)
                .collect(Collectors.toCollection(HashSet::new));
        Map<Long, RecommendProduct> products = recommendationMapper.selectProductBriefs(productIds).stream()
                .collect(Collectors.toMap(RecommendProduct::getId, Function.identity(), (a, b) -> a));

        List<Map<String, Object>> list = new ArrayList<>(rows.size());
        for (UserRecommendation row : rows) {
            RecommendProduct product = products.get(row.getProductId());
            if (product == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", row.getProductId());
            item.put("title", product.getTitle());
            item.put("originPrice", product.getOriginPrice());
            item.put("coverColor", product.getCoverColor());
            item.put("categoryId", product.getCategoryId());
            item.put("ratingAvg", product.getRatingAvg());
            item.put("available", Integer.valueOf(1).equals(product.getStatus()));
            // 分数与理由是「为什么推荐它」的唯一凭证，一起返回：前端可以按 reason 分组，
            // 排查时也不必再去反推算法
            item.put("score", row.getScore());
            item.put("reason", row.getReason());
            list.add(item);
        }
        return list;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}