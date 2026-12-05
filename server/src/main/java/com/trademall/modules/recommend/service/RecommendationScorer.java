package com.trademall.modules.recommend.service;

import com.trademall.modules.recommend.entity.UserRecommendation;

/**
 * 推荐打分的<b>纯函数</b>：不碰数据库、不依赖 Spring、不出现浮点。
 *
 * <p>单独成类而不是散在任务里，理由与 {@code CouponAllocator} 相同：算错了不会抛异常，
 * 只会让推荐位慢慢变得莫名其妙，而这种错只能靠「算法本身能被单独断言」来防。
 *
 * <p><b>完整公式（顺序不能变）</b>：
 * <pre>
 *   类目偏好权重 w = max(买过 3, 收藏过 2, 浏览过 1)          —— 取最强证据，不叠加
 *   销量归一化   ns = 销量  × 1000 / 该类目内最大销量          —— 整数除法，0..1000
 *   评分归一化   nr = 评分×10 × 1000 / 该类目内最大评分×10      —— 同上
 *   综合         c  = (ns × 6 + nr × 4) / 10                  —— 销量 0.6 / 评分 0.4
 *   score = c × w / 3                                         —— 0..1000，1000 = 满分
 * </pre>
 *
 * <p><b>为什么权重取 max 而不是把三类信号加起来</b>：加起来的话，「浏览过 5 件 A 类目」
 * 会压过「买了 1 件 B 类目」—— 而浏览是最弱的信号（看过没买，可能只是好奇）。
 * 取 max 让每类证据最多说一次话，语义是「这个类目里你做过的最重的那件事」。
 *
 * <p><b>为什么先归一化再乘权重，而不是直接用销量数字</b>：不同类目的销量量级差两个数量级
 * （耳机类目卖 10 万件、小众乐器卖 3 件），直接比销量等于永远只推最大的那类。
 * 归一化把每个类目内部的相对好坏拉到同一个尺度，跨类目才可比。
 *
 * <p><b>为什么全程整数</b>：见 AGENTS.md 第 4 条（金额与评分不出现 double/float）。
 * 这里虽然不是金额，但同一个理由成立 —— 浮点排序在极端情况下会给出
 * {@code 0.1 + 0.2 > 0.3} 那种「顺序自己变了」的结果，而推荐顺序要可复现，
 * 否则同一个用户两次刷新看到不同的榜单，就再也无法判断是算法问题还是数据问题。
 * 乘 1000 的定点数在 1/1000 的精度上完全够用：这已经远小于任何真实数据的噪声。
 */
public final class RecommendationScorer {

    /** 证据强度：买过 &gt; 收藏过 &gt; 浏览过。数字本身就是权重，改之前先想清楚它们的分母（{@link #MAX_WEIGHT}） */
    public static final int WEIGHT_BOUGHT = 3;
    public static final int WEIGHT_FAVORITED = 2;
    public static final int WEIGHT_BROWSED = 1;

    /** 权重上限：score 的分母。它保证 1000 始终是「最强证据 + 最好卖好评分」的满分 */
    public static final int MAX_WEIGHT = WEIGHT_BOUGHT;

    /** 销量在综合分里的占比（0.6）与评分占比（0.4），两者之和必须是 {@link #TOTAL_PARTS} */
    public static final int SALES_PARTS = 6;
    public static final int RATING_PARTS = 4;
    public static final int TOTAL_PARTS = SALES_PARTS + RATING_PARTS;

    /** 定点数倍率：分数一律 ×1000 存整数 */
    public static final int SCALE = 1000;

    private RecommendationScorer() {
    }

    /**
     * 类目偏好权重 = 该用户在这个类目里做过的最重的那件事。
     *
     * @param bought    在这个类目里买过
     * @param favorited 在这个类目里收藏过
     * @param browsed   在这个类目里浏览过
     * @return 0 表示这个类目没有任何证据（不该成为候选来源）
     */
    public static int weightOf(boolean bought, boolean favorited, boolean browsed) {
        if (bought) {
            return WEIGHT_BOUGHT;
        }
        if (favorited) {
            return WEIGHT_FAVORITED;
        }
        return browsed ? WEIGHT_BROWSED : 0;
    }

    /**
     * 权重 → 推荐理由。
     *
     * <p>理由与权重是同一件事的两种表述，所以只能由权重推出来，不能各写各的 ——
     * 否则会出现「score 按成交算、reason 写着浏览过」这种自相矛盾的行，
     * 而 reason 存在的意义恰恰是让人能反查推荐是怎么来的。
     */
    public static String reasonOf(int weight) {
        return switch (weight) {
            case WEIGHT_BOUGHT -> UserRecommendation.REASON_BOUGHT;
            case WEIGHT_FAVORITED -> UserRecommendation.REASON_FAVORITED;
            case WEIGHT_BROWSED -> UserRecommendation.REASON_BROWSED;
            default -> UserRecommendation.REASON_HOT;
        };
    }

    /**
     * 归一化到 0..1000 的定点数。
     *
     * <p>最大值 &lt;= 0 时一律返回 0，而不是抛异常或返回满分：
     * 「这一类目里的商品全都没销量」是真实存在的情况（新上架的类目），
     * 那时销量这一项<b>不该贡献任何分数</b>，剩下的评分项照常说话。
     * 反过来给满分的话，一个没卖过任何东西的类目会凭空拿到 0.6 的基础分。
     */
    public static int normalize(long value, long maxValue) {
        if (maxValue <= 0L || value <= 0L) {
            return 0;
        }
        if (value >= maxValue) {
            return SCALE;
        }
        return (int) (value * SCALE / maxValue);
    }

    /**
     * 算一个候选商品的推荐分（0..1000 的整数）。
     *
     * @param sales        该商品的历史销量（件）
     * @param maxSales     候选池里的最大销量（同一批候选内比较，不是全站）
     * @param ratingTimesTen 评分均值 × 10（4.7 分 = 47），0 表示暂无评价
     * @param maxRating    候选池里的最大评分 × 10
     * @param categoryWeight 该商品所属类目对这个用户的权重（1..3）
     */
    public static int score(long sales, long maxSales, int ratingTimesTen, int maxRating, int categoryWeight) {
        int normalizedSales = normalize(sales, maxSales);
        int normalizedRating = normalize(ratingTimesTen, maxRating);
        int combined = (normalizedSales * SALES_PARTS + normalizedRating * RATING_PARTS) / TOTAL_PARTS;
        int weight = Math.max(1, Math.min(categoryWeight, MAX_WEIGHT));
        return combined * weight / MAX_WEIGHT;
    }
}
