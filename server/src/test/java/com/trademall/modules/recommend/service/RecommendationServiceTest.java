package com.trademall.modules.recommend.service;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.recommend.controller.RecommendController;
import com.trademall.modules.recommend.entity.UserRecommendation;
import com.trademall.modules.recommend.mapper.UserRecommendationMapper;
import com.trademall.modules.recommend.vo.RecommendProduct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 在线侧的行为钉点，核心只有一条：<b>它只查表，不做任何计算</b>。
 *
 * <p>「只查不算」在这里不是靠注释声明的，而是靠两条可执行的断言：
 * <ol>
 *   <li><b>依赖层</b>：{@link RecommendationService} 的构造函数只接受
 *       {@link UserRecommendationMapper} 一个参数 —— 它<b>连</b>订单/收藏/足迹的 Mapper
 *       <b>都拿不到</b>，所以「顺手现算一下」在编译期就是不可能的；</li>
 *   <li><b>交互层</b>：下面 {@code onlyReadsRecommendationTable} 用 {@code verify} 断言
 *       整次请求只发生了「查结果表 + 批量查商品」两次交互，聚合/排序类方法一次都没被调用。</li>
 * </ol>
 * 这两条一起，才构成「离线算、在线读」这个边界在测试上的证明。
 */
class RecommendationServiceTest {

    private final UserRecommendationMapper mapper = mock(UserRecommendationMapper.class);

    private final RecommendationService service = new RecommendationService(mapper);

    private final RecommendController controller = new RecommendController(service);

    @BeforeEach
    void login() {
        UserContext.set(new UserContext.LoginUser(1L, "BUYER", "127.0.0.1"));
    }

    @AfterEach
    void logout() {
        // ThreadLocal 不清会串到别的用例里，读到上一个测试留下的身份
        UserContext.clear();
    }

    // ---------- 工具 ----------

    private static UserRecommendation row(long userId, long productId, int score, String reason) {
        return UserRecommendation.of(userId, productId, score, reason, LocalDateTime.now());
    }

    private static RecommendProduct product(long id, String title, int status) {
        RecommendProduct p = new RecommendProduct();
        p.setId(id);
        p.setTitle(title);
        p.setOriginPrice(1999);
        p.setCoverColor("#4f7cff");
        p.setStatus(status);
        p.setCategoryId(7L);
        p.setRatingAvg(47);
        return p;
    }

    // ---------- 只查不算 ----------

