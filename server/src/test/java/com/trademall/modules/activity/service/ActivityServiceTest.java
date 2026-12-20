package com.trademall.modules.activity.service;

import com.trademall.common.cache.RedisCacheClient;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.activity.entity.FlashActivity;
import com.trademall.modules.activity.mapper.FlashActivityMapper;
import com.trademall.modules.cache.service.CacheEvictService;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.seckill.service.SeckillStockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商家改活动库存：已售是既成事实，不能被抹掉。
 *
 * <p>这条测试是踩过坑之后补的——最初我把"先覆盖总库存、再算已售"的顺序写反了，
 * 结果可用库存被算成原值不变，等于把少掉的部分当成没卖出去，会超卖。
 */
class ActivityServiceTest {

    private final FlashActivityMapper activityMapper = mock(FlashActivityMapper.class);
    private final CacheEvictService cacheEvictService = mock(CacheEvictService.class);
    private final SeckillStockService stockService = mock(SeckillStockService.class);
    private final ActivityBloomFilter bloomFilter = mock(ActivityBloomFilter.class);

    private ActivityService service() {
        org.mockito.Mockito.when(bloomFilter.mightContain(anyLong())).thenReturn(true);
        return new ActivityService(activityMapper, mock(ProductMapper.class),
                mock(RedisCacheClient.class), cacheEvictService, stockService, bloomFilter);
    }

    private FlashActivity activity(int totalStock, int availableStock) {
        FlashActivity activity = new FlashActivity();
        activity.setId(9001L);
        activity.setProductId(9001L);
        activity.setMerchantId(9001L);
        activity.setTotalStock(totalStock);
        activity.setAvailableStock(availableStock);
        activity.setFlashPrice(39900);
        activity.setStartTime(LocalDateTime.now().minusHours(1));
        activity.setEndTime(LocalDateTime.now().plusDays(1));
        activity.setStatus(FlashActivity.STATUS_ONLINE);
        return activity;
    }

    @AfterEach
    void clear() {
        UserContext.clear();
    }

    @Test
    @DisplayName("改小总库存：可用库存 = 新总库存 − 已售（原 100/剩 37 → 改 80 后剩 17）")
    void updateKeepsSoldAmount() {
        UserContext.set(new UserContext.LoginUser(9001L, "MERCHANT", "127.0.0.1"));
        when(activityMapper.selectById(9001L)).thenReturn(activity(100, 37));

        service().update(9001L, 80, LocalDateTime.now(), LocalDateTime.now().plusDays(1));

        ArgumentCaptor<FlashActivity> captor = ArgumentCaptor.forClass(FlashActivity.class);
        verify(activityMapper).updateById(captor.capture());
        FlashActivity saved = captor.getValue();
        assertEquals(80, saved.getTotalStock());
        // 已售 = 100 − 37 = 63，所以新可用 = 80 − 63 = 17（而不是保持 37）
        assertEquals(17, saved.getAvailableStock());
        verify(stockService).resetStock(9001L, 17, 80);
    }

    @Test
    @DisplayName("详情在 Redis 未预热时回退数据库可用库存，而不是总库存")
    void detailFallsBackToDbAvailableStock() {
        // 活动 9004 这种已结束的场次从未预热过 Redis：列表回退 available_stock 显示 0/20，
        // 详情曾用 totalStock 兜底显示 20/20 —— 同一个活动两个页面互相打架。
        when(activityMapper.selectById(9001L)).thenReturn(activity(20, 0));
        ActivityCacheVO cached = new ActivityCacheVO(9001L, 9001L, 9001L, "测试活动", "测试商品", "描述",
                9900, 15900, "#4f7cff", 20, 1,
                "2026-01-01T00:00:00", "2026-01-02T00:00:00", 1);
        RedisCacheClient cacheClient = mock(RedisCacheClient.class);
        when(cacheClient.<ActivityCacheVO>getWithLogicExpire(anyString(), eq(ActivityCacheVO.class), anyLong(), any()))
                .thenReturn(cached);
        when(stockService.currentStock(eq(9001L), anyInt())).thenReturn(0);
        when(bloomFilter.mightContain(anyLong())).thenReturn(true);
        ActivityService service = new ActivityService(activityMapper, mock(ProductMapper.class),
                cacheClient, cacheEvictService, stockService, bloomFilter);

        assertEquals(0, service.detail(9001L).get("remainingStock"));
        verify(stockService).currentStock(9001L, 0);
        verify(stockService, never()).currentStock(9001L, 20);
    }

    @Test
    @DisplayName("布隆过滤器确定不存在时直接拒绝，不回源缓存或数据库")
    void bloomMissRejectsBeforeCacheLookup() {
        when(bloomFilter.mightContain(99999L)).thenReturn(false);
        ActivityService service = new ActivityService(activityMapper, mock(ProductMapper.class),
                mock(RedisCacheClient.class), cacheEvictService, stockService, bloomFilter);

        assertThrows(BizException.class, () -> service.detail(99999L));
        verify(activityMapper, never()).selectById(99999L);
    }

    @Test
    @DisplayName("总库存改到小于已售：直接拒绝，且不更新数据库、不动 Redis")
    void rejectWhenTotalBelowSold() {
        UserContext.set(new UserContext.LoginUser(9001L, "MERCHANT", "127.0.0.1"));
        when(activityMapper.selectById(9001L)).thenReturn(activity(100, 37)); // 已售 63

        BizException error = assertThrows(BizException.class,
                () -> service().update(9001L, 50, LocalDateTime.now(), LocalDateTime.now().plusDays(1)));

        assertTrue(error.getMessage().contains("已售出的 63 件"));
        verify(activityMapper, never()).updateById(any(FlashActivity.class));
        verify(stockService, never()).resetStock(anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("不是自己的活动不能改")
    void rejectOtherMerchant() {
        UserContext.set(new UserContext.LoginUser(9002L, "MERCHANT", "127.0.0.1"));
        when(activityMapper.selectById(9001L)).thenReturn(activity(100, 37));
        BizException error = assertThrows(BizException.class,
                () -> service().update(9001L, 80, LocalDateTime.now(), LocalDateTime.now().plusDays(1)));
        assertEquals(403, error.getCode());
    }
}
