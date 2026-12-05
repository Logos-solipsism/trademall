package com.trademall.modules.recommend.service;

import com.trademall.modules.recommend.entity.UserRecommendation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 打分公式的可执行版本。
 *
 * <p>为什么这几条要单独钉住：推荐分数算错了不会抛异常，只会让推荐位慢慢变得莫名其妙，
 * 而「莫名其妙」没有任何人能从现象反推到公式。所以公式的每一段（归一化、加权、理由映射）
 * 都必须有一个能一眼验算的用例 —— 与 {@code CouponAllocatorTest} 是同一个理由。
 */
class RecommendationScorerTest {

    @Test
    @DisplayName("归一化：最大值拿满分 1000，0 拿 0，其余按比例取整")
    void normalizeScalesToThousand() {
        assertEquals(1000, RecommendationScorer.normalize(500, 500), "最大销量必须是满分");
        assertEquals(500, RecommendationScorer.normalize(250, 500));
        assertEquals(0, RecommendationScorer.normalize(0, 500));
        // 1/3 → 333（整数除法向下取整，不四舍五入：四舍五入会让两条不同的原始数据落到同一个分，
        // 而向下取整至少保持「原始值大的分数不会更小」这个单调性）
        assertEquals(333, RecommendationScorer.normalize(1, 3));
    }

    @Test
    @DisplayName("归一化：最大值为 0（这一类目全都没销量）时一律 0，不能凭空给满分")
    void normalizeWithZeroMaxYieldsZero() {
        // 给满分会让一个从没卖过东西的类目白拿 0.6 的基础分，等于逼所有人看新上架商品
        assertEquals(0, RecommendationScorer.normalize(0, 0));
        assertEquals(0, RecommendationScorer.normalize(10, 0));
        assertEquals(0, RecommendationScorer.normalize(-5, 100), "负值（脏数据）也只能是 0");
    }

    @Test
    @DisplayName("权重：买过 > 收藏过 > 浏览过，取最强的那一件证据")
    void weightReflectsStrongestSignal() {
        assertEquals(RecommendationScorer.WEIGHT_BOUGHT,
                RecommendationScorer.weightOf(true, true, true), "三样都做过时以买过为准");
        assertEquals(RecommendationScorer.WEIGHT_FAVORITED,
                RecommendationScorer.weightOf(false, true, true));
        assertEquals(RecommendationScorer.WEIGHT_BROWSED,
                RecommendationScorer.weightOf(false, false, true));
        assertEquals(0, RecommendationScorer.weightOf(false, false, false), "没证据的类目不是候选来源");
    }

    @Test
    @DisplayName("理由与权重是同一件事：weight 决定 reason，不会出现「按成交打分、写着浏览过」")
    void reasonFollowsWeight() {
        assertEquals(UserRecommendation.REASON_BOUGHT, RecommendationScorer.reasonOf(RecommendationScorer.WEIGHT_BOUGHT));
        assertEquals(UserRecommendation.REASON_FAVORITED, RecommendationScorer.reasonOf(RecommendationScorer.WEIGHT_FAVORITED));
        assertEquals(UserRecommendation.REASON_BROWSED, RecommendationScorer.reasonOf(RecommendationScorer.WEIGHT_BROWSED));
        assertEquals(UserRecommendation.REASON_HOT, RecommendationScorer.reasonOf(0));
    }

    @Test
    @DisplayName("综合分：卖得最好 + 评分最高 = 1000；权重不满时按比例缩小")
    void scoreCombinesSalesAndRating() {
        // 销量拉满(1000)×0.6 + 评分拉满(1000)×0.4 = 1000
        assertEquals(1000, RecommendationScorer.score(100, 100, 50, 50, RecommendationScorer.WEIGHT_BOUGHT));
        // 同样的一件商品，证据只有「浏览过」时分数降到 1/3
        assertEquals(333, RecommendationScorer.score(100, 100, 50, 50, RecommendationScorer.WEIGHT_BROWSED));
        assertEquals(666, RecommendationScorer.score(100, 100, 50, 50, RecommendationScorer.WEIGHT_FAVORITED));
    }

    @Test
    @DisplayName("综合分：销量占比 0.6、评分占比 0.4（不是各占一半）")
    void salesOutweighsRating() {
        // 只有销量、没有评分：1000×6/10 = 600
        assertEquals(200, RecommendationScorer.score(100, 100, 0, 50, RecommendationScorer.WEIGHT_BROWSED),
                "销量拉满、评分为 0 → 综合 600，再乘 1/3 权重 = 200");
        // 只有评分、没有销量：1000×4/10 = 400，再乘 1/3 = 133
        assertEquals(133, RecommendationScorer.score(0, 100, 50, 50, RecommendationScorer.WEIGHT_BROWSED));
    }

    @Test
    @DisplayName("全程整数：分数永远在 0..1000 之间，不会因为权重越界而溢出")
    void scoreStaysWithinRange() {
        for (int weight : new int[]{0, 1, 2, 3, 99}) {
            int score = RecommendationScorer.score(10, 10, 50, 50, weight);
            assertTrue(score >= 0 && score <= RecommendationScorer.SCALE,
                    "weight=" + weight + " 时分数越界：" + score);
        }
    }

    @Test
    @DisplayName("排序正确：归一化之后，销量高的排在前面；销量相同则评分高的在前")
    void orderingByNormalizedScore() {
        // 同一批候选：销量 [100, 50, 50]，评分 [40, 40, 48]
        int a = RecommendationScorer.score(100, 100, 40, 48, 3);
        int b = RecommendationScorer.score(50, 100, 40, 48, 3);
        int c = RecommendationScorer.score(50, 100, 48, 48, 3);
        assertTrue(a > b, "销量高的必须排在前面：" + a + " vs " + b);
        assertTrue(c > b, "销量相同时评分高的排在前面：" + c + " vs " + b);
        // 反过来验证归一化真的在起作用：若直接用原始销量 100 vs 50 而不归一化，跨类目就不可比
        assertTrue(a <= RecommendationScorer.SCALE);
    }
}
