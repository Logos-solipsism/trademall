package com.trademall.modules.review.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 商品评价：一条 = 一个订单行被评价了一次。
 *
 * <p>没有 {@code deleted} / {@code version}：评价是<b>公开内容 + 证据</b>，本批不提供删除与编辑。
 * 删一条评价意味着 {product.rating_avg, review_count} 要反向重算，而「重算」与「增量」两套口径
 * 同时存在时，聚合数字就再也没法被证明是对的 —— 与其留一个只能减不能加的半套逻辑，
 * 不如先把「只能新增、不可变」这条边界划清楚。
 *
 * <p>{@code order_item_id} 上有唯一索引（uk_order_item），这是「同一订单行只能评一次」的
 * 唯一真正可靠的保障：应用层的前置查询只负责给用户一句人话（而不是一串 SQL 异常），
 * 并发下两个请求都会读到「还没评过」，只有数据库能把第二个拦下来。
 */
@Data
@TableName("product_review")
public class ProductReview {

    public static final int MIN_RATING = 1;
    public static final int MAX_RATING = 5;

    public static final int CONTENT_MAX_LENGTH = 500;
    public static final int IMAGES_MAX_LENGTH = 1000;

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属订单号快照：风控/售后要按订单看评价，缺了它就得 join 明细表才知道这条评价属于哪一单 */
    private String orderNo;

    /** trade_order_item.id：唯一索引落在这里 */
    private Long orderItemId;

    /** 被评商品：评分聚合与详情页评价列表都按它走 */
    private Long productId;

    /** 评价人：插入时从订单抄下来，之后不再回查订单 —— 归属在写下的那一刻就该被钉死 */
    private Long userId;

    /** 1~5 分（整数）：不存 4.5 这种半个星，星级选择器的语义本来就只有五档 */
    private Integer rating;

    private String content;

    /** 图片地址串（逗号分隔）：本批只存字符串，不接文件服务 */
    private String images;

    /** 1 匿名 / 0 实名：匿名只影响展示，归属与去重照常按 user_id */
    private Integer anonymous;

    private LocalDateTime createTime;
}
