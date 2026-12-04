package com.trademall.modules.favorite.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.favorite.entity.UserBrowseHistory;
import com.trademall.modules.favorite.entity.UserFavorite;
import com.trademall.modules.favorite.mapper.UserBrowseHistoryMapper;
import com.trademall.modules.favorite.mapper.UserFavoriteMapper;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 收藏与浏览记录。
 *
 * <p><b>这个类的全部难点在收藏数</b>，两部分缺一不可：
 * <ol>
 *   <li><b>幂等</b>：同一用户重复收藏同一商品，库里只能有 1 行。这由 {@code uk_user_product}
 *       唯一索引兜底 —— 应用层的「先查一下有没有收藏过」只负责给出人话，并发下 10 个请求
 *       会一起读到「没收藏过」，唯一索引才是真正拦住后面 9 个的东西。</li>
 *   <li><b>计数</b>：{@code product.favorite_count} 只能加 1。因此加一<b>不能</b>写在
 *       「收藏成功」这个业务分支里，而要写在「插入真的影响了 1 行」这个数据库事实之后 ——
 *       {@link UserFavoriteMapper#insertIgnore} 返回 0 就说明唯一索引挡下了这次重复，
 *       此时一个字节都不该写。同理，减一只发生在 {@code deleteByUserAndProduct} 返回 1 时。</li>
 * </ol>
 *
 * <p><b>收藏与取消都必须在一个事务里完成（{@code @Transactional}），这一点是必须的而不是顺手加的。</b>
 * 只看「单次操作」时两次写各自原子就够了，但<b>收藏与取消交错</b>时不够：
 * <pre>
 *   A: INSERT IGNORE 成功（行进了库，还没加计数）
 *   B: DELETE        成功（行被删了，计数 -1，此时计数还是 0，被 WHERE > 0 挡住）
 *   A: favorite_count + 1  →  结果：表里 0 行，计数却是 1
 * </pre>
 * 计数与真实行数就此对不上，而且没有任何异常。根因是「行的增删」与「计数的增减」是两次
 * 独立的写，中间那段时间别人可以横插一手。
 *
 * <p>放进同一个事务后，A 的 {@code INSERT IGNORE} 会一直持有 {@code uk_user_product}
 * 那一行的排他锁直到提交，B 的 {@code DELETE} 必须等它 —— 两种操作因此被数据库串行化，
 * 不会再有「插入成功但计数没算上」的窗口。这不是分布式锁，就是 InnoDB 的普通行锁 +
 * 唯一索引，代价只是「同一用户对同一商品的收藏/取消会排队」，那是这个业务本来就应该的顺序。
 *
 * <p><b>锁顺序是固定的，不能调换</b>：两条路径都是「先锁 user_favorite 那一行，再改 product 那一行」，
 * 顺序一致才不会互相死锁。所以 {@code favorite} 里那次 {@code selectById} 只是普通一致性读
 * （不加锁），真正需要抢占的只有 {@code user_favorite} 的行锁。
 *
 * <p><b>没有用 {@code SELECT ... FOR UPDATE} 来「先查后改」</b>：那会把「有没有收藏过」这个判断
 * 挪到应用层，于是唯一索引从「兜底」变成「唯一防线」的反面 —— 代码看起来在保证，
 * 实际上靠的还是索引。这里让插入/删除本身返回影响行数，判断与写入是同一件事。
 *
 * <p>浏览记录的「更新而非插入」见 {@link UserBrowseHistoryMapper#upsertBrowse}：
 * 单条 {@code INSERT ... ON DUPLICATE KEY UPDATE}，不存在先查后改的窗口。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FavoriteService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    /** 列表一页最多多少条：不做无上限查询，与「我的订单」「评价列表」的上限口径一致 */
    private static final int MAX_PAGE_SIZE = 50;

    private final UserFavoriteMapper favoriteMapper;
    private final UserBrowseHistoryMapper browseMapper;
    private final ProductMapper productMapper;

    /**
     * 收藏一个商品。
     *
     * <p>顺序不能改：<b>先查商品是否存在，再插收藏</b>。反过来的话，收藏一个不存在的商品
     * 会先在 {@code user_favorite} 里留下一行孤儿数据（没有外键拦它），之后商品被创建、
     * ID 复用，这行收藏就莫名其妙指向了一件用户从没看过的商品。
     *
     * @return true 表示这次真的新增了收藏；false 表示本来就收藏过（幂等，不是错误）
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean favorite(Long productId) {
        Long userId = requireUserId();
        requireProduct(productId);

        // 重复收藏不是错误：用户刷新页面、双击按钮、开两个标签页都会触发。
        // 这里返回 false 而不是抛异常，让前端能统一按「已在收藏夹里」渲染
        if (favoriteMapper.insertIgnore(userId, productId) == 0) {
            log.debug("重复收藏已被唯一索引挡下，计数不变 userId={}, productId={}", userId, productId);
            return false;
        }
        // 走到这里说明上面那条 INSERT 真的插了一行 —— 这是「加一」的唯一合法依据。
        // 不能写成「先 exists() 判断再插入再 +1」：并发下判断这一步形同虚设
        productMapper.increaseFavoriteCount(productId);
        log.info("收藏成功 userId={}, productId={}", userId, productId);
        return true;
    }

    /**
     * 取消收藏。
     *
     * <p>减一同样由「删除真的影响了 1 行」驱动：没收藏过就取消，不能把别人的收藏数减掉。
     * 数据库那侧还额外有 {@code WHERE favorite_count > 0} 兜底，所以即便历史数据里计数
     * 已经偏高（比如某次进程死在两次写之间），这里也最多把计数减到 0，绝不会变负数。
     *
     * @return true 表示这次真的删掉了一行；false 表示本来就没收藏（幂等）
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean unfavorite(Long productId) {
        Long userId = requireUserId();
        if (productId == null) {
            throw new BizException("请指定商品");
        }
        if (favoriteMapper.deleteByUserAndProduct(userId, productId) == 0) {
            return false;
        }
        productMapper.decreaseFavoriteCount(productId);
        log.info("取消收藏 userId={}, productId={}", userId, productId);
        return true;
    }

    /**
     * 我的收藏（分页，收藏时间倒序），带商品信息。
     *
     * <p><b>不做 N+1</b>：先按用户分页取出收藏行，再用一次 {@code id IN (...)} 把本页商品
     * 批量捞回来，最后在内存里按收藏行的顺序拼装。逐条 {@code selectById} 在 50 条一页时
     * 是 51 次往返，且延迟随页大小线性放大；批量恒为 2 次，与页大小无关。
     *
     * <p>商品已被下架 / 逻辑删除时仍然保留这一行，并打上 {@code available=false}：
     * 用户收藏过的东西不该凭空消失，否则他会以为「我明明收藏了」。
     */
    public Map<String, Object> list(int page) {
        Long userId = requireUserId();
        int current = Math.max(page, 1);
        long offset = (long) (current - 1) * MAX_PAGE_SIZE;

        List<UserFavorite> rows = favoriteMapper.selectList(Wrappers.<UserFavorite>lambdaQuery()
                .eq(UserFavorite::getUserId, userId)
                .orderByDesc(UserFavorite::getCreateTime)
                // id 作为次级排序：同一秒内收藏的多个商品必须有稳定顺序，
                // 否则两次翻页之间的顺序可能变化，用户会看到重复或漏掉的行
                .orderByDesc(UserFavorite::getId)
                .last("limit " + MAX_PAGE_SIZE + " offset " + offset));
        if (rows.isEmpty()) {
            return pageOf(current, List.of());
        }

        List<Long> productIds = rows.stream().map(UserFavorite::getProductId).distinct().toList();
        Map<Long, Product> products = productMapper.selectByIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity(), (a, b) -> a));

        List<Map<String, Object>> list = new ArrayList<>(rows.size());
        for (UserFavorite row : rows) {
            Product product = products.get(row.getProductId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", row.getProductId());
            item.put("favoriteTime", format(row.getCreateTime()));
            item.put("title", product == null ? "" : product.getTitle());
            item.put("coverColor", product == null ? "#4f7cff" : product.getCoverColor());
            item.put("originPrice", product == null ? null : product.getOriginPrice());
            item.put("favoriteCount", product == null || product.getFavoriteCount() == null
                    ? 0 : product.getFavoriteCount());
            // 商品被下架（status != 1）或被逻辑删除（selectByIds 已被 @TableLogic 过滤掉）时
            // 这一行仍然返回，但标成不可购买 —— 前端据此置灰，而不是把整行藏起来
            item.put("available", product != null && Integer.valueOf(1).equals(product.getStatus()));
            list.add(item);
        }
        return pageOf(current, list);
    }

    /**
     * 我的浏览记录（分页，最近浏览在前），带商品信息。
     *
     * <p>与收藏同样的批量取商品，只是排序依据换成 {@code browse_time}。
     */
    public Map<String, Object> history(int page) {
        Long userId = requireUserId();
        int current = Math.max(page, 1);
        long offset = (long) (current - 1) * MAX_PAGE_SIZE;

        List<UserBrowseHistory> rows = browseMapper.selectList(Wrappers.<UserBrowseHistory>lambdaQuery()
                .eq(UserBrowseHistory::getUserId, userId)
                .orderByDesc(UserBrowseHistory::getBrowseTime)
                .orderByDesc(UserBrowseHistory::getId)
                .last("limit " + MAX_PAGE_SIZE + " offset " + offset));
        if (rows.isEmpty()) {
            return pageOf(current, List.of());
        }

        List<Long> productIds = rows.stream().map(UserBrowseHistory::getProductId).distinct().toList();
        Map<Long, Product> products = productMapper.selectByIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity(), (a, b) -> a));

        List<Map<String, Object>> list = new ArrayList<>(rows.size());
        for (UserBrowseHistory row : rows) {
            Product product = products.get(row.getProductId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", row.getProductId());
            item.put("browseTime", format(row.getBrowseTime()));
            item.put("title", product == null ? "" : product.getTitle());
            item.put("coverColor", product == null ? "#4f7cff" : product.getCoverColor());
            item.put("originPrice", product == null ? null : product.getOriginPrice());
            item.put("available", product != null && Integer.valueOf(1).equals(product.getStatus()));
            list.add(item);
        }
        return pageOf(current, list);
    }

    /**
     * 记一条浏览（由 {@link BrowseHistoryRecorder} 在后台线程里调用）。
     *
     * <p><b>userId 是入参而不是从 {@code UserContext} 里取</b>：这个方法跑在线程池里，
     * ThreadLocal 里什么都没有（请求线程的上下文不会跟着任务一起过去）。身份必须在
     * 提交任务之前、在请求线程上取好再传进来 —— 反过来「在池线程里读 UserContext」
     * 会读到 null，或者更糟：读到上一个任务残留的身份，把 A 的足迹记到 B 头上。
     *
     * <p>这里再兜一层 try/catch：{@link BrowseHistoryRecorder} 已经吞过一次异常，
     * 但那个 catch 只覆盖「提交任务」这一步，任务真正执行时抛出的异常是在池线程里冒的，
     * 会在日志里留下一条没人处理的堆栈。兜在这里，能让「记足迹失败」只留一行 warn。
     */
    public void recordBrowse(Long userId, Long productId) {
        if (userId == null || productId == null) {
            return;
        }
        try {
            browseMapper.upsertBrowse(userId, productId);
        } catch (Exception e) {
            log.warn("记录浏览足迹失败（不影响商品详情） userId={}, productId={}, cause={}",
                    userId, productId, e.getMessage());
        }
    }

    private Map<String, Object> pageOf(int page, List<Map<String, Object>> list) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("page", page);
        vo.put("size", MAX_PAGE_SIZE);
        vo.put("list", list);
        return vo;
    }

    /** 收藏一个不存在的商品要在插入前拦住：没有外键，孤儿收藏会在 ID 复用后指向无关商品 */
    private void requireProduct(Long productId) {
        if (productId == null) {
            throw new BizException("请指定商品");
        }
        if (productMapper.selectById(productId) == null) {
            throw new BizException(404, "商品不存在");
        }
    }

    private static String format(LocalDateTime time) {
        return time == null ? "" : time.format(TIME_FORMAT);
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
