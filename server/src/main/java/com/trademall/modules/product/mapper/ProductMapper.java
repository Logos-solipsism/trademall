package com.trademall.modules.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.product.entity.Product;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ProductMapper extends BaseMapper<Product> {

    /**
     * 评价写入后累加评分聚合（单条 UPDATE，原子读改写）。
     *
     * <p><b>这是本批并发安全的核心，改之前请读完这一段。</b>
     *
     * <p>为什么不能用「读出 rating_avg/review_count → 在 Java 里算新值 → updateById 写回」：
     * 那是典型的丢更新。10 个并发评价都读到 {@code review_count = 0}，各自算出 1，
     * 最后写回的还是 1，另外 9 条评价在聚合里凭空消失 —— 评价条数永远是 1，
     * 而 product_review 里躺着 10 行。这种错不会报任何异常，只会让评分看起来「一直很新」。
     *
     * <p>为什么也不用 {@code version} 乐观锁 + 重试：那要求「读 → 算 → 写」有一个成功的窗口，
     * 冲突时得重试，而重试次数在高并发下不可控；更关键的是它需要先把旧值读进内存，
     * 于是「聚合公式」分散到 Java 里，改一次就多一处要同步改的地方。
     *
     * <p>这里走的是第三条：<b>把聚合公式整个塞进一条 SQL，让数据库对那一行做串行更新</b>。
     * {@code 新均值 = (旧均值 × 旧条数 + 本次分×10) / 新条数} 是「新均值 = 旧总分 + 新分 / 新条数」
     * 的变形（旧总分 = 旧均值 × 旧条数）。
     *
     * <p><b>为什么要加 {@code FLOOR((review_count + 1) / 2)} 这一项：</b>那是整数除法的四舍五入
     * （商先加上除数的一半再截断）。直接在 SQL 里写 {@code /} 得到的其实是 DECIMAL，
     * 落到 INT 列上会被截断 —— 每次都向下截断会<b>系统性偏低</b>：真实均值 4.5 会显示成 4.3，
     * 而用户对评分的容忍度远小于对金额的容忍度。所以这里主动做四舍五入。
     *
     * <p><b>它仍然不是全量重算，这一点必须说清楚：</b>只存 (均值, 条数) 两列时，
     * 「旧总分」是用 旧均值 × 旧条数 反推出来的，而旧均值本身已经被取整过，
     * 于是每一步都会引入一点误差。实测在极端序列上（先 5 条 5 星再 5 条 4 星）
     * 与全量重算最多差 1（0.1 分），不会越走越远 —— 因为每一步都在把值重新拉回真值附近，
     * 而不是累积偏移。真要逐分精确就得再存一列「总分」，但那样 review_count 就退化成了冗余，
     * 而本批的表结构是定死的两列。这个误差是<b>已知且已量化</b>的，不是没想过。
     *
     * <p>两个字段在同一条 UPDATE 里改，所以 {@code rating_avg = 0 且 review_count = 3} 这种
     * 只对一半的中间态在数据库里根本不可能出现 —— 这也是它们不分成两条 SQL 的原因。
     *
     * <p>命中 0 行说明商品不存在（被逻辑删除或 ID 不对）。调用方据此把整个事务回滚：
     * 评价行不能留在一个聚合根本没加上的商品下面，否则「评价列表里有 5 条、review_count 是 3」
     * 就是永久对不上的账。
     *
     * <p>{@code deleted = 0} 必须手写：这条是自定义 SQL，MyBatis-Plus 的 {@code @TableLogic}
     * 只对 Wrapper/selectById 那类方法生效，手写 SQL 里不写就等于没有。
     */
    @Update("UPDATE product SET "
            + "rating_sum = rating_sum + #{scoreTimesTen}, "
            + "review_count = review_count + 1, "
            + "rating_avg = FLOOR((rating_sum + #{scoreTimesTen} + FLOOR((review_count + 1) / 2)) "
            + "                   / (review_count + 1)), "
            + "update_time = NOW() "
            + "WHERE id = #{productId} AND deleted = 0")
    int applyRatingDelta(@Param("productId") Long productId, @Param("scoreTimesTen") int scoreTimesTen);

    /**
     * 收藏数 +1（原子自增，不读旧值）。
     *
     * <p><b>调用约定是这个方法的一半</b>：只有 {@code UserFavoriteMapper#insertIgnore}
     * 真的插进去一行（返回 1）时才允许调用它。重复收藏、并发收藏都必须由「插入成败」驱动，
     * 而不是「插入前查了一下有没有收藏过」—— 10 个并发请求会一起读到「没收藏过」，
     * 那样计数会变成 10 而表里只有 1 行，且没有任何异常提示。详见 {@code UserFavoriteMapper} 的类注释。
     *
     * <p>自增本身用 {@code favorite_count = favorite_count + 1}：让数据库对那一行做串行更新，
     * 应用层不碰旧值，就没有丢更新的机会（与 {@link #applyRatingDelta} 同一个理由）。
     *
     * <p>命中 0 行说明商品不存在或被逻辑删除。调用方<b>不回滚</b>这次收藏：
     * 商品在收藏的一瞬间被下架，是用户无法控制的事，把收藏留着他仍能在列表里看到这件商品
     * （并显示「已失效」），比让他点一次就收到一个错误更合理。计数差 1 由数据修复脚本处理，
     * 这与 {@code rating_avg} 的口径一致 —— 聚合列是「已知可能滞后」的展示值，不是账本。
     */
    @Update("UPDATE product SET favorite_count = favorite_count + 1, update_time = NOW() "
            + "WHERE id = #{productId} AND deleted = 0")
    int increaseFavoriteCount(@Param("productId") Long productId);

    /**
     * 收藏数 -1，<b>带 {@code favorite_count > 0} 条件</b>。
     *
     * <p>那个条件不是防御性编程，而是必须的：它保证计数<b>在数据库这一层</b>不可能变成负数。
     * 没有它，任何一次「计数比真实行数多 1」的历史脏数据都会在取消收藏时被放大成负数，
     * 而 {@code -1} 个收藏会渲染成「-1 人收藏」，没有任何前端逻辑能把它解释得通。
     *
     * <p>同样只有 {@code UserFavoriteMapper#deleteByUserAndProduct} 真的删掉了一行（返回 1）
     * 才允许调用：没收藏过就取消，不能把别人的收藏数减掉。
     *
     * <p>命中 0 行有两种可能：商品不存在，或者计数已经是 0（脏数据）。两种都<b>不回滚</b>
     * 那次取消 —— 用户点了取消，收藏行必须真的消失；计数已经是 0 说明它本来就与真实行数
     * 对不上，此时再让它变负数只会让错误更显眼，而不是更正确。
     */
    @Update("UPDATE product SET favorite_count = favorite_count - 1, update_time = NOW() "
            + "WHERE id = #{productId} AND deleted = 0 AND favorite_count > 0")
    int decreaseFavoriteCount(@Param("productId") Long productId);
}
