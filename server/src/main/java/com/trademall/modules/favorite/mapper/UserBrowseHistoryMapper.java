package com.trademall.modules.favorite.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.favorite.entity.UserBrowseHistory;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 浏览记录。
 *
 * <p><b>「同一商品只保留一行、再次浏览是更新」的实现方式：</b>
 * {@code INSERT ... ON DUPLICATE KEY UPDATE browse_time = VALUES(browse_time)}，
 * 由 {@code uk_user_product} 唯一索引判定「同一商品」。
 *
 * <p><b>为什么不是「先查后改」：</b>那是两段式，两次操作之间是开放的窗口。
 * 同一个用户开着两个标签页看同一件商品，两个请求都查到「没有记录」，
 * 于是两个都去 INSERT：有唯一索引则第二个抛 {@code DuplicateKeyException}（一次正常的浏览
 * 变成 500），没有唯一索引则留下两行（「我的足迹」里同一件商品出现两次）。
 * 而「先查后改」即便加了唯一索引也仍然要额外处理那条异常，代码只会更长。
 *
 * <p><b>为什么不是 {@code INSERT IGNORE}（收藏用的那个）：</b>IGNORE 在冲突时什么都不做，
 * 于是一次<b>真实发生的浏览</b>不会更新 {@code browse_time} —— 足迹列表里这件商品的排位
 * 就永远停在第一次访问的时间上。收藏的语义是「存在即等价」（收藏时间不该被刷新），
 * 浏览的语义是「最近一次」（时间必须被刷新），两者不能共用一条语句。
 *
 * <p>这条语句是单次往返、原子完成的：不存在「查到没有 → 插入」的窗口，也不需要事务。
 */
@Mapper
public interface UserBrowseHistoryMapper extends BaseMapper<UserBrowseHistory> {

    /**
     * 记录一次浏览：没有就插入，有就只更新 browse_time。
     *
     * @return 1 = 新插了一行；2 = 命中了已有的行并更新了时间（MySQL 的约定，
     *         由调用方决定要不要区分 —— 本项目的详情页不区分，它只是「记一笔」）
     */
    @Insert("INSERT INTO user_browse_history (user_id, product_id, browse_time) "
            + "VALUES (#{userId}, #{productId}, NOW()) "
            + "ON DUPLICATE KEY UPDATE browse_time = VALUES(browse_time)")
    int upsertBrowse(@Param("userId") Long userId, @Param("productId") Long productId);
}