    @Test
    @DisplayName("只查不计算：整次请求只有「查结果表 + 批量查商品」两次交互，没有任何聚合/信号查询")
    void onlyReadsRecommendationTable() {
        when(mapper.selectTop(1L, 20, 0L))
                .thenReturn(List.of(row(1L, 101L, 900, UserRecommendation.REASON_BOUGHT)));
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(101L, "耳机", 1)));

        service.recommend(20, 1);

        // ① 读的是「已经算好的结果」，两次调用，形状固定
        verify(mapper).selectTop(1L, 20, 0L);
        verify(mapper).selectProductBriefs(any());
        // ② 除此之外一次交互都没有 —— 尤其是这些「现算才会用到」的方法，
        //    它们若被调用，就说明有人把离线计算塞回了请求路径
        verify(mapper, never()).selectBoughtProductIds(anyLong());
        verify(mapper, never()).selectFavoriteProductIds(anyLong());
        verify(mapper, never()).selectBrowsedProductIds(anyLong());
        verify(mapper, never()).selectCategoryCandidates(any());
        verify(mapper, never()).selectHotCandidates(anyInt());
        verify(mapper, never()).selectSignalUserIds(anyLong(), anyInt());
        verify(mapper, never()).selectCategoryRefs(any());
        verify(mapper, never()).insertBatch(any());
        verify(mapper, never()).deleteByUserId(anyLong());
        // 连 BaseMapper 的通用 select 都没被用来「顺手捞一遍商品表」
        verifyNoMoreInteractions(mapper);
    }

    @Test
    @DisplayName("只查不算：返回的分数与理由直接来自表里的行，服务层没有重算")
    void scoreAndReasonComeFromStoredRow() {
        // 表里存的是什么，接口就返回什么（999 与 hot 都对不上任何一条信号的算法结果）
        when(mapper.selectTop(1L, 20, 0L)).thenReturn(List.of(row(1L, 101L, 999, UserRecommendation.REASON_HOT)));
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(101L, "耳机", 1)));

        Map<String, Object> vo = service.recommend(20, 1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) vo.get("list");
        assertEquals(999, list.get(0).get("score"), "分数必须原样透出：重算过就不是同一个数了");
        assertEquals(UserRecommendation.REASON_HOT, list.get(0).get("reason"));
    }

    // ---------- 兜底 ----------

    @Test
    @DisplayName("空结果走热销兜底：返回 user_id=0 的榜，fallback=true，绝不返回空列表")
    void emptyResultFallsBackToHotList() {
        when(mapper.selectTop(1L, 20, 0L)).thenReturn(List.of());
        when(mapper.selectTop(UserRecommendation.HOT_USER_ID, 20, 0L))
                .thenReturn(List.of(row(0L, 201L, 800, UserRecommendation.REASON_HOT)));
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(201L, "爆款", 1)));

        Map<String, Object> vo = service.recommend(20, 1);

        assertEquals(true, vo.get("fallback"), "兜底必须对前端可见：这批结果不是为 TA 算的");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) vo.get("list");
        assertEquals(1, list.size());
        assertEquals(201L, list.get(0).get("productId"));
        assertEquals(UserRecommendation.REASON_HOT, list.get(0).get("reason"));
    }

    @Test
    @DisplayName("冷启动：新用户没有个性化结果时同样走热销兜底，而不是空白页")
    void coldStartUserSeesHotList() {
        // 新用户：结果表里没有它的任何一行
        when(mapper.selectTop(9L, 20, 0L)).thenReturn(List.of());
        when(mapper.selectTop(UserRecommendation.HOT_USER_ID, 20, 0L))
                .thenReturn(List.of(row(0L, 201L, 800, UserRecommendation.REASON_HOT)));
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(201L, "爆款", 1)));
        UserContext.set(new UserContext.LoginUser(9L, "BUYER", "127.0.0.1"));

        Map<String, Object> vo = service.recommend(20, 1);

        assertEquals(true, vo.get("fallback"));
        assertEquals(1, ((List<?>) vo.get("list")).size());
    }

    @Test
    @DisplayName("有结果时不兜底，也不去读热销榜：fallback=false")
    void noFallbackWhenPersonalizedExists() {
        when(mapper.selectTop(1L, 20, 0L)).thenReturn(List.of(row(1L, 101L, 900, UserRecommendation.REASON_BOUGHT)));
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(101L, "耳机", 1)));

        Map<String, Object> vo = service.recommend(20, 1);

        assertEquals(false, vo.get("fallback"));
        verify(mapper, never()).selectTop(eq(UserRecommendation.HOT_USER_ID), anyInt(), anyLong());
    }

    @Test
    @DisplayName("第 2 页为空不兜底：翻过个性化结果之后再塞热销榜，等于换了一批无关的东西")
    void emptySecondPageDoesNotFallBack() {
        when(mapper.selectTop(1L, 20, 20L)).thenReturn(List.of());

        Map<String, Object> vo = service.recommend(20, 2);

        assertEquals(false, vo.get("fallback"));
        verify(mapper, never()).selectTop(eq(UserRecommendation.HOT_USER_ID), anyInt(), anyLong());
        assertEquals(List.of(), vo.get("list"));
    }

    // ---------- limit 上限 ----------

    @Test
    @DisplayName("limit 上限 50：要 100 条只给 50，越界是钳位而不是报错")
    void limitIsCappedAtFifty() {
        when(mapper.selectTop(1L, 50, 0L)).thenReturn(List.of());

        Map<String, Object> vo = service.recommend(100, 1);

        verify(mapper).selectTop(1L, 50, 0L);
        assertEquals(50, vo.get("size"));
    }

    @Test
    @DisplayName("limit 非法时（0 / 负数）退回默认 20，而不是返回空")
    void limitFallsBackToDefault() {
        when(mapper.selectTop(anyLong(), anyInt(), anyLong())).thenReturn(List.of());

        assertEquals(20, service.recommend(0, 1).get("size"));
        assertEquals(20, service.recommend(-5, 1).get("size"));
    }

    @Test
    @DisplayName("控制器不传参时用默认值 20 / 第 1 页")
    void controllerDefaults() {
        when(mapper.selectTop(anyLong(), anyInt(), anyLong())).thenReturn(List.of());

        Map<String, Object> data = controller.recommend(null, null).getData();

        assertEquals(20, data.get("size"));
        assertEquals(1, data.get("page"));
        verify(mapper, times(2)).selectTop(anyLong(), anyInt(), anyLong());
    }

    // ---------- 不 N+1 ----------

    @Test
    @DisplayName("不 N+1：50 条推荐只查一次商品，不是 50 次")
    void productsAreFetchedInOneBatch() {
        List<UserRecommendation> rows = new java.util.ArrayList<>();
        List<RecommendProduct> products = new java.util.ArrayList<>();
        for (long i = 1; i <= 50; i++) {
            rows.add(row(1L, i, 1000 - (int) i, UserRecommendation.REASON_BOUGHT));
            products.add(product(i, "商品" + i, 1));
        }
        when(mapper.selectTop(1L, 50, 0L)).thenReturn(rows);
        when(mapper.selectProductBriefs(any())).thenReturn(products);

        Map<String, Object> vo = service.recommend(50, 1);

        // ① 结果表只被读一次（不是循环里逐条读）
        verify(mapper, times(1)).selectTop(1L, 50, 0L);
        // ② 无论多少条推荐，商品只查一次；且传进去的就是这一页的全部 ID
        ArgumentCaptor<Collection<Long>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(mapper, times(1)).selectProductBriefs(captor.capture());
        assertEquals(50, captor.getValue().size());
        assertEquals(50, ((List<?>) vo.get("list")).size());
        // 也没有退化成逐条查询
        verifyNoMoreInteractions(mapper);
    }

    // ---------- 商品缺失 / 下架 ----------

    @Test
    @DisplayName("商品已被删除时丢掉这一行；已下架的保留并标 available=false")
    void deletedProductIsDroppedButOfflineOneKept() {
        when(mapper.selectTop(1L, 20, 0L)).thenReturn(List.of(
                row(1L, 101L, 900, UserRecommendation.REASON_BOUGHT),
                row(1L, 102L, 800, UserRecommendation.REASON_BOUGHT)));
        // 101 已下架（status=0），102 在商品表里根本查不到（已删除）
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(101L, "已下架", 0)));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) service.recommend(20, 1).get("list");

        assertEquals(1, list.size(), "查不到商品的推荐行必须丢掉，不能留个空壳");
        assertEquals(101L, list.get(0).get("productId"));
        assertEquals(false, list.get(0).get("available"), "下架商品仍然展示，但标成不可购买");
    }

    @Test
    @DisplayName("未登录直接 401：身份只能来自 UserContext，不能被请求参数伪造")
    void requiresLogin() {
        UserContext.clear();

        BizException e = assertThrows(BizException.class, () -> service.recommend(20, 1));
        assertEquals(401, e.getCode());
        verify(mapper, never()).selectTop(anyLong(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("常量对齐：limit 默认 20 / 上限 50，每用户上限 50，每批 200 个用户")
    void constantsStayAligned() {
        assertEquals(20, RecommendationService.DEFAULT_LIMIT);
        assertEquals(50, RecommendationService.MAX_LIMIT, "在线接口 limit 上限是 50");
        assertEquals(50, RecommendationJob.MAX_PER_USER, "每个用户最多算 50 条");
        assertEquals(200, RecommendationJob.USER_BATCH, "每批 200 个用户");
        assertEquals(0L, UserRecommendation.HOT_USER_ID, "热销榜靠保留值 0 承载");
    }

    @Test
    @DisplayName("结果里带 score 与 reason：推荐可追溯，不是一堆没有来历的商品")
    void responseCarriesReason() {
        when(mapper.selectTop(1L, 20, 0L))
                .thenReturn(List.of(row(1L, 101L, 750, UserRecommendation.REASON_FAVORITED)));
        when(mapper.selectProductBriefs(any())).thenReturn(List.of(product(101L, "耳机", 1)));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) service.recommend(20, 1).get("list");

        assertEquals(750, list.get(0).get("score"));
        assertEquals(UserRecommendation.REASON_FAVORITED, list.get(0).get("reason"));
        assertTrue(list.get(0).containsKey("available"));
        assertFalse(list.get(0).containsKey("userId"), "响应体不该回带 userId");
    }
}
