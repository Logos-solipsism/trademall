package com.trademall.modules.favorite.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 商品浏览记录。
 *
 * <p>与 {@link UserFavorite} 最大的区别：<b>同一商品只保留一行</b>，再次浏览只更新
 * {@code browse_time}。否则翻十次详情页就会在「我的足迹」里留下十行一模一样的商品，
 * 这个列表就没人看了。
 *
 * <p>「更新而非插入」靠 {@code uk_user_product} 唯一索引 +
 * {@code INSERT ... ON DUPLICATE KEY UPDATE browse_time = VALUES(browse_time)} 实现，
 * 不是「先查有没有、没有就插、有就改」—— 后者在并发下有两个人同时查到「没有」的窗口，
 * 于是插入撞唯一索引报错、或者插入两行（没有唯一索引时）。见
 * {@code UserBrowseHistoryMapper#upsertBrowse}。
 *
 * <p>同样没有 deleted：足迹的价值是「最近看过什么」，删掉就是真的不该再出现。
 */
@Data
@TableName("user_browse_history")
public class UserBrowseHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long productId;

    private LocalDateTime browseTime;
}
