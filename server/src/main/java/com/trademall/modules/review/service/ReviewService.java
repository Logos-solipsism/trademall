package com.trademall.modules.review.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.review.entity.ProductReview;
import com.trademall.modules.review.mapper.ProductReviewMapper;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商品评价：提交 + 分页查询。
 *
 * <p><b>资格校验是这一层的全部价值</b>，三条规则一条都不能省：
 * <ol>
 *   <li><b>订单必须已完成</b>（{@code trade_order.status = COMPLETED}）：没收到货就评价，
 *       等于让「还没发货的商品」先攒评分，评分一旦写进聚合就再也回不去了（本批不支持删除评价）；</li>
 *   <li><b>订单必须属于当前用户</b>：只按 order_item_id 找行再插评价，任何人都能评别人的单 ——
 *       而 user_id 只能来自 {@code UserContext}（票据/JWT），永远不是请求参数（见 AGENTS.md 第 7 条）；</li>
 *   <li><b>同一订单行只能评一次</b>：应用层先查一次只为了给一句人话，
 *       真正的保障是 {@code uk_order_item} 唯一索引 —— 并发下两个请求都会读到「没评过」，
 *       只有一个能插进来，另一个拿到 {@link DuplicateKeyException} 并翻译成同一句提示。</li>
 * </ol>
 *
 * <p><b>评分聚合的并发安全</b>不在这个类里，在 {@code ProductMapper#applyRatingDelta}：
 * 一条 UPDATE 同时改 rating_avg 与 review_count，用数据库行锁把「读旧值 → 算新均值 → 写回」
 * 串行化，因此 10 个并发评价不会互相覆盖。这里只负责在本方法的事务里先插评价、再调它，
 * 并且<b>一旦它命中 0 行就让整个事务回滚</b> —— 评价行与聚合必须同进同退。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewService {

    /** 评价列表一页最多多少条：不做无上限查询，与「我的订单」的上限口径一致 */
    private static final int MAX_PAGE_SIZE = 50;

    private final ProductReviewMapper reviewMapper;
    private final ProductMapper productMapper;
    private final TradeOrderMapper orderMapper;
    private final TradeOrderItemMapper itemMapper;

    /**
     * 提交评价。
     *
     * <p>整个方法一个事务：插评价 + 累加聚合。聚合命中 0 行（商品被逻辑删除 / ID 对不上）时
     * 抛错回滚，绝不允许「评价落了库但没进聚合」—— 那种数据只能靠人工重算才发现。
     *
     * <p>{@code rating} 必须在 1~5 之间：0 分在星级语义里没有含义（不是「没打分」，没打分的不该提交），
     * 6 分及以上会让 (rating_avg * review_count) 的整数除法把均值推出 1~5 的区间，
     * 那时前端画出来的星星数量就是个没人定义过的值。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> submit(Long orderItemId, Integer rating, String content,
                                      String images, Boolean anonymous) {
        Long userId = requireUserId();
        if (orderItemId == null) {
            throw new BizException("请指定要评价的订单行");
        }
        if (rating == null || rating < ProductReview.MIN_RATING || rating > ProductReview.MAX_RATING) {
            throw new BizException("评分必须是 " + ProductReview.MIN_RATING + "~" + ProductReview.MAX_RATING + " 分");
        }
        String text = normalize(content, ProductReview.CONTENT_MAX_LENGTH, "评价内容");
        String imageText = normalize(images, ProductReview.IMAGES_MAX_LENGTH, "评价图片");

        // 1) 订单行必须存在
        TradeOrderItem item = itemMapper.selectById(orderItemId);
        if (item == null) {
            throw new BizException(404, "订单行不存在");
        }
        // 2) 订单必须属于当前用户 —— 拿别人的 order_item_id 来评，是这一层最容易被漏掉的越权
        TradeOrder order = item.getOrderNo() == null ? null : orderMapper.selectOne(
                Wrappers.<TradeOrder>lambdaQuery().eq(TradeOrder::getOrderNo, item.getOrderNo()));
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }
        if (!userId.equals(order.getUserId())) {
            throw new BizException(403, "无权评价该订单");
        }
        // 3) 只有已完成的订单行能评价
        if (!TradeOrder.STATUS_COMPLETED.equals(order.getStatus())) {
            throw new BizException("只有已完成的订单才能评价，当前状态：" + order.getStatus());
        }
        // 4) 先给人话：绝大多数「评不了」是重复评价，让他知道是哪种失败，而不是一条 SQL 异常。
        //    这一步挡不住并发（见类注释），真正的闸门是下面的唯一索引。
        if (reviewMapper.exists(Wrappers.<ProductReview>lambdaQuery()
                .eq(ProductReview::getOrderItemId, orderItemId))) {
            throw new BizException("该订单行已经评价过了");
        }

        ProductReview review = new ProductReview();
        review.setOrderNo(order.getOrderNo());
        review.setOrderItemId(orderItemId);
        review.setProductId(item.getProductId());
        review.setUserId(userId);
        review.setRating(rating);
        review.setContent(text);
        review.setImages(imageText);
        review.setAnonymous(Boolean.TRUE.equals(anonymous) ? 1 : 0);
        review.setCreateTime(LocalDateTime.now());
        try {
            reviewMapper.insert(review);
        } catch (DuplicateKeyException e) {
            // 并发下两个请求都过了第 4 步：唯一索引拦下第二个，这里翻译成同一句人话（与 CouponService 同一写法）
            log.warn("并发评价冲突，唯一索引拦下 orderItemId={}, userId={}", orderItemId, userId);
            throw new BizException("该订单行已经评价过了");
        }

        // 5) 聚合：一条条件 UPDATE，两个字段同时改，靠影响行数判断商品是否还在
        int updated = productMapper.applyRatingDelta(item.getProductId(), rating * 10);
        if (updated == 0) {
            throw new BizException("商品不存在，无法记录评分");
        }

        log.info("评价成功 orderItemId={} productId={} rating={} userId={}",
                orderItemId, item.getProductId(), rating, userId);
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", review.getId());
        vo.put("productId", item.getProductId());
        vo.put("rating", rating);
        return vo;
    }

    /**
     * 某商品的评价列表（分页，时间倒序）。
     *
     * <p>新建在前：评价的价值全在「最近发生了什么」，而 {@code idx_product (product_id, create_time)}
     * 的索引顺序就是按这个排序建的，倒序扫索引即可，不必额外排序。
     *
     * <p>分页用 {@code limit/offset} 而不是游标：评价列表是通用列表页，运营侧没有「翻页过程中
     * 不能漏掉新评价」的硬要求，游标分页会把接口契约复杂化（要额外维护游标状态）。
     */
    public Map<String, Object> page(Long productId, int page, int size) {
        if (productId == null) {
            throw new BizException("请指定商品");
        }
        int current = Math.max(page, 1);
        int pageSize = size <= 0 ? 10 : Math.min(size, MAX_PAGE_SIZE);
        long offset = (long) (current - 1) * pageSize;

        List<ProductReview> rows = reviewMapper.selectList(Wrappers.<ProductReview>lambdaQuery()
                .eq(ProductReview::getProductId, productId)
                .orderByDesc(ProductReview::getCreateTime)
                .orderByDesc(ProductReview::getId)
                .last("limit " + pageSize + " offset " + offset));

        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("page", current);
        vo.put("size", pageSize);
        vo.put("list", rows.stream().map(this::toVO).toList());
        return vo;
    }

    /** 匿名评价不吐 userId：匿名只影响展示，但「展示」就是这条记录对外的全部意义 */
    private Map<String, Object> toVO(ProductReview review) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", review.getId());
        vo.put("productId", review.getProductId());
        vo.put("rating", review.getRating());
        vo.put("content", review.getContent());
        vo.put("images", review.getImages());
        vo.put("anonymous", review.getAnonymous());
        vo.put("userId", Integer.valueOf(1).equals(review.getAnonymous()) ? null : review.getUserId());
        vo.put("createTime", review.getCreateTime() == null ? "" : review.getCreateTime().toString());
        return vo;
    }

    private String normalize(String value, int maxLength, String label) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(label + "不能超过 " + maxLength + " 字");
        }
        return trimmed;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
