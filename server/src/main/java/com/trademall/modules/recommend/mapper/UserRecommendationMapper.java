package com.trademall.modules.recommend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.recommend.entity.UserRecommendation;
import com.trademall.modules.recommend.vo.ProductCategoryRef;
import com.trademall.modules.recommend.vo.ProductStat;
import com.trademall.modules.recommend.vo.RecommendProduct;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 推荐结果表 + 离线计算的取数语句。
 *
 * <p><b>这个 Mapper 同时被两条边界用到，所以放在同一个接口里要看清各方法的归属</b>：
 * <ul>
 *   <li><b>在线侧（{@code RecommendationService}）只用 {@link #selectTop} 与 {@link #selectProductBriefs}</b>，
 *       两者都是纯 select、不带任何聚合；</li>
 *   <li><b>离线侧（{@code RecommendationJob}）用其余全部</b>：信号取数、候选排序、覆盖写。</li>
 * </ul>
 * 之所以不拆成两个 Mapper：它们操作的是同一张表的同一批语句，拆开只会让「谁在请求路径上调了
 * 聚合查询」这件事更难看清；而「在线只查不算」真正的保障是服务层<b>不注入信号表 Mapper</b>，
 * 见 {@code RecommendationService} 的类注释。
 *
 * <p><b>为什么这些查询手写 SQL 而不是 Wrapper</b>：它们全是聚合
 * （{@code GROUP BY} / {@code SUM} / {@code JOIN} / 三表 {@code UNION}），
 * MyBatis-Plus 的 Wrapper 表达不了聚合列，硬拼字符串反而更难读。
 * 代价是<b>逻辑删除要自己写</b>：{@code deleted = 0} 不会像 Wrapper 那样自动追加。
 */
@Mapper
public interface UserRecommendationMapper extends BaseMapper<UserRecommendation> {

    // ================== 在线侧：只有这两条，全是 select ==================

    /**
     * 取某个用户（或热销榜 {@link UserRecommendation#HOT_USER_ID}）的前 N 条结果。
     *
     * <p>走 {@code idx_user_score (user_id, score DESC)}：等值前缀 + 索引序即结果序，
     * 因此 MySQL 读到 limit 就停，不会把该用户的全部候选读出来再 filesort。
     * 次级排序用 {@code product_id}：score 相同的行必须有稳定顺序，否则两次刷新顺序会变，
     * 用户会以为推荐在乱跳（也是「同一页出现重复/漏行」的经典来源）。
     *
     * <p>它是<b>在线接口唯一读推荐结果的入口</b>，所以这里没有任何 join、没有任何聚合 ——
     * 拼接商品信息由服务层用一次 {@code id IN (...)} 批量取，见 {@code #selectProductBriefs}。
     */
    @Select("SELECT id, user_id AS userId, product_id AS productId, score, reason, "
            + "generated_at AS generatedAt "
            + "FROM user_recommendation "
            + "WHERE user_id = #{userId} "
            + "ORDER BY score DESC, product_id ASC "
            + "LIMIT #{limit} OFFSET #{offset}")
    List<UserRecommendation> selectTop(@Param("userId") long userId,
                                       @Param("limit") int limit,
                                       @Param("offset") long offset);

    /**
     * 批量取商品（在线侧拼装用，<b>一次往返</b>）。
     *
     * <p>为什么不让上面的查询 join 商品表：推荐行最多 50 条，逐条 {@code selectById} 就是
     * 51 次往返，延迟随页大小线性放大；而一次 {@code IN (...)} 恒为 1 次，与页大小无关。
     * 这与 {@code FavoriteService#list} 的做法一致。
     *
     * <p>{@code deleted = 0} 手写：自定义 SQL 不会自动带上 {@code @TableLogic} 的条件。
     * 下架（{@code status != 1}）的商品<b>不过滤</b>，与服务层一起决定怎么展示 ——
     * 那是展示口径问题，不该藏在 SQL 的 WHERE 里。
     */
    @Select("<script>"
            + "SELECT id, title, origin_price AS originPrice, cover_color AS coverColor, "
            + "status, category_id AS categoryId, rating_avg AS ratingAvg "
            + "FROM product WHERE deleted = 0 AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
            + "</script>")
    List<RecommendProduct> selectProductBriefs(@Param("ids") Collection<Long> ids);

    // ================== 离线侧：信号取数 + 候选 + 覆盖写 ==================

    /**
     * 分页取一批「有信号」的用户 ID（{@code user_id > cursor} 的游标分页，每批 {@code limit} 个）。
     *
     * <p><b>为什么要分批，而不是一次捞进内存</b>：用户量是无上限的，而 JVM 堆是有上限的。
     * 一次性 {@code SELECT DISTINCT user_id} 在演示数据上没问题，在真实数据上就是一次 OOM ——
     * 而且它发生在定时任务里，没人盯着。按 user_id 游标翻页则把内存占用钉死在「一批 200 个 ID」，
     * 与总量无关。
     *
     * <p><b>为什么用 {@code > cursor} 而不是 {@code LIMIT offset, size}</b>：深分页时
     * {@code offset} 会让 MySQL 先数过前面所有的行再丢掉（越翻越慢），而游标分页每一页都直接
     * 落在索引上，代价恒定。副作用是「翻页过程中新写入的用户」不会被这一轮算到 ——
     * 那是可接受的：下一轮会扫到它，而推荐结果本来就不是实时的。
     *
     * <p>三张信号表 {@code UNION}（不是 {@code UNION ALL}）：同一用户在三处都有记录时只能出现一次，
     * 否则同一个用户会被算两遍，第二轮还会覆盖掉第一轮的结果。
     *
     * <p>成交侧的条件：{@code status IN ('PAID','SHIPPED','COMPLETED')} —— 只有付过款的订单才算成交，
     * {@code PENDING_PAY} 是「还没发生的购买」，把它当信号等于把购物车当历史。
     */
    @Select("SELECT DISTINCT user_id FROM ("
            + "  SELECT o.user_id AS user_id FROM trade_order o "
            + "    WHERE o.deleted = 0 AND o.status IN ('PAID','SHIPPED','COMPLETED') "
            + "  UNION "
            + "  SELECT f.user_id AS user_id FROM user_favorite f "
            + "  UNION "
            + "  SELECT b.user_id AS user_id FROM user_browse_history b "
            + ") s WHERE user_id > #{cursor} ORDER BY user_id ASC LIMIT #{limit}")
    List<Long> selectSignalUserIds(@Param("cursor") long cursor, @Param("limit") int limit);

    /**
     * 某用户买过的商品（已成交订单，**去重**）。
     *
     * <p>去重不是优化而是语义：同一个商品买过 3 次，「买过」这件事仍然只发生了一次，
     * 保留 3 行会让它在「用户偏好」的权重里被算 3 倍。
     */
    @Select("SELECT DISTINCT i.product_id FROM trade_order_item i "
            + "JOIN trade_order o ON o.order_no = i.order_no "
            + "WHERE o.user_id = #{userId} AND o.deleted = 0 "
            + "AND o.status IN ('PAID','SHIPPED','COMPLETED')")
    List<Long> selectBoughtProductIds(@Param("userId") long userId);

    /** 某用户收藏过的商品 ID（收藏表本身就是去重的，{@code uk_user_product} 保证） */
    @Select("SELECT product_id FROM user_favorite WHERE user_id = #{userId}")
    List<Long> selectFavoriteProductIds(@Param("userId") long userId);

    /** 某用户浏览过的商品 ID（足迹表 {@code uk_user_product} 保证一商品一行） */
    @Select("SELECT product_id FROM user_browse_history WHERE user_id = #{userId}")
    List<Long> selectBrowsedProductIds(@Param("userId") long userId);

    /**
     * 把一批商品 ID 翻译成 (商品, 类目)。
     *
     * <p>只取 <b>上架且未删除</b> 的商品（{@code status = 1 AND deleted = 0}）：
     * 类目偏好应该由「用户真的能看到、能买的东西」决定；一条指向已下架商品的足迹
     * 不该把他推进某个类目。
     *
     * <p>结果里<b>刻意不带 {@code category_id = 0}（未归类）</b> —— 未归类不是「一个类目」，
     * 它是「还没被运营放进类目」的显式状态。把它当成偏好会让所有未归类商品互相推荐，
     * 而它们的共同点仅仅是「没人管」。
     */
    @Select("<script>"
            + "SELECT id AS productId, category_id AS categoryId FROM product "
            + "WHERE deleted = 0 AND status = 1 AND category_id &lt;&gt; 0 AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
            + "</script>")
    List<ProductCategoryRef> selectCategoryRefs(@Param("ids") Collection<Long> ids);

    /**
     * 候选商品池：按类目取上架商品，带销量与评分（离线排序用）。
     *
     * <p>销量口径：{@code trade_order_item.quantity} 之和，只算
     * {@code status IN ('PAID','SHIPPED','COMPLETED')} 且 {@code deleted = 0} 的订单 ——
     * 「付过款的才算卖出去」。这与商家报表的「不算未支付订单」是同一条原则
     * （{@code MerchantReportMapper#topProducts}），但<b>不是</b>同一条 SQL：
     * 报表还要按时间窗口切，这里要的是全历史，所以两处的条件集合有意不同，
     * 相同的是「未支付订单一行都不算」这个口径。
     *
     * <p>为什么不在这个 SQL 里排除「用户买过的商品」：排除需要 {@code NOT IN (子查询)}，
     * 而那个子查询本身就要扫一遍订单明细。这里把候选池取回来、在内存里减掉已购集合，
     * 一次往返就能同时服务「排除已买」和「排除已推荐」两个条件 —— 候选池是「一个类目下的
     * 全部上架商品」，量级由类目决定，不由用户决定。
     *
     * <p>{@code id &lt;&gt; ... } 这类细节一个都不写：所有过滤（已买、未归类、已下架）
     * 都在 Java 侧用集合做，SQL 只负责取数与聚合，一处一个条件，改的时候不会漏。
     */
    @Select("<script>"
            + "SELECT p.id AS productId, p.category_id AS categoryId, p.rating_avg AS ratingAvg, "
            // CASE WHEN 不是多余的：订单侧的过滤写在 LEFT JOIN ... ON 里，不匹配的订单行
            // **不会消失**，只是 o.* 全为 NULL —— 裸 SUM(i.quantity) 会把待支付/已取消订单的
            // 件数一起算进来，于是「销量」变成了「下过单的件数」，与报表口径对不上
            + "COALESCE(SUM(CASE WHEN o.order_no IS NOT NULL THEN i.quantity ELSE 0 END), 0) AS sales "
            + "FROM product p "
            + "LEFT JOIN trade_order_item i ON i.product_id = p.id "
            + "LEFT JOIN trade_order o ON o.order_no = i.order_no "
            + "  AND o.deleted = 0 AND o.status IN ('PAID','SHIPPED','COMPLETED') "
            + "WHERE p.deleted = 0 AND p.status = 1 AND p.category_id IN "
            + "<foreach collection='categoryIds' item='cid' open='(' separator=',' close=')'>#{cid}</foreach> "
            + "GROUP BY p.id, p.category_id, p.rating_avg "
            + "</script>")
    List<ProductStat> selectCategoryCandidates(@Param("categoryIds") Collection<Long> categoryIds);

    /**
     * 全站热销榜的候选池（{@link UserRecommendation#HOT_USER_ID} 那一行用）。
     *
     * <p>与 {@link #selectCategoryCandidates} 的唯一差别是<b>没有类目过滤</b>，
     * 排序口径完全相同。它必须是一个纯 SQL 的 {@code ORDER BY ... LIMIT}，
     * 因为有销量商品的总量没有上限，全量取回内存再排序就是又一次把离线计算搬进内存。
     */
    @Select("SELECT p.id AS productId, p.category_id AS categoryId, p.rating_avg AS ratingAvg, "
            // 与 selectCategoryCandidates 同一口径：订单侧的过滤在 ON 里，必须用 CASE WHEN 兜住，
            // 否则待支付/已取消订单的件数会被算进「销量」，两个界面的热销榜当场对不上
            + "COALESCE(SUM(CASE WHEN o.order_no IS NOT NULL THEN i.quantity ELSE 0 END), 0) AS sales "
            + "FROM product p "
            + "LEFT JOIN trade_order_item i ON i.product_id = p.id "
            + "LEFT JOIN trade_order o ON o.order_no = i.order_no "
            + "  AND o.deleted = 0 AND o.status IN ('PAID','SHIPPED','COMPLETED') "
            + "WHERE p.deleted = 0 AND p.status = 1 "
            + "GROUP BY p.id, p.category_id, p.rating_avg "
            + "ORDER BY sales DESC, p.rating_avg DESC, p.id ASC "
            + "LIMIT #{limit}")
    List<ProductStat> selectHotCandidates(@Param("limit") int limit);

    /**
     * 删掉这个用户的<b>全部</b>结果（覆盖写的清空路径）。
     *
     * <p>只在「这一轮算出来是空」时调用：冷启动用户、信号全指向已下架商品、
     * 类目里一件候选都没有。这几种情况下旧结果同样不该留着 —— 否则推荐位会一直挂着
     * 一件他早就不感兴趣的东西。
     *
     * <p><b>它不参与常规覆盖写</b>：常规路径是「先 upsert，再 {@link #deleteStale 删掉掉榜的}」，
     * 见 {@link #insertBatch} 的注释。
     */
    @Delete("DELETE FROM user_recommendation WHERE user_id = #{userId}")
    int deleteByUserId(@Param("userId") long userId);

    /**
     * 覆盖写的收尾：删掉这个用户<b>本轮到不了</b>的旧行。
     *
     * <p><b>为什么不「先全删再插」</b>：那样删除与插入之间有一个「该用户没有任何推荐」的窗口。
     * 对个性化用户，这个窗口会被热销兜底遮住；但对热销榜（{@code user_id = 0}）它遮不住 ——
     * 兜底本身就是热销榜，热销榜空了，在线接口就只能返回一个空列表，也就是「用户什么也看不到」。
     * 先插入、再删掉掉榜的行，则任何时刻表里都有一份完整可读的结果。
     *
     * <p><b>为什么仍然必须删</b>：这一轮算出来的商品集合与上一轮通常不同（买过的东西变了、
     * 类目偏好变了）。只 upsert 不删，掉出榜单的旧行会一直留着，
     * 「同一用户 50 条」的上限被旧数据悄悄突破，而且越跑越多。
     *
     * <p>调用方保证 {@code keepIds} 非空：空集合表示「这一轮没有结果」，
     * 那条路径走 {@link #deleteByUserId}（{@code NOT IN ()} 不是合法 SQL）。
     */
    @Delete("<script>"
            + "DELETE FROM user_recommendation WHERE user_id = #{userId} AND product_id NOT IN "
            + "<foreach collection='keepIds' item='pid' open='(' separator=',' close=')'>#{pid}</foreach>"
            + "</script>")
    int deleteStale(@Param("userId") long userId, @Param("keepIds") Collection<Long> keepIds);

    /**
     * 批量 upsert（<b>一条 SQL 写一整批</b>，不是循环单插）。
     *
     * <p>每用户最多 50 条、每批 200 个用户：循环单插是一万次往返，批量则是每个用户一次。
     * 这是离线任务，慢一点本身无害，但一轮跑不完就会和下一轮的调度撞上。
     *
     * <p><b>{@code ON DUPLICATE KEY UPDATE} 而不是裸 INSERT</b>：上一轮就已经在榜上的商品
     * 这一轮还会再写一次，只更新分数与理由，不重新插入 —— 于是「先插入新结果、再删掉掉榜的旧行」
     * 这条顺序才成立（见 {@link #deleteStale}），任何时刻表里都有一份完整可读的结果，
     * 中间没有「这个用户什么推荐都没有」的窗口。
     *
     * <p>它<b>不会</b>把「掉榜」的那些行删掉 —— 那是 {@link #deleteStale} 的职责。
     * 两件事故意分开：一个是「更新到最新」，一个是「清掉过期的」，混在一条语句里
     * 就只能退化成「先全删再插」，也就把上面那个窗口重新打开了。
     */
    @Insert("<script>"
            + "INSERT INTO user_recommendation (user_id, product_id, score, reason, generated_at) VALUES "
            + "<foreach collection='rows' item='r' separator=','>"
            + "(#{r.userId}, #{r.productId}, #{r.score}, #{r.reason}, #{r.generatedAt})"
            + "</foreach>"
            + " ON DUPLICATE KEY UPDATE score = VALUES(score), reason = VALUES(reason), "
            + "generated_at = VALUES(generated_at)"
            + "</script>")
    int insertBatch(@Param("rows") List<UserRecommendation> rows);
}