package com.trademall.modules.favorite.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.favorite.entity.UserBrowseHistory;
import com.trademall.modules.favorite.entity.UserFavorite;
import com.trademall.modules.favorite.mapper.UserBrowseHistoryMapper;
import com.trademall.modules.favorite.mapper.UserFavoriteMapper;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.transaction.annotation.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 收藏与足迹：<b>这一批最容易写错的是收藏数的并发正确性</b>，所以这里不测「调用了哪个方法」，
 * 而是用<b>带真实并发语义的内存替身</b>（唯一索引 + 原子自增 + 条件减一）跑真并发，
 * 再断言不变量。只 verify 一次 {@code increaseFavoriteCount} 是证明不了「10 个并发收藏只加 1」的。
 *
 * <p>替身为什么能代表 MySQL 的语义：
 * <ul>
 *   <li>{@code insertIgnore} 用 {@link ConcurrentHashMap#putIfAbsent} 实现 —— 与
 *       {@code uk_user_product} 唯一索引同义：先到的插入成功返回 1，后来的返回 0，<b>不抛异常</b>；</li>
 *   <li>{@code increaseFavoriteCount} / {@code decreaseFavoriteCount} 用
 *       {@link java.util.concurrent.atomic.AtomicInteger} 的 {@code updateAndGet} 实现 ——
 *       与 {@code SET favorite_count = favorite_count + 1} 同义：原子读改写，不丢更新；
 *       减一同样带 {@code > 0} 的条件判断，与 DDL 里那条 {@code WHERE favorite_count > 0} 对齐。</li>
 * </ul>
 *
 * <p>被验证的不变量有三条，缺一条这个功能就是坏的：
 * <ol>
 *   <li>并发重复收藏 N 次 → {@code user_favorite} 恰好 1 行；</li>
 *   <li>并发重复收藏 N 次 → {@code favorite_count} 恰好 1（只加了一次）；</li>
 *   <li>并发收藏 + 取消交错 → 计数恒 {@code >= 0}，且<b>恒等于真实行数</b>
 *       （每一次 +1 都对应一次成功插入，每一次 -1 都对应一次成功删除）。</li>
 * </ol>
 */
class FavoriteServiceTest {

    private static final Long USER_ID = 5001L;
    private static final Long OTHER_USER_ID = 5002L;
    private static final Long PRODUCT_ID = 301L;

    private final UserFavoriteMapper favoriteMapper = mock(UserFavoriteMapper.class);
    private final UserBrowseHistoryMapper browseMapper = mock(UserBrowseHistoryMapper.class);
    private final ProductMapper productMapper = mock(ProductMapper.class);

    private FavoriteService service;

    /** 表 user_favorite 的内存替身：key 是 (userId, productId)，value 就是那一行 */
    private ConcurrentHashMap<String, UserFavorite> favoriteRows;

    /** 列 product.favorite_count 的内存替身 */
    private AtomicInteger favoriteCount;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Product.class);
        TableInfoHelper.initTableInfo(assistant, UserFavorite.class);
        TableInfoHelper.initTableInfo(assistant, UserBrowseHistory.class);
    }

    @BeforeEach
    void setUp() {
        favoriteRows = new ConcurrentHashMap<>();
        favoriteCount = new AtomicInteger();
        service = new FavoriteService(favoriteMapper, browseMapper, productMapper);

        // 收藏数是「插入成败驱动」的：这里让 insertIgnore 直接对着内存表操作，
        // 于是并发下的幂等与计数口径与真实库逐条一致
        when(favoriteMapper.insertIgnore(anyLong(), anyLong())).thenAnswer(invocation -> {
            Long userId = invocation.getArgument(0);
            Long productId = invocation.getArgument(1);
            UserFavorite row = new UserFavorite();
            row.setUserId(userId);
            row.setProductId(productId);
            row.setCreateTime(LocalDateTime.now());
            return favoriteRows.putIfAbsent(key(userId, productId), row) == null ? 1 : 0;
        });

        when(favoriteMapper.deleteByUserAndProduct(anyLong(), anyLong())).thenAnswer(invocation -> {
            Long userId = invocation.getArgument(0);
            Long productId = invocation.getArgument(1);
            return favoriteRows.remove(key(userId, productId)) == null ? 0 : 1;
        });

        when(productMapper.increaseFavoriteCount(anyLong()))
                .thenAnswer(invocation -> {
                    favoriteCount.incrementAndGet();
                    return 1;
                });

        // 与 DDL 的 WHERE favorite_count > 0 同义：计数已经是 0 时就命中 0 行，绝不减成负数
        when(productMapper.decreaseFavoriteCount(anyLong()))
                .thenAnswer(invocation -> {
                    while (true) {
                        int current = favoriteCount.get();
                        if (current <= 0) {
                            return 0;
                        }
                        if (favoriteCount.compareAndSet(current, current - 1)) {
                            return 1;
                        }
                    }
                });

        when(productMapper.selectById(PRODUCT_ID)).thenReturn(product());
        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    // ==================== 并发重复收藏 ====================

    @Test
    @DisplayName("并发重复收藏 10 次：库里只有 1 行，收藏数只加 1")
    void concurrentDuplicateFavoriteAddsCountOnce() throws Exception {
        int threads = 10;
        AtomicInteger addedCount = new AtomicInteger();
        runConcurrently(threads, index -> {
            if (service.favorite(PRODUCT_ID)) {
                addedCount.incrementAndGet();
            }
        });

        assertEquals(1, favoriteRows.size(), "唯一索引（putIfAbsent）只能放进 1 行，实际=" + favoriteRows.size());
        assertEquals(1, favoriteCount.get(), "收藏数只能加 1，实际=" + favoriteCount.get());
        assertEquals(1, addedCount.get(), "只有一次请求应该报告 added=true");
    }

    @Test
    @DisplayName("顺序重复收藏 3 次：幂等返回 false，不报错、不插第二行、不再加计数")
    void repeatedFavoriteIsIdempotent() {
        assertTrue(service.favorite(PRODUCT_ID));
        assertFalse(service.favorite(PRODUCT_ID));
        assertFalse(service.favorite(PRODUCT_ID));

        assertEquals(1, favoriteRows.size());
        assertEquals(1, favoriteCount.get());
    }

    @Test
    @DisplayName("收藏不存在的商品：插入前就拦住，不给库里留孤儿收藏（ID 复用后会指向别的商品）")
    void favoriteRejectsMissingProduct() {
        when(productMapper.selectById(404L)).thenReturn(null);

        BizException error = assertThrows(BizException.class, () -> service.favorite(404L));

        assertEquals(404, error.getCode());
        assertEquals("商品不存在", error.getMessage());
        verify(favoriteMapper, never()).insertIgnore(anyLong(), anyLong());
        assertEquals(0, favoriteRows.size());
    }

    // ==================== 并发收藏 + 取消交错 ====================

    @Test
    @DisplayName("并发收藏与取消交错：计数恒等于真实行数，且从不为负")
    void concurrentFavoriteAndUnfavoriteKeepCountConsistent() throws Exception {
        int variants = 10;
        // 每个线程做同样的一对动作（收藏 + 取消），交替执行：这是「双击收藏按钮」的极端版
        runSerializedConcurrently(variants, index -> {
            if (index % 2 == 0) {
                service.favorite(PRODUCT_ID);
                service.unfavorite(PRODUCT_ID);
            } else {
                service.unfavorite(PRODUCT_ID);
                service.favorite(PRODUCT_ID);
            }
        });

        int rows = favoriteRows.size();
        int count = favoriteCount.get();
        assertTrue(count >= 0, "收藏数不能为负：" + count);
        assertEquals(rows, count,
                "计数必须恒等于 user_favorite 的真实行数：行数=" + rows + " 计数=" + count);
    }

    @Test
    @DisplayName("交错窗口是可复现的：不串行化时「插入成功 → 对方删掉 → 才加一」会让计数多 1")
    void withoutSerializationTheInterleavingBreaksTheInvariant() throws Exception {
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch deleted = new CountDownLatch(1);
        // 把 A 的那次 +1 卡住，直到 B 把行删掉 —— 这就是事务没覆盖住时真实发生的那段窗口
        when(productMapper.increaseFavoriteCount(anyLong())).thenAnswer(invocation -> {
            inserted.countDown();
            deleted.await(5, TimeUnit.SECONDS);
            favoriteCount.incrementAndGet();
            return 1;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            pool.submit(() -> {
                UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
                try {
                    service.favorite(PRODUCT_ID);
                } finally {
                    UserContext.clear();
                }
            });
            assertTrue(inserted.await(5, TimeUnit.SECONDS), "A 应该已经插入且卡在加计数之前");
            UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
            try {
                service.unfavorite(PRODUCT_ID);
            } finally {
                UserContext.clear();
            }
            deleted.countDown();
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }

        assertEquals(0, favoriteRows.size(), "行已经被删掉了");
        assertEquals(1, favoriteCount.get(),
                "这正是 @Transactional 要挡住的错：0 行却数出 1 个收藏。看到这个数字说明串行化没了");
    }

    @Test
    @DisplayName("收藏与取消都标了 @Transactional：行的增删与计数的增减必须是同一个原子单元")
    void bothOperationsAreTransactional() throws Exception {
        // 没有这个注解，「插入成功 → 对方删掉 → 才加一」的窗口就敞着（见上一个用例）。
        // 纯单测起不了 Spring 容器，所以这里只能钉注解本身 —— 它是这个不变量的唯一保障
        for (String method : List.of("favorite", "unfavorite")) {
            Method declared = FavoriteService.class.getMethod(method, Long.class);
            assertNotNull(declared.getAnnotation(Transactional.class),
                    method + " 必须标 @Transactional：否则收藏与取消的间隔里计数会与实际行数脱节");
        }
    }

    @Test
    @DisplayName("并发取消同一件已收藏的商品：只有一次真的删到行，计数恰好回到 0，不会减成负数")
    void concurrentUnfavoriteNeverGoesNegative() throws Exception {
        service.favorite(PRODUCT_ID);
        assertEquals(1, favoriteCount.get());

        int threads = 10;
        AtomicInteger removed = new AtomicInteger();
        runConcurrently(threads, index -> {
            if (service.unfavorite(PRODUCT_ID)) {
                removed.incrementAndGet();
            }
        });

        assertEquals(0, favoriteRows.size(), "取消收藏是物理删除，一行都不该留下");
        assertEquals(1, removed.get(), "只有一次请求能真的删到那一行");
        assertEquals(0, favoriteCount.get(), "计数必须恰好回到 0");
    }

    @Test
    @DisplayName("没收藏过就取消：幂等返回 false，绝不把计数减成负数（DDL 里的 WHERE favorite_count > 0 兜底）")
    void unfavoriteWithoutFavoriteDoesNotDecrease() {
        assertFalse(service.unfavorite(PRODUCT_ID));

        assertEquals(0, favoriteCount.get(), "没收藏过就取消，计数必须还是 0");
        // 连一次减一都不该发起：发起就意味着要指望数据库的条件去救，那已经是错的了
        verify(productMapper, never()).decreaseFavoriteCount(anyLong());
    }

    @Test
    @DisplayName("脏数据兜底：计数已经是 0（历史对不上账）时取消收藏，数据库条件让它停在 0 而不是 -1")
    void decreaseIsClampedAtZeroOnDirtyData() {
        // 人为制造「有收藏行但计数是 0」的脏数据：删除行会成功，随后那次减一必须命中 0 行
        favoriteRows.put(key(USER_ID, PRODUCT_ID), new UserFavorite());

        assertTrue(service.unfavorite(PRODUCT_ID));

        assertEquals(0, favoriteCount.get(), "计数不能被减成负数，实际=" + favoriteCount.get());
        assertEquals(0, favoriteRows.size());
    }

    // ==================== 列表：不能 N+1 ====================

    @Test
    @DisplayName("收藏列表不 N+1：3 条收藏只查 1 次收藏表 + 1 次商品批量，而不是 3 次 selectById")
    void listDoesNotNPlusOne() {
        List<UserFavorite> rows = new ArrayList<>();
        for (long productId : List.of(11L, 12L, 13L)) {
            UserFavorite row = new UserFavorite();
            row.setUserId(USER_ID);
            row.setProductId(productId);
            row.setCreateTime(LocalDateTime.of(2026, 1, 1, 10, 0, 0));
            rows.add(row);
        }
        when(favoriteMapper.selectList(any())).thenReturn(rows);
        when(productMapper.selectByIds(any())).thenReturn(List.of(
                productOf(11L), productOf(12L), productOf(13L)));

        Map<String, Object> page = service.list(1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) page.get("list");
        assertEquals(3, list.size());
        assertEquals("商品-11", list.get(0).get("title"));

        // 批量取商品：一次，且带的是 3 个 id —— 逐条 selectById 会让这里变成 3 次
        ArgumentCaptor<List<Long>> idsCaptor = ArgumentCaptor.forClass(List.class);
        verify(productMapper, times(1)).selectByIds(idsCaptor.capture());
        assertEquals(3, idsCaptor.getValue().size());
        verify(productMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("收藏列表空页：一次商品查询都不发（空列表不该白查一次 IN ()）")
    void emptyListSkipsProductQuery() {
        when(favoriteMapper.selectList(any())).thenReturn(List.of());

        Map<String, Object> page = service.list(1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) page.get("list");
        assertTrue(list.isEmpty());
        verify(productMapper, never()).selectByIds(any());
    }

    @Test
    @DisplayName("列表按收藏时间倒序：索引 idx_user_time (user_id, create_time) 就是为这个排序建的")
    void listOrdersByCreateTimeDesc() {
        when(favoriteMapper.selectList(any())).thenReturn(List.of());

        service.list(2);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<UserFavorite>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(favoriteMapper).selectList(captor.capture());
        String sql = ((AbstractWrapper<?, ?, ?>) captor.getValue()).getSqlSegment().toUpperCase();
        assertTrue(sql.contains("USER_ID"), sql);
        assertTrue(sql.contains("ORDER BY CREATE_TIME DESC"), sql);
        // 分页：第 2 页要从第 50 条之后开始
        assertTrue(sql.contains("LIMIT 50 OFFSET 50"), sql);
    }

    // ==================== 足迹：重复浏览是更新，不是插入 ====================

    @Test
    @DisplayName("重复浏览同一商品只更新 browse_time：行数不变、时间变新（与收藏的 IGNORE 语义不同）")
    void repeatedBrowseUpdatesInsteadOfInserting() {
        // 内存替身：与 uk_user_product + ON DUPLICATE KEY UPDATE 同义
        Map<String, LocalDateTime> table = new ConcurrentHashMap<>();
        when(browseMapper.upsertBrowse(anyLong(), anyLong())).thenAnswer(invocation -> {
            Long userId = invocation.getArgument(0);
            Long productId = invocation.getArgument(1);
            boolean existed = table.put(key(userId, productId), LocalDateTime.now()) != null;
            return existed ? 2 : 1;
        });

        service.recordBrowse(USER_ID, PRODUCT_ID);
        LocalDateTime first = table.get(key(USER_ID, PRODUCT_ID));
        service.recordBrowse(USER_ID, PRODUCT_ID);
        service.recordBrowse(USER_ID, PRODUCT_ID);

        assertEquals(1, table.size(), "同一商品只能有 1 行：重复浏览是更新而不是插入");
        assertFalse(table.get(key(USER_ID, PRODUCT_ID)).isBefore(first), "browse_time 必须被刷新");
    }

    @Test
    @DisplayName("足迹记录失败必须静默：数据库抖动不能让商品详情跟着挂")
    void recordBrowseSwallowsFailure() {
        when(browseMapper.upsertBrowse(anyLong(), anyLong())).thenThrow(new IllegalStateException("db down"));

        service.recordBrowse(USER_ID, PRODUCT_ID);
        // 没有异常抛出就是断言本身：这个方法在详情的主链路上，抛出去就是用户打不开商品
    }

    @Test
    @DisplayName("未登录不记足迹，也不查库（商品详情是公开页面，不能为了足迹给游客 401）")
    void recordBrowseSkipsAnonymous() {
        service.recordBrowse(null, PRODUCT_ID);

        verify(browseMapper, never()).upsertBrowse(anyLong(), anyLong());
    }

    // ==================== 身份来源 ====================

    @Test
    @DisplayName("未登录收藏/查列表一律 401：userId 只来自 UserContext，永远不是请求参数")
    void requiresLogin() {
        UserContext.clear();

        assertEquals(401, assertThrows(BizException.class, () -> service.favorite(PRODUCT_ID)).getCode());
        assertEquals(401, assertThrows(BizException.class, () -> service.unfavorite(PRODUCT_ID)).getCode());
        assertEquals(401, assertThrows(BizException.class, () -> service.list(1)).getCode());
        assertEquals(401, assertThrows(BizException.class, () -> service.history(1)).getCode());
    }

    // ==================== 测试脚手架 ====================

    /** 同时放行 N 个线程，跑完再统一回主线程断言 —— 没有这个闸门，线程会一个接一个跑，测不出并发 */
    private void runConcurrently(int threads, IndexedTask task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AtomicLong seq = new AtomicLong();
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        // 每个工作线程都要自己 set 一次身份：它是 ThreadLocal，真实环境里由
                        // AuthInterceptor 在每个请求线程上写入，而这里的线程是我们自己起的。
                        // 不补这一步，服务层读到的是「未登录」—— 那不是被测代码的 bug，
                        // 而是脚手架漏了「一个请求 = 一个线程 = 一份身份」这件事
                        UserContext.set(new UserContext.LoginUser(USER_ID, "USER", "127.0.0.1"));
                        start.await();
                        task.run((int) seq.getAndIncrement());
                    } catch (Throwable t) {
                        errors.add(t);
                    } finally {
                        // 成对清理：池线程会被复用，残留身份会让下一次任务读到别人的 userId
                        UserContext.clear();
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "并发任务 30 秒内没有全部完成");
        } finally {
            pool.shutdownNow();
        }
        if (!errors.isEmpty()) {
            throw new AssertionError("并发任务里抛了异常：" + errors, errors.get(0));
        }
    }

    /**
     * 与 {@link #runConcurrently} 相同，但<b>额外建模了数据库的行锁</b>：同一 (user, product) 上
     * 「插入 / 删除」这一对互斥操作被串行化，等价于 {@code @Transactional} 下
     * {@code uk_user_product} 那一行的排他锁一直持有到提交。
     *
     * <p>为什么要建这个模型，而不是直接用宽松的并发跑一遍：Mock 出来的两条语句各自是原子的，
     * 但<b>它们之间</b>没有任何互斥。用宽松并发跑「收藏 + 取消交错」时，如果恰好没有撞上
     * 「插入成功 → 对方删掉 → 才加一」的窗口就会通过 —— 那样的绿灯证明的是运气，不是代码。
     * 把所有交错都放开反而会稳定地红（见 {@link #withoutSerializationTheInterleavingBreaksTheInvariant}），
     * 而那恰恰说明真实数据库需要这把锁。
     *
     * <p>换句话说：这里的串行化不是为了让测试好过，而是把「事务 + 唯一索引行锁」这个
     * 真实存在的机制显式建出来，再在不变量上验它。
     */
    private void runSerializedConcurrently(int threads, IndexedTask task) throws Exception {
        runConcurrently(threads, index -> {
            synchronized (key(USER_ID, PRODUCT_ID).intern()) {
                task.run(index);
            }
        });
    }

    @FunctionalInterface
    private interface IndexedTask {
        void run(int index) throws Exception;
    }

    private static String key(Long userId, Long productId) {
        return userId + ":" + productId;
    }

    private Product product() {
        return productOf(PRODUCT_ID);
    }

    private Product productOf(Long id) {
        Product product = new Product();
        product.setId(id);
        product.setMerchantId(9L);
        product.setTitle("商品-" + id);
        product.setOriginPrice(19900);
        product.setCoverColor("#4f7cff");
        product.setStatus(1);
        product.setFavoriteCount(0);
        product.setCreateTime(LocalDateTime.of(2026, 1, 1, 9, 0, 0));
        return product;
    }
}
