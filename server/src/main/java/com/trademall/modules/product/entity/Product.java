package com.trademall.modules.product.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 商品。金额统一用「分」存整数，避免浮点误差。 */
@Data
@TableName("product")
public class Product {

    /** 未归类：不是历史遗留值，而是「这个商品还没被运营放进任何类目」的显式状态 */
    public static final long NO_CATEGORY = 0L;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long merchantId;

    private String title;

    private String description;

    /** 原价（分） */
    private Integer originPrice;

    private String coverColor;

    private Integer status;

    /**
     * 所属类目 ID；{@link #NO_CATEGORY}（= 0）表示未归类。
     *
     * <p>用 0 而不是 null 表示「没分类」：这一列要参与 {@code IN (...)} 的类目筛选，
     * 而 SQL 里 {@code category_id IN (...)} 对 NULL 永远不成立 —— 用 null 的话，
     * 「筛未归类商品」与「筛某个类目」会变成两套写法，多一个分支就多一处会写错的地方。
     */
    private Long categoryId;

    /**
     * 评分均值 × 10（4.7 分存 47），0 表示暂无评价。
     *
     * <p>为什么是「分×10 的整数」而不是 DECIMAL/DOUBLE：金额与评分在本项目里都不允许出现浮点
     * （见 AGENTS.md 第 4 条）。×10 的精度对 1~5 分的展示足够了 —— 再细的分辨率只是把
     * 「4.73 还是 4.74」这种没人看得出的差别换成一次浮点误差的机会。
     *
     * <p>它是<b>冗余聚合</b>：唯一事实来源是 product_review，这一列只为「列表页不必聚合」而存在，
     * 由 {@code ProductReviewMapper#applyRatingDelta} 增量维护（见那里的注释）。
     */
    private Integer ratingAvg;

    /** 评价条数：与 {@link #ratingAvg} 在同一条 UPDATE 里自增，两者永远同进同退，不存在只对一半的中间态 */
    private Integer reviewCount;

    /**
     * 评分总和（分 × 10 的累加）：{@code ratingAvg} 的唯一计算依据。
     *
     * <p><b>为什么不只用 (均值, 条数) 两列</b>：那样每一步都要用「旧均值 × 旧条数」反推旧总分，
     * 而旧均值已被取整，误差会随顺序漂移——同一批评价按不同顺序提交，最终评分能差 0.8 分。
     * 存下总分后，均值恒等于 {@code FLOOR((sum*10 + 条数/2) / 条数)}，与提交顺序无关。
     */
    private Integer ratingSum;

    /**
     * 收藏数：<b>冗余聚合</b>，唯一事实来源是 {@code user_favorite} 的行数。
     *
     * <p>为什么存一列而不是每次 {@code count(*)}：商品列表一页 50 条，现算就是 50 次聚合
     * （或一次扫全表加 GROUP BY），而收藏数是纯展示字段，值一瞬间的滞后没人看得出来，
     * 列表页被拖慢却是所有人都能感觉到的。
     *
     * <p>为什么它只能<b>增量</b>维护（{@code ProductMapper#increaseFavoriteCount} /
     * {@code #decreaseFavoriteCount}），不能先查后改：后者在并发收藏下会丢更新。
     * 具体的并发约定写在那两个方法的注释里 —— 这里只强调一点：<b>加一与减一都必须由
     * {@code user_favorite} 行的实际增删驱动</b>，不能由「查一下有没有」驱动。
     */
    private Integer favoriteCount;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
