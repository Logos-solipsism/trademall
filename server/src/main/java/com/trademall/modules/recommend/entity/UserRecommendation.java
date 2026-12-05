package com.trademall.modules.recommend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 商品推荐结果（<b>离线算好、在线只查</b>）。
 *
 * <p><b>这张表存在的唯一理由：推荐不能现算。</b>如果 {@code GET /api/recommend} 在请求里去查
 * 浏览记录 → 找相似商品 → 排序，那就是把离线计算塞进请求路径 —— 热门用户的每一次下拉刷新
 * 都要跑一遍全量聚合，人一多就扛不住。参考 Gorse 的分层（master 离线训练 / worker 为用户离线算 /
 * server 只做在线读），这里把边界切在表上：「算什么」只发生在 {@code RecommendationJob} 里，
 * 「读什么」只发生在 {@code RecommendationService} 里，两边除了这张表没有任何交集。
 * 在线侧连信号表（订单 / 收藏 / 足迹）的 Mapper 都不注入，所以「在线偷偷现算」在编译期就不可能发生，
 * 不需要靠 code review 去保证。
 *
 * <p><b>为什么没有 deleted / 逻辑删除</b>：推荐结果是<b>可重算的派生数据</b>，不是账本。
 * 每一轮由 Job 整体覆盖（批量 upsert 新结果 + 删掉掉榜的旧行），留一行 {@code deleted=1} 只会让
 * {@code uk_user_product} 在下一轮写入时撞车，然后逼出一段「先查已删除行再复活它」的代码。
 * 物理删除让「有行 = 这一轮推荐它」这条映射永远成立。
 */
@Data
@NoArgsConstructor
@TableName("user_recommendation")
public class UserRecommendation {

    /**
     * 全站热销榜的承载行：{@code user_id = 0} 不对应任何真人（真人 id 从 1 开始）。
     *
     * <p>为什么把热销榜塞进同一张表，而不是单独建一张 {@code hot_product}：
     * 冷启动 / 兜底必须读到一个<b>离线就算好</b>的热销榜，否则在线接口为了兜底又得现算一遍
     * （{@code SUM(quantity) ... ORDER BY ... LIMIT 50}），这张表「在线只读」的边界当场就破了。
     * 而两张表的查询形状完全一样（按 user_id 等值 + score 倒序 + limit），分开只会变成
     * 两套读法、两套排序、两处 DDL，换来零收益。
     */
    public static final long HOT_USER_ID = 0L;

    /**
     * 推荐理由（枚举值，<b>不做自然语言生成</b>）：它回答的是「凭什么推荐这件」，
     * 三个 {@code *_same_category} 都表示「你偏好这个类目」，区别只在证据强度 ——
     * 买过 &gt; 收藏过 &gt; 只是看过。留这一列是为了推荐可追溯：
     * 没有它，一条推错的结果只能靠人肉复现算法才知道为什么。
     */
    public static final String REASON_BOUGHT = "bought_same_category";
    public static final String REASON_FAVORITED = "favorited_same_category";
    public static final String REASON_BROWSED = "browsed_same_category";
    /** 兜底榜：与这个用户无关，是「大家都在买」的那批商品 */
    public static final String REASON_HOT = "hot";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long productId;

    /** 推荐分 × 1000 的整数（1000 = 满分）：整数存，全程不出现浮点 */
    private Integer score;

    private String reason;

    private LocalDateTime generatedAt;

    /**
     * 造一条待写入的结果。
     *
     * <p>{@code id} 不在这里传：它是自增主键，覆盖写时由数据库分配；
     * 把 id 也放进参数只会让调用方纠结「这里该填 null 还是 0」。
     */
    public static UserRecommendation of(long userId, long productId, int score, String reason,
                                        LocalDateTime generatedAt) {
        UserRecommendation row = new UserRecommendation();
        row.setUserId(userId);
        row.setProductId(productId);
        row.setScore(score);
        row.setReason(reason);
        row.setGeneratedAt(generatedAt);
        return row;
    }
}
