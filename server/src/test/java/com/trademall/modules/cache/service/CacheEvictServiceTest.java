package com.trademall.modules.cache.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.trademall.common.cache.RedisCacheClient;
import com.trademall.common.mq.MqEvents;
import com.trademall.common.mq.MqProducer;
import com.trademall.common.mq.MqTopics;
import com.trademall.modules.cache.entity.CacheSyncTask;
import com.trademall.modules.cache.mapper.CacheSyncTaskMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 缓存一致性：删缓存成功要投一条延迟消息做双删；删缓存失败要落补偿任务并投 MQ 重试。
 * 这三条是 Cache Aside 能兜住一致性的关键，用测试钉住。
 */
class CacheEvictServiceTest {

    private final RedisCacheClient cacheClient = mock(RedisCacheClient.class);
    private final CacheSyncTaskMapper taskMapper = mock(CacheSyncTaskMapper.class);
    private final MqProducer mqProducer = mock(MqProducer.class);

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), CacheSyncTask.class);
    }

    private CacheEvictService newService() {
        CacheEvictService service = new CacheEvictService(cacheClient, taskMapper, mqProducer);
        ReflectionTestUtils.setField(service, "doubleDeleteDelaySeconds", 5);
        return service;
    }

    @Test
    @DisplayName("删缓存成功：不落补偿任务，但要投延迟双删消息")
    void successOnlySendsDoubleDelete() {
        when(cacheClient.evict("activity:detail:9001")).thenReturn(true);
        newService().evictWithCompensation("activity:detail:9001");

        verify(taskMapper, never()).insert(any(CacheSyncTask.class));
        verify(mqProducer, times(1)).sendAsync(eq(MqTopics.CACHE_EVICT), anyString(),
                any(MqEvents.CacheEvictEvent.class), anyInt());
    }

    @Test
    @DisplayName("删缓存失败：落一条 PENDING 补偿任务，并投 MQ 让消费者重试")
    void failureWritesCompensationTask() {
        when(cacheClient.evict("activity:detail:9001")).thenReturn(false);
        newService().evictWithCompensation("activity:detail:9001");

        verify(taskMapper, times(1)).insert(any(CacheSyncTask.class));
        // 失败补偿 1 条 + 延迟双删 1 条
        verify(mqProducer, times(2)).sendAsync(eq(MqTopics.CACHE_EVICT), anyString(),
                any(MqEvents.CacheEvictEvent.class), anyInt());
    }

    @Test
    @DisplayName("补偿任务的初始状态是 PENDING、重试次数从 0 开始")
    void compensationTaskInitialState() {
        when(cacheClient.evict(anyString())).thenReturn(false);
        newService().evict("activity:detail:9001");

        org.mockito.ArgumentCaptor<CacheSyncTask> captor = org.mockito.ArgumentCaptor.forClass(CacheSyncTask.class);
        verify(taskMapper).insert(captor.capture());
        CacheSyncTask task = captor.getValue();
        org.junit.jupiter.api.Assertions.assertEquals(CacheSyncTask.STATUS_PENDING, task.getStatus());
        org.junit.jupiter.api.Assertions.assertEquals(0, task.getRetryCount());
        org.junit.jupiter.api.Assertions.assertEquals("activity:detail:9001", task.getCacheKey());
    }

    @Test
    @DisplayName("定时补偿无需 MQ，Redis 确认成功后仅更新当前任务")
    void recoverySavesPendingTaskWithoutMq() {
        CacheSyncTask task = recoveryTask(12L, CacheSyncTask.STATUS_PENDING);
        when(taskMapper.selectList(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<CacheSyncTask> query = invocation.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.startsWith("(status IN ("), sql);
            assertTrue(sql.endsWith("ORDER BY update_time ASC,id ASC LIMIT 100"), sql);
            assertTrue(query.getParamNameValuePairs().containsValue(CacheSyncTask.STATUS_PENDING));
            assertTrue(query.getParamNameValuePairs().containsValue(CacheSyncTask.STATUS_FAILED));
            return List.of(task);
        });
        when(cacheClient.evict(task.getCacheKey())).thenReturn(true);
        assertRecoveryUpdate(task, CacheSyncTask.STATUS_SUCCESS, "", false);

        newService().recoverCompensationTasks();

        InOrder order = inOrder(cacheClient, taskMapper);
        order.verify(cacheClient).evict(task.getCacheKey());
        order.verify(taskMapper).update(isNull(), any());
        verify(taskMapper, never()).insert(any(CacheSyncTask.class));
        verifyNoInteractions(mqProducer);
    }

    @Test
    @DisplayName("Redis 仍失败时更新当前任务的错误并在数据库中累加重试次数")
    void recoveryRecordsFailedRetry() {
        CacheSyncTask task = recoveryTask(27L, CacheSyncTask.STATUS_FAILED);
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        when(cacheClient.evict(task.getCacheKey())).thenReturn(false);
        assertRecoveryUpdate(task, CacheSyncTask.STATUS_FAILED, "定时补偿删除缓存失败", true);

        newService().recoverCompensationTasks();

        verify(cacheClient).evict(task.getCacheKey());
        verify(taskMapper).update(isNull(), any());
        verifyNoInteractions(mqProducer);
    }

    private void assertRecoveryUpdate(CacheSyncTask task, String status, String error, boolean incrementsRetry) {
        when(taskMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<CacheSyncTask> update = invocation.getArgument(1);
            String conditions = update.getSqlSegment();
            assertTrue(conditions.startsWith("(id = "));
            assertTrue(conditions.contains(" AND status IN "));
            assertFalse(conditions.contains("cache_key"));
            assertTrue(update.getParamNameValuePairs().containsValue(task.getId()));
            assertTrue(update.getParamNameValuePairs().containsValue(CacheSyncTask.STATUS_PENDING));
            assertTrue(update.getParamNameValuePairs().containsValue(CacheSyncTask.STATUS_FAILED));
            assertTrue(update.getSqlSet().startsWith("status=#{ew.paramNameValuePairs.MPGENVAL1},"));
            assertEquals(status, update.getParamNameValuePairs().get("MPGENVAL1"));
            assertEquals(error, update.getParamNameValuePairs().get("MPGENVAL2"));
            assertEquals(incrementsRetry, update.getSqlSet().contains("retry_count = retry_count + 1"));
            return 1;
        });
    }

    private CacheSyncTask recoveryTask(long id, String status) {
        CacheSyncTask task = new CacheSyncTask();
        task.setId(id);
        task.setCacheKey("activity:detail:9001");
        task.setStatus(status);
        return task;
    }
}
