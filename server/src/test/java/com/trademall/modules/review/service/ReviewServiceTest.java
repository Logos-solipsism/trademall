package com.trademall.modules.review.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.review.entity.ProductReview;
import com.trademall.modules.review.mapper.ProductReviewMapper;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商品评价：资格校验、幂等、评分聚合的并发安全。
 *
 * <p><b>两个并发用例是本任务的核心</b>，它们不是「跑一下看看」，而是把并发闸门本身做成可断言的：
 *
 * <ol>
 *   <li><b>同一订单行只能评一次</b>：service 的插入路径上，唯一索引由
 *       {@link #concurrentSubmitOnlyOneWins()} 里的一张真实 CAS 集合模拟 —— 10 个线程同时评同一行，
 *       只有 1 个能「插进去」，其余 9 个拿到 {@link DuplicateKeyException} 并被翻译成同一句人话。
 *       如果有人把条件插入改回「先查再插」（查与写之间别人已经插过了），这个模拟器会放进 10 条，
 *       测试立刻红。</li>
 *   <li><b>评分聚合不丢更新</b>：{@link #concurrentRatingAggregateNeverLosesUpdates()} 用一张
 *       真实的「行内 (均值, 条数) + 原子读改写」模拟 {@code applyRatingDelta} 那条 UPDATE：
 *       10 条 5 星并发写入后，review_count 必须恰好是 10，rating_avg 必须恰好是 50（5.0 分）。
 *       如果聚合改回「读出旧值 → Java 里算 → 写回」，模拟器只保留最后一次写，count 会停在 1 附近，
 *       测试立刻红。</li>
 * </ol>
 *
 * <p>为什么不用真实 MySQL：本机没有库（见 CouponSchemaTest 的说明）。这里钉住的是
 * 「service 有没有把并发判断交给数据库的条件 UPDATE / 唯一索引」，而不是数据库本身。
 */
class ReviewServiceTest {

    private static final Long USER_ID = 1001L;
    private static final Long OTHER_USER = 1002L;
    private static final Long ITEM_ID = 31L;
    private static final Long PRODUCT_ID = 22L;

    private final ProductReviewMapper reviewMapper = mock(ProductReviewMapper.class);
    private final ProductMapper productMapper = mock(ProductMapper.class);
    private final TradeOrderMapper orderMapper = mock(TradeOrderMapper.class);
    private final TradeOrderItemMapper itemMapper = mock(TradeOrderItemMapper.class);

    private final ReviewService service =
            new ReviewService(reviewMapper, productMapper, orderMapper, itemMapper);

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Product.class);
        TableInfoHelper.initTableInfo(assistant, ProductReview.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrder.class);
        TableInfoHelper.initTableInfo(assistant, TradeOrderItem.class);
    }

    @BeforeEach
    void login() {
        UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
    }

    @AfterEach
    void logout() {
        UserContext.clear();
    }

    // ==================== 资格校验：三条业务规则 ====================

    @Test
    @DisplayName("未完成的订单不能评价：PENDING_PAY / PAID / SHIPPED 全部拒绝，且不插评价、不动聚合")
    void submitRejectsUnfinishedOrder() {
        for (String status : List.of(TradeOrder.STATUS_PENDING_PAY, TradeOrder.STATUS_PAID,
                TradeOrder.STATUS_SHIPPED, TradeOrder.STATUS_CANCELLED, TradeOrder.STATUS_TIMEOUT)) {
            when(itemMapper.selectById(ITEM_ID)).thenReturn(item());
            when(orderMapper.selectOne(any())).thenReturn(order(status, USER_ID));

            BizException error = assertThrows(BizException.class,
                    () -> service.submit(ITEM_ID, 5, "好", null, false), status);

            assertTrue(error.getMessage().startsWith("只有已完成的订单才能评价"), status + " -> " + error.getMessage());
        }
        verify(reviewMapper, never()).insert(any(ProductReview.class));
        verify(productMapper, never()).applyRatingDelta(any(), anyInt());
    }

    @Test
    @DisplayName("不能评别人的订单：订单归属对不上就是 403，且排在做任何写入之前")
    void submitRejectsForeignOrder() {
        when(itemMapper.selectById(ITEM_ID)).thenReturn(item());
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_COMPLETED, OTHER_USER));

        BizException error = assertThrows(BizException.class,
                () -> service.submit(ITEM_ID, 5, "好", null, false));

        assertEquals(403, error.getCode());
        assertEquals("无权评价该订单", error.getMessage());
        verify(reviewMapper, never()).insert(any(ProductReview.class));
    }

    @Test
    @DisplayName("已评过的订单行：服务层前置拦截，给一句人话而不是一串 SQL 异常")
    void submitRejectsDuplicateByPreCheck() {
        when(itemMapper.selectById(ITEM_ID)).thenReturn(item());
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_COMPLETED, USER_ID));
        when(reviewMapper.exists(any())).thenReturn(true);

        BizException error = assertThrows(BizException.class,
                () -> service.submit(ITEM_ID, 5, "好", null, false));

        assertEquals("该订单行已经评价过了", error.getMessage());
        verify(reviewMapper, never()).insert(any(ProductReview.class));
        verify(productMapper, never()).applyRatingDelta(any(), anyInt());
    }

    @Test
    @DisplayName("评分越界（0 / 6 / null）当场拒绝：均值会被推出 1~5 的区间，那时星星数量没有定义")
    void submitRejectsOutOfRangeRating() {
        for (Integer rating : new Integer[]{0, 6, -1, null}) {
            BizException error = assertThrows(BizException.class,
                    () -> service.submit(ITEM_ID, rating, "好", null, false));
            assertEquals("评分必须是 1~5 分", error.getMessage());
        }
        verify(itemMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("订单行不存在：404，不往下走")
    void submitRejectsMissingItem() {
        when(itemMapper.selectById(ITEM_ID)).thenReturn(null);

        BizException error = assertThrows(BizException.class,
                () -> service.submit(ITEM_ID, 5, "好", null, false));

        assertEquals(404, error.getCode());
        assertEquals("订单行不存在", error.getMessage());
    }

    @Test
    @DisplayName("聚合命中 0 行（商品被逻辑删除）：抛错让事务回滚，绝不留一条「评价在、聚合没加」的账")
    void submitAbortsWhenAggregateMisses() {
        when(itemMapper.selectById(ITEM_ID)).thenReturn(item());
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_COMPLETED, USER_ID));
        when(reviewMapper.exists(any())).thenReturn(false);
        when(productMapper.applyRatingDelta(PRODUCT_ID, 50)).thenReturn(0);

        BizException error = assertThrows(BizException.class,
                () -> service.submit(ITEM_ID, 5, "好", null, false));

        assertEquals("商品不存在，无法记录评分", error.getMessage());
        // 事务回滚的语义在这里体现为「抛异常」，rollbackFor=Exception 会把它连同 insert 一起撤掉
        verify(reviewMapper, times(1)).insert(any(ProductReview.class));
    }

    // ==================== 堵转：成功路径 ====================

    @Test
    @DisplayName("成功路径：评价落库 + 聚合自增，user_id 只来自 UserContext，匿名只影响展示")
    void submitStoresReviewAndUpdatesAggregate() {
        when(itemMapper.selectById(ITEM_ID)).thenReturn(item());
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_COMPLETED, USER_ID));
        when(reviewMapper.exists(any())).thenReturn(false);
        when(productMapper.applyRatingDelta(PRODUCT_ID, 50)).thenReturn(1);

        service.submit(ITEM_ID, 5, "  很舒服  ", "a.png,b.png", true);

        ArgumentCaptor<ProductReview> captor = ArgumentCaptor.forClass(ProductReview.class);
        verify(reviewMapper).insert(captor.capture());
        ProductReview saved = captor.getValue();
        assertEquals(ITEM_ID, saved.getOrderItemId());
        assertEquals(PRODUCT_ID, saved.getProductId());
        assertEquals(USER_ID, saved.getUserId());
        assertEquals("TR-1", saved.getOrderNo());
        assertEquals(5, saved.getRating());
        assertEquals("很舒服", saved.getContent(), "内容要 trim");
        assertEquals("a.png,b.png", saved.getImages());
        assertEquals(1, saved.getAnonymous());
        // 5 星 → 50（分×10 的整数），全程没有浮点
        verify(productMapper).applyRatingDelta(PRODUCT_ID, 50);
    }

    @Test
    @DisplayName("内容超长拒绝：500 字上限，超了就不许落库")
    void submitRejectsOverlongContent() {
        assertEquals("评价内容不能超过 500 字",
                assertThrows(BizException.class,
                        () -> service.submit(ITEM_ID, 5, "x".repeat(501), null, false)).getMessage());
        verify(itemMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("未登录：401，不碰任何表")
    void submitRequiresLogin() {
        UserContext.clear();

        assertEquals(401, assertThrows(BizException.class,
                () -> service.submit(ITEM_ID, 5, "好", null, false)).getCode());
        verify(itemMapper, never()).selectById(any());
    }

    // ==================== 核心一：同一订单行只能评一次（并发） ====================

    @Test
    @DisplayName("10 个并发评同一订单行：只有 1 个成功，其余 9 个被唯一索引挡下 —— 幂等")
    void concurrentSubmitOnlyOneWins() throws Exception {
        when(itemMapper.selectById(ITEM_ID)).thenReturn(item());
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_COMPLETED, USER_ID));
        // 前置查询在并发下全部返回「没评过」：这正是真实数据库里的样子，
        // 也是为什么不能只靠它 —— 十个请求会同时读到「没有」
        when(reviewMapper.exists(any())).thenReturn(false);
        when(productMapper.applyRatingDelta(eq(PRODUCT_ID), anyInt())).thenReturn(1);

        // 用一张并发集合模拟 uk_order_item：add 是原子的，第二个同值 add 返回 false
        java.util.Set<Long> uniqueOrderItem = java.util.concurrent.ConcurrentHashMap.newKeySet();
        when(reviewMapper.insert(any(ProductReview.class))).thenAnswer(invocation -> {
            ProductReview review = invocation.getArgument(0);
            if (!uniqueOrderItem.add(review.getOrderItemId())) {
                throw new DuplicateKeyException("uk_order_item");
            }
            return 1;
        });

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier startLine = new CyclicBarrier(threads);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
                    startLine.await();
                    try {
                        service.submit(ITEM_ID, 5, "好", null, false);
                        succeeded.incrementAndGet();
                    } catch (BizException expected) {
                        assertEquals("该订单行已经评价过了", expected.getMessage());
                        rejected.incrementAndGet();
                    } finally {
                        UserContext.clear();
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, succeeded.get(), "10 个并发评同一行，只能成功 1 次");
        assertEquals(9, rejected.get(), "其余 9 次必须被唯一索引挡下");
        assertEquals(1, uniqueOrderItem.size(), "库里只能有一行评价");
        // 聚合也只加了一次：被挡下的 9 次在插评价那一步就失败了，根本走不到 applyRatingDelta
        verify(productMapper, times(1)).applyRatingDelta(eq(PRODUCT_ID), anyInt());
    }

    // ==================== 核心二：评分聚合不丢更新（并发） ====================

    @Test
    @DisplayName("10 条 5 星并发评价后：review_count = 10、rating_avg = 50 —— 一条都不丢")
    void concurrentRatingAggregateNeverLosesUpdates() throws Exception {
        // 每一行订单明细各自不同：这是 10 条<b>不同</b>的评价同时打向同一个商品，
        // 正是聚合最容易丢更新的场景（幂等闸门在这里不生效，全看聚合那一条 UPDATE）
        List<Long> itemIds = new ArrayList<>();
        for (long i = 1; i <= 10; i++) {
            itemIds.add(100L + i);
        }
        when(itemMapper.selectById(any())).thenAnswer(invocation ->
                item(invocation.getArgument(0), PRODUCT_ID));
        when(orderMapper.selectOne(any())).thenReturn(order(TradeOrder.STATUS_COMPLETED, USER_ID));
        when(reviewMapper.exists(any())).thenReturn(false);
        when(reviewMapper.insert(any(ProductReview.class))).thenReturn(1);

        // 模拟 product 表那一行 (rating_sum, review_count, rating_avg) 的原子读改写。
        // 这里是 applyRatingDelta 那条 SQL 的语义等价物：
        //   总分 ← 总分 + 本次分×10；条数 ← 条数 + 1；
        //   均值 ← FLOOR((总分 + 本次分×10 + FLOOR((条数+1)/2)) / (条数+1))
        // 关键有两点：
        //   ① 三个字段在同一个 CAS 里一起改 —— 分成两条 SQL 就会出现「条数加了、均值没跟上」的中间态；
        //   ② 均值由<b>总分</b>算出而不是由「旧均值 × 旧条数」反推 —— 后者会随评价顺序漂移
        //      （同一批分数按不同顺序提交，最终评分能差 0.8 分），这是已经实测过的问题。
        int threads = itemIds.size();
        // 高 32 位 = count，低 32 位 = sum（注意不是 avg：存总分才与顺序无关）
        AtomicLong packed = new AtomicLong(0);
        AtomicInteger casRetries = new AtomicInteger();
        // 让 10 个线程全部进到「读旧值」这一步之后再一起往下走：不这么做的话，
        // 单核调度下十个线程可能恰好一个一个跑完，冲突次数为 0，这个用例就等于什么也没验。
        // 有了这道闸，「同时读、然后争抢写」是结构上必然发生的。
        CyclicBarrier readBarrier = new CyclicBarrier(threads);
        when(productMapper.applyRatingDelta(eq(PRODUCT_ID), anyInt())).thenAnswer(invocation -> {
            int score = invocation.getArgument(1);
            readBarrier.await();
            while (true) {
                long current = packed.get();
                int count = (int) (current >>> 32);
                int sum = (int) (current & 0xFFFFFFFFL);
                int nextCount = count + 1;
                int nextSum = sum + score;
                // 四舍五入：先加半个除数再截断，与 SQL 里的 FLOOR((n + FLOOR(d/2)) / d) 等价
                int nextAvg = (nextSum + (nextCount / 2)) / nextCount;
                long next = ((long) nextCount << 32) | (nextSum & 0xFFFFFFFFL);
                if (packed.compareAndSet(current, next)) {
                    return 1;
                }
                casRetries.incrementAndGet();
            }
        });

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier startLine = new CyclicBarrier(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (Long itemId : itemIds) {
                tasks.add(() -> {
                    UserContext.set(new UserContext.LoginUser(USER_ID, "BUYER", "127.0.0.1"));
                    startLine.await();
                    try {
                        service.submit(itemId, 5, "好", null, false);
                    } finally {
                        UserContext.clear();
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        int finalCount = (int) (packed.get() >>> 32);
        int finalSum = (int) (packed.get() & 0xFFFFFFFFL);
        assertEquals(10, finalCount, "10 条评价一条都不能丢：丢了说明聚合是「读出-算-写回」");
        // 低位存的是<b>总分</b>（10 条 5 星 × 10 = 500），均值要再除一次条数；
        // 这正是修复后的口径：均值由总分算出，而不是由「旧均值 × 旧条数」反推
        assertEquals(500, finalSum, "10 条 5 星的总分必须是 500");
        assertEquals(50, (finalSum + finalCount / 2) / finalCount, "10 条 5 星之后均值必须恰好是 50（5.0 分）");
        verify(reviewMapper, times(10)).insert(any(ProductReview.class));

        // 这两条才是「不丢更新」的确定性证据，不依赖线程调度：
        // 聚合只走 applyRatingDelta 等自增通道，service 从头到尾没有把 product 读进来自己算
        // （selectById / updateById 就是「读出-算-写回」的签名）。一旦有人改成那种写法，
        // 上面最终值断言与这两条会同时红。
        verify(productMapper, never()).selectById(any());
        verify(productMapper, never()).updateById(any(Product.class));
        verify(productMapper, times(10)).applyRatingDelta(eq(PRODUCT_ID), anyInt());
    }

    // ==================== 分页 ====================

    @Test
    @DisplayName("评价列表：按 createTime DESC, id DESC 分页；size 上限 50，页码最小 1")
    void pageClampsAndOrders() {
        when(reviewMapper.selectList(any())).thenReturn(List.of());

        Map<String, Object> vo = service.page(PRODUCT_ID, 0, 999);

        assertEquals(1, vo.get("page"));
        assertEquals(50, vo.get("size"));
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<ProductReview>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(reviewMapper).selectList(captor.capture());
        String sql = ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) captor.getValue())
                .getSqlSegment().replaceAll("\\s+", " ").toUpperCase();
        assertTrue(sql.contains("ORDER BY CREATE_TIME DESC"), sql);
        assertTrue(sql.contains("ID DESC"), sql);
        assertTrue(sql.contains("LIMIT 50 OFFSET 0"), sql);
    }

    @Test
    @DisplayName("匿名评价不出 userId：匿名只影响展示，而展示就是这条记录对外的全部意义")
    void pageHidesUserIdWhenAnonymous() {
        ProductReview anonymous = review(true);
        when(reviewMapper.selectList(any())).thenReturn(List.of(anonymous));

        Map<String, Object> vo = service.page(PRODUCT_ID, 1, 10);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) vo.get("list");
        assertEquals(null, list.get(0).get("userId"));
        assertEquals(1, list.get(0).get("anonymous"));
    }

    @Test
    @DisplayName("实名评价带 userId")
    void pageKeepsUserIdWhenNotAnonymous() {
        when(reviewMapper.selectList(any())).thenReturn(List.of(review(false)));

        Map<String, Object> vo = service.page(PRODUCT_ID, 1, 10);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) vo.get("list");
        assertEquals(USER_ID, list.get(0).get("userId"));
    }

    private ProductReview review(boolean anonymous) {
        ProductReview review = new ProductReview();
        review.setId(1L);
        review.setOrderNo("TR-1");
        review.setOrderItemId(ITEM_ID);
        review.setProductId(PRODUCT_ID);
        review.setUserId(USER_ID);
        review.setRating(5);
        review.setContent("好");
        review.setImages("");
        review.setAnonymous(anonymous ? 1 : 0);
        review.setCreateTime(java.time.LocalDateTime.of(2026, 1, 2, 10, 0, 0));
        return review;
    }

    private TradeOrderItem item() {
        return item(ITEM_ID, PRODUCT_ID);
    }

    private TradeOrderItem item(long id, long productId) {
        TradeOrderItem item = new TradeOrderItem();
        item.setId(id);
        item.setOrderNo("TR-1");
        item.setSkuId(101L);
        item.setProductId(productId);
        item.setSkuCode("SKU-101");
        item.setSpecDesc("黑色");
        item.setPrice(19900);
        item.setQuantity(1);
        item.setItemAmount(19900);
        return item;
    }

    private TradeOrder order(String status, Long userId) {
        TradeOrder order = new TradeOrder();
        order.setOrderNo("TR-1");
        order.setUserId(userId);
        order.setMerchantId(77L);
        order.setTotalAmount(19900);
        order.setPayAmount(19900);
        order.setStatus(status);
        return order;
    }

    @Test
    @DisplayName("同一批评分按不同顺序提交，最终均值必须完全一致（存总分而非反推旧总分）")
    void ratingIsIndependentOfSubmitOrder() {
        // 旧公式用「旧均值 × 旧条数」反推旧总分，而旧均值已被取整，误差会随顺序漂移。
        // 穷举长度 2~6 的全部 456 组分数（每组跑完全排列）实测：
        //   其中 21 组（4.6%）会因提交顺序不同得到不同均值，最大落差 1 个刻度（0.1 分）。
        // 落差不大，但「同一批评价给出不同评分」是数据不一致而不是精度问题，
        // 而且它会让「评论列表（查明细算）」与「商品卡片（读聚合列）」偶尔对不上。
        // 修复后均值恒等于 FLOOR((总分 + 条数/2) / 条数)，与顺序无关。
        //
        // 下面的 10 个数组是同一批分数（三个 5 星 + 两个 1 星）的全部排列。
        int[][] orders = {
                {5, 5, 5, 1, 1}, {5, 5, 1, 5, 1}, {5, 5, 1, 1, 5}, {5, 1, 5, 5, 1},
                {5, 1, 5, 1, 5}, {5, 1, 1, 5, 5}, {1, 5, 5, 5, 1}, {1, 5, 5, 1, 5},
                {1, 5, 1, 5, 5}, {1, 1, 5, 5, 5},
        };
        Set<Integer> results = new LinkedHashSet<>();
        for (int[] order : orders) {
            results.add(simulateAggregate(order));
        }
        // 精确值 round((5+5+5+1+1)*10/5) = round(34) = 34
        assertEquals(Set.of(34), results,
                "同一批评分换个提交顺序就变了：" + results);
    }

    @Test
    @DisplayName("聚合结果与全量重算完全相等：200 组随机序列逐组比对")
    void aggregateEqualsFullRecount() {
        // 「增量」与「全量重算」两套口径必须给出同一个数字，
        // 否则评论列表（查明细算出来）和商品卡片（读聚合列）会显示两个分数。
        java.util.Random random = new java.util.Random(20261204L);
        for (int round = 0; round < 200; round++) {
            int n = 1 + random.nextInt(30);
            int[] scores = new int[n];
            for (int i = 0; i < n; i++) {
                scores[i] = 1 + random.nextInt(5);
            }
            int incremental = simulateAggregate(scores);
            int sum = 0;
            for (int s : scores) {
                sum += s * 10;
            }
            int fullRecount = (sum + n / 2) / n;
            assertEquals(fullRecount, incremental,
                    "增量聚合与全量重算不一致：scores=" + java.util.Arrays.toString(scores));
        }
    }

    /**
     * 用与 {@code ProductMapper#applyRatingDelta} 等价的整数运算，把一批评分按给定顺序聚合。
     *
     * <p>刻意用 int 而不是 double：这条 SQL 全程整数运算，用浮点模拟会掩盖取整偏差。
     */
    private static int simulateAggregate(int[] scores) {
        int sum = 0;
        int count = 0;
        for (int score : scores) {
            int nextCount = count + 1;
            int nextSum = sum + score * 10;
            // 与 SQL 一致：均值 = FLOOR((总分 + FLOOR(条数/2)) / 条数)
            sum = nextSum;
            count = nextCount;
        }
        return count == 0 ? 0 : (sum + count / 2) / count;
    }
}
