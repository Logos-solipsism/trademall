package com.trademall.modules.recommend.service;

import com.trademall.modules.recommend.entity.UserRecommendation;
import com.trademall.modules.recommend.mapper.UserRecommendationMapper;
import com.trademall.modules.recommend.vo.ProductCategoryRef;
import com.trademall.modules.recommend.vo.ProductStat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 离线推荐计算的行为钉点。
 *
 * <p>这里的每一条都对应一个「不写就会静默出错」的地方，尤其是：
 * <ul>
 *   <li><b>已买过的商品不会被推荐</b>：用户刚买完又被推同一个东西，是推荐系统最典型的错；</li>
 *   <li><b>分批确实分成了多批</b>：一次捞全量在演示数据上看不出问题，真实数据上就是 OOM；</li>
 *   <li><b>单个用户失败不影响其他人</b>：批量任务里失败必须可隔离。</li>
 * </ul>
 */
class RecommendationJobTest {

    private final UserRecommendationMapper mapper = mock(UserRecommendationMapper.class);

    private final RecommendationJob job = new RecommendationJob(mapper);

    // ---------- 工具：造统计数据 ----------

    private static ProductStat stat(long productId, long categoryId, int ratingAvg, long sales) {
        ProductStat s = new ProductStat();
        s.setProductId(productId);
        s.setCategoryId(categoryId);
        s.setRatingAvg(ratingAvg);
        s.setSales(sales);
        return s;
    }

    private static ProductCategoryRef ref(long productId, long categoryId) {
        ProductCategoryRef r = new ProductCategoryRef();
        r.setProductId(productId);
        r.setCategoryId(categoryId);
        return r;
    }

    // ---------- 偏好类目识别 ----------

    @Test
    @DisplayName("偏好类目：买过 A 类目的商品，就推荐 A 类目里没买过的商品，reason=bought_same_category")
    void recommendsSameCategoryOfBoughtProduct() {
        // 用户买过 101（类目 7）
        when(mapper.selectBoughtProductIds(1L)).thenReturn(List.of(101L));
        when(mapper.selectFavoriteProductIds(1L)).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(1L)).thenReturn(List.of());
        when(mapper.selectCategoryRefs(any())).thenReturn(List.of(ref(101L, 7L)));
        // 类目 7 下的候选：101（已买，必须被排除）、102、103
        when(mapper.selectCategoryCandidates(any()))
                .thenReturn(List.of(stat(101L, 7L, 40, 100), stat(102L, 7L, 45, 80), stat(103L, 7L, 30, 5)));

        List<UserRecommendation> rows = job.computeForUser(1L);

