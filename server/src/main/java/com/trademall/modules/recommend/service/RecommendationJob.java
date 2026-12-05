package com.trademall.modules.recommend.service;

import com.trademall.modules.recommend.entity.UserRecommendation;
import com.trademall.modules.recommend.mapper.UserRecommendationMapper;
import com.trademall.modules.recommend.vo.ProductCategoryRef;
import com.trademall.modules.recommend.vo.ProductStat;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 商品推荐的<b>离线计算</b>（Gorse 里的 worker 角色：为用户离线算，算完就存）。
 *
 * <p><b>为什么不放在请求路径上算</b>：一次推荐需要读订单明细、读收藏、读足迹、按类目聚合销量、
 * 再排序 —— 那是几百行扫描 + 若干次聚合。放在 {@code GET /api/recommend} 里意味着
 * 每一次下拉刷新都跑一遍，热门用户一多就把数据库按在推荐位上摩擦。所以这里把计算前移到定时任务：
 * 在线侧只按 {@code (user_id, score)} 索引取前 N 行，一两个索引点查就结束。
 * 代价是结果有延迟（默认每小时一轮），但推荐本来就不需要秒级新鲜。
 *
 * <p><b>为什么分批（每批 {@value #USER_BATCH} 个用户）</b>：用户量无上限而堆有上限。
 * 一次 {@code SELECT DISTINCT user_id} 把所有人捞进内存，在真实数据上就是一次 OOM，
 * 而它发生在没人盯着的定时任务里。游标分页把内存占用钉死在「一批 200 个 ID + 一个用户的结果」，
 * 与总用户数无关。
 *
 * <p><b>为什么单个用户失败要单独 catch</b>：一个用户的脏数据（比如某个商品 ID 指向了已删除的行）
 * 不该让后面 10 万个用户这一轮都没有推荐。这与 {@code OrderTimeoutFallbackScanner} 里
 * 「单条订单失败不影响其它订单」是同一条原则 —— 批量任务里，失败必须是可隔离的。
 *
 * <p><b>异常绝不外抛</b>：{@code @Scheduled} 方法抛出异常时 Spring 只记一条日志、下一轮照跑，
 * 但这一轮里已经算好的那部分会丢掉。这里在循环内部隔离，整轮再兜一层，让「任务炸了」
 * 最多表现为「这一轮推荐没更新」，而不是「业务受影响」——推荐是增值功能，不是主链路。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecommendationJob {

    /** 每批处理多少个用户：200 与兜底扫描任务同一个量级，一批的内存占用是小几百 KB */
    static final int USER_BATCH = 200;

    /** 每个用户最多保留多少条推荐：50 是「一屏半」，再多用户也不会翻到，白占索引 */
    static final int MAX_PER_USER = 50;

    /** 热销榜的条数：与用户推荐同一个上限，兜底时直接取前 limit 条 */
    static final int HOT_SIZE = 50;

    private final UserRecommendationMapper recommendationMapper;

    @Scheduled(initialDelayString = "${trademall.recommend.initial-delay-ms:60000}",
            fixedDelayString = "${trademall.recommend.interval-ms:3600000}")
    public void refresh() {
        long startedAt = System.currentTimeMillis();
        try {
            // 热销榜先算：它是冷启动与兜底的唯一来源，必须比个性化结果更「一定存在」。
            // 万一后面的用户循环整段炸了，热销榜也已经就位，在线接口仍然有东西可返回
            refreshHot();
            refreshUsers();
            log.info("推荐结果刷新完成，耗时 {}ms", System.currentTimeMillis() - startedAt);
        } catch (Exception e) {
            // 推荐是增值功能：算不出来就是这一轮没更新，绝不能把异常抛出去影响调度线程与业务
            log.error("推荐结果刷新异常（不影响业务，下一轮重试）", e);
        }
    }

    /**
     * 全站热销榜写入 {@link UserRecommendation#HOT_USER_ID} 那一组行。
     *
     * <p>它排序的口径是 {@code 销量 desc, 评分 desc, id asc}，见
     * {@code UserRecommendationMapper#selectHotCandidates}。第三列 {@code id} 不是凑数：
     * 销量与评分都相同的两个商品必须有稳定顺序，否则两轮之间兜底榜会莫名其妙地对调。
     */
    void refreshHot() {
        List<ProductStat> hot = recommendationMapper.selectHotCandidates(HOT_SIZE);
        if (hot.isEmpty()) {
            // 商品表空着（新部署）时什么都不写，也不删旧行：删了只会让兜底彻底没有数据
            log.info("没有上架商品，跳过热销榜");
            return;
        }
        long maxSales = hot.stream().mapToLong(s -> s.getSales() == null ? 0L : s.getSales()).max().orElse(0L);
        int maxRating = hot.stream().mapToInt(s -> s.getRatingAvg() == null ? 0 : s.getRatingAvg()).max().orElse(0);

        LocalDateTime now = LocalDateTime.now();
        List<UserRecommendation> rows = new ArrayList<>(hot.size());
        for (ProductStat stat : hot) {
            // 热销榜不带类目权重（它对所有人都一样），权重取满分，
            // 于是 score 就退化成「销量 0.6 + 评分 0.4」本身 —— 与个性化结果同一个尺度，
            // 前端不需要为兜底数据换一套展示逻辑
            rows.add(UserRecommendation.of(UserRecommendation.HOT_USER_ID, stat.getProductId(),
                    RecommendationScorer.score(salesOf(stat), maxSales, ratingOf(stat), maxRating,
                            RecommendationScorer.MAX_WEIGHT),
                    UserRecommendation.REASON_HOT, now));
        }
        // 顺序：先 upsert 再删掉掉榜的旧行。反过来（先全删再插）会留下一个「热销榜为空」的窗口，
        // 而热销榜正是兜底本身 —— 它一空，新用户就会看到一个空列表。见 deleteStale 的注释
        recommendationMapper.insertBatch(rows);
        recommendationMapper.deleteStale(UserRecommendation.HOT_USER_ID,
                rows.stream().map(UserRecommendation::getProductId).toList());
    }

    /**
     * 逐个用户算推荐。游标从 0 开始翻，直到某一页不满一批为止。
     *
     * <p>游标是 {@code lastUserId} 而不是 {@code offset}：见
     * {@code UserRecommendationMapper#selectSignalUserIds} 的注释（深分页会越翻越慢）。
     */
    void refreshUsers() {
        long cursor = 0L;
        int batchNo = 0;
        int succeeded = 0;
        int failed = 0;
        while (true) {
            List<Long> userIds = recommendationMapper.selectSignalUserIds(cursor, USER_BATCH);
            if (userIds.isEmpty()) {
                break;
            }
            batchNo++;
            for (Long userId : userIds) {
                try {
                    // 顺序是「先算，再写，最后删掉榜的」，不是「先全删再算再插」：
                    // 算的过程中抛异常（脏数据、连接抖动）时该用户的旧结果还完整留着，
                    // 他看到的仍是上一轮的有效推荐，而不是一片空白 ——
                    // 先删再算会把一次可恢复的计算失败放大成「这个用户没有推荐」
                    List<UserRecommendation> rows = computeForUser(userId);
                    // 算成功才覆盖。空结果说明他这一轮的信号已经指向不了任何可用类目，
                    // 旧结果同样不该留着，否则推荐会一直挂着一件他早已不感兴趣的东西
                    if (rows.isEmpty()) {
                        recommendationMapper.deleteByUserId(userId);
                    } else {
                        // 先 upsert 再删掉掉榜的：顺序反过来会有一个「他没有任何推荐」的窗口，
                        // 那期间在线侧只能退到热销榜 —— 对老用户来说是把推荐换成了大路货
                        recommendationMapper.insertBatch(rows);
                        recommendationMapper.deleteStale(userId,
                                rows.stream().map(UserRecommendation::getProductId).toList());
                    }
                    succeeded++;
                } catch (Exception e) {
                    // 单个用户失败不影响其它人：这一条下一轮还会被扫到
                    failed++;
                    log.warn("用户推荐计算失败，跳过该用户 userId={}", userId, e);
                }
                cursor = Math.max(cursor, userId);
            }
            log.info("推荐任务第 {} 批完成：{} 个用户（累计成功 {}，失败 {}）",
                    batchNo, userIds.size(), succeeded, failed);
            if (userIds.size() < USER_BATCH) {
                break;
            }
        }
        if (batchNo > 0) {
            log.info("推荐任务结束：共 {} 批，成功 {} 个用户，失败 {} 个", batchNo, succeeded, failed);
        }
    }

    /**
     * 单个用户的推荐：偏好类目 → 该类目里没买过的商品 → 打分 → 取前 N。
     *
     * <p><b>冷启动：三类信号全空时不产生任何个性化结果</b>（返回空列表），
     * 在线接口读到空就退回热销榜。为什么不在这里给新用户硬塞热销榜：
     * 那等于把「热销」伪装成「为 TA 算的」，{@code reason} 会变成一句谎话；
     * 让在线侧显式走兜底，{@code reason} 才始终说得清这条结果是从哪来的。
     *
     * <p><b>算法（三步，每一步都能单独解释）</b>：
     * <ol>
     *   <li><b>偏好类目</b>：把买过/收藏过/浏览过的商品 ID 翻译成类目，每个类目取
     *       「最重的那件证据」作为权重（买 3 &gt; 收藏 2 &gt; 浏览 1，见
     *       {@link RecommendationScorer#weightOf}）；</li>
     *   <li><b>候选</b>：把这些类目下的<b>上架商品</b>整批取回，减掉「已买过」的
     *       （不能推荐用户刚买的东西）与「已在本轮结果里」的；</li>
     *   <li><b>排序打分</b>：{@code score = 类目权重 × (销量归一化 × 0.6 + 评分归一化 × 0.4)}，
     *       全程整数定点（×1000），见 {@link RecommendationScorer}。</li>
     * </ol>
     *
     * <p><b>为什么不做协同过滤</b>：这个量级的数据（演示/小站）算出来的相似度基本是噪声，
     * 而且推荐一条结果说不清依据 —— {@code reason} 那一列就是为了「说得清」才存在的。
     * 类目偏好法能一句话解释：「你买过手机，这是同类的其他手机」。
     */
    List<UserRecommendation> computeForUser(long userId) {
        Set<Long> bought = new HashSet<>(recommendationMapper.selectBoughtProductIds(userId));
        List<Long> favorites = recommendationMapper.selectFavoriteProductIds(userId);
        List<Long> browsed = recommendationMapper.selectBrowsedProductIds(userId);
        if (bought.isEmpty() && favorites.isEmpty() && browsed.isEmpty()) {
            // 冷启动：没有信号就没有个性化，把判断留给在线侧的兜底
            return List.of();
        }

        Map<Long, Integer> categoryWeights = resolveCategoryWeights(bought, favorites, browsed);
        if (categoryWeights.isEmpty()) {
            // 信号全指向已下架/未归类商品：没有可用类目，同样走兜底
            return List.of();
        }

        List<ProductStat> candidates = recommendationMapper.selectCategoryCandidates(categoryWeights.keySet());
        if (candidates.isEmpty()) {
            return List.of();
        }
        long maxSales = candidates.stream().mapToLong(s -> s.getSales() == null ? 0L : s.getSales()).max().orElse(0L);
        int maxRating = candidates.stream().mapToInt(s -> s.getRatingAvg() == null ? 0 : s.getRatingAvg()).max().orElse(0);

        List<Scored> scored = new ArrayList<>(candidates.size());
        for (ProductStat stat : candidates) {
            // 已买过的不推：用户刚买完的东西再推一遍，是推荐系统最典型的「没看订单表」的错
            if (bought.contains(stat.getProductId())) {
                continue;
            }
            Integer weight = categoryWeights.get(stat.getCategoryId());
            if (weight == null || weight <= 0) {
                continue;
            }
            int score = RecommendationScorer.score(salesOf(stat), maxSales, ratingOf(stat), maxRating, weight);
            scored.add(new Scored(stat, weight, score));
        }
        // score 相同时按 productId 升序：没有这一条，同一份数据两次算出来的顺序可能不同，
        // 覆盖写就会让用户看到榜单在自己重排
        scored.sort(Comparator.comparingInt(Scored::score).reversed()
                .thenComparing(s -> s.stat().getProductId()));

        LocalDateTime now = LocalDateTime.now();
        List<UserRecommendation> rows = new ArrayList<>(Math.min(MAX_PER_USER, scored.size()));
        for (Scored item : scored) {
            if (rows.size() >= MAX_PER_USER) {
                break;
            }
            rows.add(UserRecommendation.of(userId, item.stat().getProductId(), item.score(),
                    RecommendationScorer.reasonOf(item.weight()), now));
        }
        return rows;
    }

    /**
     * 把三类信号商品的类目翻译成「类目 → 权重」。
     *
     * <p>权重取<b>最大值</b>而不是求和，理由见 {@link RecommendationScorer} 的类注释。
     * 三类商品 ID 合起来只查一次商品表：分开查三次会让每个用户多两次往返，
     * 而一万个用户就是两万次。
     *
     * <p>已买商品也要参与类目计算 —— 它是<b>最强</b>的偏好证据。
     * 注意这只影响「推哪个类目」，不影响「推哪个商品」：已买的那个商品本身仍然被排除。
     */
    Map<Long, Integer> resolveCategoryWeights(Set<Long> bought, List<Long> favorites, List<Long> browsed) {
        Set<Long> allIds = new LinkedHashSet<>(bought);
        allIds.addAll(favorites);
        allIds.addAll(browsed);
        if (allIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> productToCategory = new HashMap<>();
        for (ProductCategoryRef ref : recommendationMapper.selectCategoryRefs(allIds)) {
            productToCategory.put(ref.getProductId(), ref.getCategoryId());
        }

        Map<Long, Integer> weights = new HashMap<>();
        // 顺序即优先级：先算浏览（最弱），再算收藏，最后算买过（最强），
        // 每一步都用 max 合并，于是「更重的证据总能覆盖更轻的」而不依赖遍历顺序的巧合
        accumulate(weights, productToCategory, browsed, RecommendationScorer.WEIGHT_BROWSED);
        accumulate(weights, productToCategory, favorites, RecommendationScorer.WEIGHT_FAVORITED);
        accumulate(weights, productToCategory, bought, RecommendationScorer.WEIGHT_BOUGHT);
        return weights;
    }

    private static void accumulate(Map<Long, Integer> weights, Map<Long, Long> productToCategory,
                                   Iterable<Long> productIds, int weight) {
        for (Long productId : productIds) {
            Long categoryId = productToCategory.get(productId);
            if (categoryId == null) {
                // 已下架 / 已删除 / 未归类：这不是「一个类目」，不该成为偏好来源
                continue;
            }
            weights.merge(categoryId, weight, Math::max);
        }
    }

    private static long salesOf(ProductStat stat) {
        return stat.getSales() == null ? 0L : stat.getSales();
    }

    private static int ratingOf(ProductStat stat) {
        return stat.getRatingAvg() == null ? 0 : stat.getRatingAvg();
    }

    /** 打分中间结果：把「商品 / 权重 / 分数」绑在一起，排序时不必反复回表算 */
    private record Scored(ProductStat stat, int weight, int score) {
    }
}