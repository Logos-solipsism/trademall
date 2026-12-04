package com.trademall.modules.favorite.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.favorite.entity.UserFavorite;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 收藏。
 *
 * <p><b>收藏数（{@code product.favorite_count}）的并发正确性全靠这里的两条语句</b>，
 * 改之前请读完这几段：
 *
 * <p><b>为什么不用 {@code count(*)} 现算</b>：商品列表每页 50 条就要 50 次 count，
 * 或者一次 {@code GROUP BY} 扫全表；而收藏数是纯展示字段，允许有一瞬间的滞后，
 * 却绝不能因为一次全表聚合把列表页拖慢。
 *
 * <p><b>为什么不用「读出旧值 → 加一 → 写回」</b>：那是典型的丢更新（与
 * {@code ProductMapper#applyRatingDelta} 同一个理由）。10 个并发收藏都读到 0，
 * 各自算出 1，最后写回的还是 1，另外 9 次收藏在计数里凭空消失。
 *
 * <p>这里走的是 {@code favorite_count = favorite_count + 1}：让数据库对那一行做原子自增，
 * 应用层不碰旧值，就没有「算错」的机会。
 *
 * <p><b>但只靠原子自增还不够 —— 关键在于「什么时候执行它」。</b>
 * 重复收藏（唯一索引挡下的那一次）绝不能加计数，所以加一必须<b>由插入的成败驱动</b>：
 * 只有 {@link #insertIgnore} 真的插进去了一行，才加一。判断依据是那条语句的影响行数，
 * 而不是「插入前查了一下有没有收藏过」—— 后者在并发下 10 个请求都会读到「没收藏过」，
 * 于是 10 个都去加一，计数变成 10 而表里只有 1 行。
 */
@Mapper
public interface UserFavoriteMapper extends BaseMapper<UserFavorite> {

    /**
     * 幂等收藏：已存在就什么都不做。
     *
     * <p>{@code INSERT IGNORE} 让 {@code uk_user_product} 的冲突<b>不抛异常</b>，
     * 而是安静地影响 0 行 —— 这正是我们要的语义：重复收藏是正常操作（用户刷新、双击、
     * 两个标签页），不是错误。用「插入并捕获 DuplicateKeyException」也能做到，但那样
     * 每次重复收藏都会在 MySQL 错误日志里留一条 warn，且异常路径比返回 0 行慢得多。
     *
     * <p>被否决的 {@code ON DUPLICATE KEY UPDATE create_time = create_time}：它返回的影响行数
     * 在「插入」与「命中冲突」两种情况下都是 1（无实际修改时 MySQL 返回 0，但这个差别
     * 依赖客户端配置 {@code useAffectedRows}，默认连接串下并不可靠）。用一个<b>看起来像成功</b>
     * 的返回值去驱动计数，是这段代码最容易埋下的坑。IGNORE 的 1/0 语义没有歧义。
     *
     * @return 1 = 确实新增了一行（调用方据此 +1 计数）；0 = 早就收藏过，什么都没发生
     */
    @Insert("INSERT IGNORE INTO user_favorite (user_id, product_id, create_time) "
            + "VALUES (#{userId}, #{productId}, NOW())")
    int insertIgnore(@Param("userId") Long userId, @Param("productId") Long productId);

    /**
     * 取消收藏：<b>物理删除</b>，返回影响行数。
     *
     * @return 1 = 确实删掉了一行（调用方据此 -1 计数）；0 = 本来就没收藏，什么都不做
     */
    @Delete("DELETE FROM user_favorite WHERE user_id = #{userId} AND product_id = #{productId}")
    int deleteByUserAndProduct(@Param("userId") Long userId, @Param("productId") Long productId);
}