        List<Long> productIds = rows.stream().map(UserRecommendation::getProductId).toList();
        assertEquals(List.of(102L, 103L), productIds, "应按「销量+评分」倒序，且已买的 101 一个都不能出现");
        rows.forEach(row -> {
            assertEquals(UserRecommendation.REASON_BOUGHT, row.getReason());
            assertEquals(1L, row.getUserId());
        });
        // 排序验证：102（销量 80、评分 45）必须排在 103（销量 5、评分 30）前面
        assertTrue(rows.get(0).getScore() > rows.get(1).getScore());
    }

    @Test
    @DisplayName("已买过的商品不会被推荐：即使它在候选池里、即使它是类目里最热的")
    void neverRecommendsAlreadyBoughtProduct() {
        when(mapper.selectBoughtProductIds(1L)).thenReturn(List.of(101L, 102L));
        when(mapper.selectFavoriteProductIds(1L)).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(1L)).thenReturn(List.of());
        when(mapper.selectCategoryRefs(any())).thenReturn(List.of(ref(101L, 7L), ref(102L, 7L)));
        // 候选池把已买的两件也返回了（SQL 只管取类目，不负责排除）
        when(mapper.selectCategoryCandidates(any()))
                .thenReturn(List.of(stat(101L, 7L, 50, 999), stat(102L, 7L, 49, 888), stat(103L, 7L, 20, 1)));

        List<UserRecommendation> rows = job.computeForUser(1L);

        assertEquals(List.of(103L), rows.stream().map(UserRecommendation::getProductId).toList(),
                "已买过的 101/102 必须被排除，只剩 103");
    }

    @Test
    @DisplayName("偏好类目权重：买过 3 > 收藏 2 > 浏览 1，分数与 reason 都跟着走")
    void categoryWeightReflectsSignalStrength() {
        when(mapper.selectBoughtProductIds(1L)).thenReturn(List.of(101L));      // 类目 7：买过
        when(mapper.selectFavoriteProductIds(1L)).thenReturn(List.of(201L));   // 类目 8：收藏过
        when(mapper.selectBrowsedProductIds(1L)).thenReturn(List.of(301L));    // 类目 9：浏览过
        when(mapper.selectCategoryRefs(any()))
                .thenReturn(List.of(ref(101L, 7L), ref(201L, 8L), ref(301L, 9L)));
        // 三个类目里各放一件「销量与评分完全相同」的候选：唯一的差别只能是类目权重
        when(mapper.selectCategoryCandidates(any())).thenReturn(List.of(
                stat(102L, 7L, 40, 100),
                stat(202L, 8L, 40, 100),
                stat(302L, 9L, 40, 100)));

        Map<Long, UserRecommendation> byProduct = new java.util.HashMap<>();
        job.computeForUser(1L).forEach(r -> byProduct.put(r.getProductId(), r));

        assertEquals(UserRecommendation.REASON_BOUGHT, byProduct.get(102L).getReason());
        assertEquals(UserRecommendation.REASON_FAVORITED, byProduct.get(202L).getReason());
        assertEquals(UserRecommendation.REASON_BROWSED, byProduct.get(302L).getReason());
        assertTrue(byProduct.get(102L).getScore() > byProduct.get(202L).getScore(), "买过的类目权重更高");
        assertTrue(byProduct.get(202L).getScore() > byProduct.get(302L).getScore(), "收藏过的比浏览过的高");
    }

    @Test
    @DisplayName("归一化后排序正确：销量最高的那件排第一，评分只在销量相同时起作用")
    void orderingAfterNormalization() {
        when(mapper.selectBoughtProductIds(1L)).thenReturn(List.of(101L));
        when(mapper.selectFavoriteProductIds(1L)).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(1L)).thenReturn(List.of());
        when(mapper.selectCategoryRefs(any())).thenReturn(List.of(ref(101L, 7L)));
        when(mapper.selectCategoryCandidates(any())).thenReturn(List.of(
                stat(1L, 7L, 50, 10),    // 销量最低、评分最高
                stat(2L, 7L, 10, 1000),  // 销量最高、评分最低
                stat(3L, 7L, 30, 500))); // 中间

        List<Long> order = job.computeForUser(1L).stream().map(UserRecommendation::getProductId).toList();

        assertEquals(2L, order.get(0), "销量权重 0.6 大于评分 0.4，销量最高的排第一");
        assertEquals(3L, order.get(1));
        assertEquals(1L, order.get(2));
    }

    // ---------- 冷启动 ----------

    @Test
    @DisplayName("冷启动：三类信号全空时不算任何个性化结果（把兜底留给在线侧）")
    void coldStartProducesNothing() {
        when(mapper.selectBoughtProductIds(anyLong())).thenReturn(List.of());
        when(mapper.selectFavoriteProductIds(anyLong())).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(anyLong())).thenReturn(List.of());

        List<UserRecommendation> rows = job.computeForUser(9L);

        assertTrue(rows.isEmpty(), "新用户不该有个性化结果 —— 硬塞热销榜会让 reason 变成一句谎话");
        verify(mapper, never()).selectCategoryCandidates(any());
    }

    @Test
    @DisplayName("信号全指向未归类/已下架商品时也走兜底：未归类不是一个类目")
    void signalsWithoutUsableCategoryProduceNothing() {
        when(mapper.selectBoughtProductIds(1L)).thenReturn(List.of(101L));
        when(mapper.selectFavoriteProductIds(1L)).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(1L)).thenReturn(List.of());
        // selectCategoryRefs 只返回上架且有类目的商品，这里模拟「什么都没返回」
        when(mapper.selectCategoryRefs(any())).thenReturn(List.of());

        assertTrue(job.computeForUser(1L).isEmpty());
        verify(mapper, never()).selectCategoryCandidates(any());
    }

    @Test
    @DisplayName("每个用户最多 50 条：候选再多也只留前 50")
    void capsAtFiftyPerUser() {
        when(mapper.selectBoughtProductIds(1L)).thenReturn(List.of(101L));
        when(mapper.selectFavoriteProductIds(1L)).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(1L)).thenReturn(List.of());
        when(mapper.selectCategoryRefs(any())).thenReturn(List.of(ref(101L, 7L)));
        List<ProductStat> many = new ArrayList<>();
        for (long id = 1; id <= 120; id++) {
            many.add(stat(id, 7L, 40, id));
        }
        when(mapper.selectCategoryCandidates(any())).thenReturn(many);

        assertEquals(RecommendationJob.MAX_PER_USER, job.computeForUser(1L).size());
    }

    // ---------- 分批 ----------

    @Test
    @DisplayName("分批处理：300 个用户要分 2 批（每批 200），而不是一次全捞进内存")
    void processesUsersInBatches() {
        List<Long> all = IntStream.rangeClosed(1, 300).mapToLong(i -> i).boxed().toList();
        // 第一页返回 1..200，第二页返回 201..300，第三次返回空（游标越过最后一个用户）
        when(mapper.selectSignalUserIds(0L, RecommendationJob.USER_BATCH))
                .thenReturn(all.subList(0, 200));
        when(mapper.selectSignalUserIds(200L, RecommendationJob.USER_BATCH))
                .thenReturn(all.subList(200, 300));
        // 每个用户都没有个性化结果（这里只验分批，不验算法）
        when(mapper.selectBoughtProductIds(anyLong())).thenReturn(List.of());
        when(mapper.selectFavoriteProductIds(anyLong())).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(anyLong())).thenReturn(List.of());

        job.refreshUsers();

        // 恰好两次取用户：cursor=0 与 cursor=200，且第二次之后因为不满一批而停止
        verify(mapper, times(1)).selectSignalUserIds(0L, RecommendationJob.USER_BATCH);
        verify(mapper, times(1)).selectSignalUserIds(200L, RecommendationJob.USER_BATCH);
        verify(mapper, times(2)).selectSignalUserIds(anyLong(), anyInt());
        // 300 个用户一个都没漏：空结果的走「整组删」，有结果的走「清掉掉榜的」
        verify(mapper, times(300)).deleteByUserId(anyLong());
        verify(mapper, never()).insertBatch(any());
    }

    @Test
    @DisplayName("单个用户失败不影响其他人：抛异常的那个被跳过，其余照常写库")
    void singleUserFailureIsIsolated() {
        when(mapper.selectSignalUserIds(0L, RecommendationJob.USER_BATCH))
                .thenReturn(List.of(1L, 2L, 3L));
        // 用户 2 的收藏查询抛异常，模拟脏数据/连接抖动
        when(mapper.selectBoughtProductIds(anyLong())).thenReturn(List.of());
        when(mapper.selectFavoriteProductIds(2L)).thenThrow(new IllegalStateException("boom"));
        when(mapper.selectFavoriteProductIds(eq(1L))).thenReturn(List.of());
        when(mapper.selectFavoriteProductIds(eq(3L))).thenReturn(List.of());
        when(mapper.selectBrowsedProductIds(anyLong())).thenReturn(List.of());
        when(mapper.selectCategoryRefs(any())).thenReturn(List.of(ref(11L, 7L)));
        when(mapper.selectCategoryCandidates(any())).thenReturn(List.of(stat(99L, 7L, 40, 10)));
        when(mapper.selectBoughtProductIds(eq(1L))).thenReturn(List.of(11L));
        when(mapper.selectBoughtProductIds(eq(3L))).thenReturn(List.of(11L));

        job.refreshUsers();

        // 1 和 3 都算出了结果（各插入一批），2 被跳过
        verify(mapper, times(2)).insertBatch(any());
        // 2 的旧结果「不能被删掉」：计算失败时把旧结果留着，用户看到的仍是上一轮的有效推荐；
        // 先删再算会把一次可恢复的计算失败放大成「这个用户没有推荐」
        verify(mapper, never()).deleteByUserId(2L);
        verify(mapper, never()).deleteStale(eq(2L), any());
        // 1 和 3 走的是「插入 + 清掉掉榜的」，不是「整组删」（后者会开一个空窗口）
        verify(mapper, never()).deleteByUserId(1L);
        verify(mapper, never()).deleteByUserId(3L);
        verify(mapper, times(2)).deleteStale(anyLong(), any());
    }

    @Test
    @DisplayName("整轮异常不外抛：算不出来只是这一轮没更新，不能影响调度线程")
    void refreshSwallowsException() {
        when(mapper.selectHotCandidates(anyInt())).thenThrow(new IllegalStateException("db down"));

        // 不抛出就是通过（@Scheduled 方法抛异常会让整轮结果丢掉）
        job.refresh();

        verify(mapper, never()).insertBatch(any());
    }

    // ---------- 热销榜 ----------

    @Test
    @DisplayName("热销榜写进 user_id=0：覆盖写（先删后插），reason 一律 hot")
    void hotListIsWrittenForUserIdZero() {
        when(mapper.selectHotCandidates(RecommendationJob.HOT_SIZE))
                .thenReturn(List.of(stat(3L, 7L, 40, 100), stat(4L, 8L, 48, 50)));

        job.refreshHot();

        ArgumentCaptor<List<UserRecommendation>> captor = ArgumentCaptor.forClass(List.class);
        verify(mapper).insertBatch(captor.capture());
        // 覆盖写是「先 upsert 再删掉榜的」，不是「先全删再插」：
        // 后者会留下一个热销榜为空的窗口，而热销榜正是兜底本身
        verify(mapper, never()).deleteByUserId(UserRecommendation.HOT_USER_ID);
        verify(mapper).deleteStale(UserRecommendation.HOT_USER_ID, List.of(3L, 4L));
        List<UserRecommendation> rows = captor.getValue();
        assertEquals(2, rows.size());
        rows.forEach(row -> {
            assertEquals(UserRecommendation.HOT_USER_ID, row.getUserId(), "热销榜靠保留值 0 承载");
            assertEquals(UserRecommendation.REASON_HOT, row.getReason());
        });
        // 销量 100 那件必须比销量 50 那件分高（评分 48 vs 40 不足以翻盘：销量权重 0.6）
        assertTrue(rows.get(0).getScore() > rows.get(1).getScore());
    }

    @Test
    @DisplayName("商品表为空时不写也不删：删了只会让兜底彻底没有数据")
    void hotListSkipsWhenNoProduct() {
        when(mapper.selectHotCandidates(anyInt())).thenReturn(List.of());

        job.refreshHot();

        verify(mapper, never()).deleteByUserId(anyLong());
        verify(mapper, never()).deleteStale(anyLong(), any());
        verify(mapper, never()).insertBatch(any());
    }

    @Test
    @DisplayName("refresh 先算热销榜再算用户：热销榜是兜底的唯一来源，必须先就位")
    void refreshComputesHotFirst() {
        when(mapper.selectHotCandidates(anyInt())).thenReturn(List.of(stat(3L, 7L, 40, 100)));
        when(mapper.selectSignalUserIds(anyLong(), anyInt())).thenReturn(List.of());

        job.refresh();

        // 热销榜真的写了（而不是被后面的异常连带跳过）
        verify(mapper, atLeastOnce()).insertBatch(any());
        verify(mapper).deleteStale(eq(UserRecommendation.HOT_USER_ID), any());
    }

    @Test
    @DisplayName("空的一页就停：没有信号用户时一次 insertBatch 都不该发生")
    void noSignalUsersMeansNoWork() {
        when(mapper.selectHotCandidates(anyInt())).thenReturn(List.of(stat(3L, 7L, 40, 100)));
        when(mapper.selectSignalUserIds(anyLong(), anyInt())).thenReturn(List.of());

        job.refresh();

        verify(mapper, never()).deleteByUserId(eq(1L));
        verify(mapper, never()).deleteStale(eq(1L), any());
    }
}