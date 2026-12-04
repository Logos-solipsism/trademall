package com.trademall.modules.favorite.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 商品收藏。
 *
 * <p><b>没有 deleted 字段</b>：取消收藏就是<b>物理删除</b>。收藏不是一个需要留痕的账本 ——
 * 「他曾经收藏过又取消了」这件事对业务没有价值，而留着逻辑删除行会让
 * {@code uk_user_product} 变成一个陷阱：用户取消后重新收藏时，插入会撞上那条
 * deleted=1 的行，于是「重新收藏」失败，或者要写一段「先查已删除行再复活它」的代码。
 * 物理删除让「收藏 = 有行、没收藏 = 没行」这条映射永远成立。
 */
@Data
@TableName("user_favorite")
public class UserFavorite {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private Long productId;

    private LocalDateTime createTime;
}
