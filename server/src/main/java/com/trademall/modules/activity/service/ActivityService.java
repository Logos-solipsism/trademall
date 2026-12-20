package com.trademall.modules.activity.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.cache.RedisCacheClient;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.activity.entity.FlashActivity;
import com.trademall.modules.activity.mapper.FlashActivityMapper;
import com.trademall.modules.cache.service.CacheEvictService;
import com.trademall.modules.product.entity.Product;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.seckill.service.SeckillStockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 活动查询与商家侧维护。
 * 读：活动详情走「逻辑过期缓存」，剩余库存在 Redis 里实时扣减，两者职责分开。
 * 写：先更新数据库、再删缓存（Cache Aside），删失败有补偿。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final FlashActivityMapper activityMapper;
    private final ProductMapper productMapper;
    private final RedisCacheClient cacheClient;
    private final CacheEvictService cacheEvictService;
    private final SeckillStockService stockService;
    private final ActivityBloomFilter activityBloomFilter;

    @Value("${trademall.cache.activity-logic-expire-seconds:60}")
    private long activityLogicExpireSeconds;

    /** 抢购列表：只展示有效活动，按开始时间倒序 */
    public List<Map<String, Object>> listOnline(String keyword) {
        List<FlashActivity> activities = activityMapper.selectList(Wrappers.<FlashActivity>lambdaQuery()
                .eq(FlashActivity::getStatus, FlashActivity.STATUS_ONLINE)
                .like(keyword != null && !keyword.isBlank(), FlashActivity::getTitle, keyword)
                .orderByAsc(FlashActivity::getStartTime)
                .last("limit 30"));
        return activities.stream().map(this::toListItem).toList();
    }

    /** 活动详情：走逻辑过期缓存，缓存未命中或逻辑过期都会自动回源 */
    public Map<String, Object> detail(Long activityId) {
        if (!activityBloomFilter.mightContain(activityId)) {
            throw new BizException("活动不存在");
        }
        ActivityCacheVO cached = cacheClient.getWithLogicExpire(
                ActivityCacheKeys.detail(activityId),
                ActivityCacheVO.class,
                activityLogicExpireSeconds,
                () -> loadFromDb(activityId));
        if (cached == null) {
            throw new BizException("活动不存在");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", cached.id());
        result.put("title", cached.title());
        result.put("productId", cached.productId());
        result.put("productTitle", cached.productTitle());
        result.put("description", cached.description());
        result.put("flashPrice", cached.flashPrice());
        result.put("originPrice", cached.originPrice());
        result.put("coverColor", cached.coverColor());
        result.put("totalStock", cached.totalStock());
        result.put("limitPerUser", cached.limitPerUser());
        result.put("startTime", cached.startTime());
        result.put("endTime", cached.endTime());
        result.put("status", cached.status());
        // 剩余库存实时读 Redis（未预热时回退数据库），不放进缓存。
        // 注意回退值必须是数据库的 available_stock，不能拿缓存的 totalStock 顶：
        // 活动结束时库存 key 可能已不存在，用 totalStock 会把「已抢光 0/20」显示成「20/20」，
        // 与列表页（那边回退 available_stock）自相矛盾。传 null 让 currentStock 去查库。
        result.put("remainingStock", currentStock(cached.id(), null));
        result.put("serverTime", LocalDateTime.now().format(TIME_FORMAT));
        return result;
    }

    /** 抢购前校验用的活动信息（直接读缓存对象，避免重复组装 Map） */
    public ActivityCacheVO detailForSeckill(Long activityId) {
        if (!activityBloomFilter.mightContain(activityId)) {
            return null;
        }
        return cacheClient.getWithLogicExpire(
                ActivityCacheKeys.detail(activityId),
                ActivityCacheVO.class,
                activityLogicExpireSeconds,
                () -> loadFromDb(activityId));
    }

    /** 商家：我发布的活动 */
    public List<Map<String, Object>> myActivities() {
        Long merchantId = requireUserId();
        return activityMapper.selectList(Wrappers.<FlashActivity>lambdaQuery()
                        .eq(FlashActivity::getMerchantId, merchantId)
                        .orderByDesc(FlashActivity::getCreateTime))
                .stream().map(this::toListItem).toList();
    }

    /** 商家：创建活动（同时预热 Redis 库存） */
    @Transactional(rollbackFor = Exception.class)
    public Long create(Long productId, String title, Integer flashPrice, Integer totalStock,
                       Integer limitPerUser, LocalDateTime startTime, LocalDateTime endTime) {
        Long merchantId = requireUserId();
        Product product = productMapper.selectById(productId);
        if (product == null || !merchantId.equals(product.getMerchantId())) {
            throw new BizException(403, "只能给自己店铺的商品创建活动");
        }
        if (flashPrice >= product.getOriginPrice()) {
            throw new BizException("抢购价必须低于原价");
        }
        if (endTime.isBefore(startTime)) {
            throw new BizException("结束时间必须晚于开始时间");
        }
        // 当前版本每人限购固定 1 件（一人一单）。
        // 原因：订单表的唯一索引是 (user_id, activity_id)，它只允许同一用户在同一活动下有一条订单；
        // 如果放开 N>1，第 2 单会被唯一索引拦下，而抢购接口早已返回"抢到了"，
        // 用户会永远轮询不到订单、也拿不到失败提示 —— 这种"静默失败"比直接拒绝更难查。
        if (limitPerUser != null && limitPerUser > 1) {
            throw new BizException("当前版本每人限购 1 件（一人一单），请把限购数设为 1");
        }

        FlashActivity activity = new FlashActivity();
        activity.setProductId(productId);
        activity.setMerchantId(merchantId);
        activity.setTitle(title);
        activity.setFlashPrice(flashPrice);
        activity.setTotalStock(totalStock);
        activity.setAvailableStock(totalStock);
        activity.setLimitPerUser(1);
        activity.setStartTime(startTime);
        activity.setEndTime(endTime);
        activity.setStatus(FlashActivity.STATUS_ONLINE);
        activity.setVersion(0);
        activity.setCreateTime(LocalDateTime.now());
        activity.setUpdateTime(LocalDateTime.now());
        activityMapper.insert(activity);
        registerBloomAfterCommit(activity.getId());

        prepareStock(activity.getId());
        log.info("商家创建活动活动 id={}, 库存={}", activity.getId(), totalStock);
        return activity.getId();
    }

    /** 商家：修改活动（改库存/时间）→ 先更新数据库，再删缓存 + 重新预热库存 */
    @Transactional(rollbackFor = Exception.class)
    public void update(Long activityId, Integer totalStock, LocalDateTime startTime, LocalDateTime endTime) {
        Long merchantId = requireUserId();
        FlashActivity activity = activityMapper.selectById(activityId);
        if (activity == null || !merchantId.equals(activity.getMerchantId())) {
            throw new BizException(403, "无权修改该活动");
        }
        // ⚠️ 顺序很关键：必须【先用数据库里的原值】算出已售，再去覆盖 totalStock。
        // 之前我写成了先 setTotalStock(totalStock)、再算 sold，结果
        // sold 变成了"新总库存 − 原可用库存"，可用库存被算成原值不变 ——
        // 等于把"少掉的 20 件"当成没卖出去，直接超卖。
        int sold = activity.getTotalStock() - activity.getAvailableStock();
        if (totalStock < sold) {
            // 商家改小到比已售还少，是不合理操作：直接拒绝，别偷偷钳成 0 让他以为改成功了
            throw new BizException("新总库存（" + totalStock + "）不能小于已售出的 " + sold + " 件");
        }
        activity.setTotalStock(totalStock);
        // 已售是既成事实，不能被抹掉：可用库存 = 新总库存 − 已售
        activity.setAvailableStock(totalStock - sold);
        activity.setStartTime(startTime);
        activity.setEndTime(endTime);
        activity.setUpdateTime(LocalDateTime.now());
        activityMapper.updateById(activity);

        cacheEvictService.evictWithCompensation(ActivityCacheKeys.detail(activityId));
        // 用 resetStock 强制覆盖：预热带 10 秒 SETNX 互斥，商家 10 秒内连改两次的话第二次不会生效。
        // 注意用的是 resetStock 而不是 reset —— 后者会连"已购记录"一起清掉，
        // 那等于把别人已经抢到的记录抹掉、一人一单被绕过（只有压测清场才需要那个语义）
        stockService.resetStock(activityId, activity.getAvailableStock(), activity.getTotalStock());
    }

    /** 把库存写进 Redis（幂等：同一个活动只初始化一次，避免并发覆盖已扣减的库存） */
    public void prepareStock(Long activityId) {
        FlashActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            return;
        }
        stockService.ensurePrepared(activityId,
                () -> activity.getAvailableStock(),
                activity.getTotalStock());
    }

    /** 数据库侧的剩余库存（缓存预热用，避免拿到活动总库存） */
    public int currentDbStock(Long activityId) {
        FlashActivity activity = activityMapper.selectById(activityId);
        return activity == null ? 0 : activity.getAvailableStock();
    }

    /** 实时剩余库存：优先 Redis，未预热时回退数据库 */
    public int currentStock(Long activityId, Integer fallbackStock) {
        return stockService.currentStock(activityId,
                fallbackStock == null ? fallbackStock(activityId) : fallbackStock);
    }

    private int fallbackStock(Long activityId) {
        FlashActivity activity = activityMapper.selectById(activityId);
        return activity == null ? 0 : activity.getAvailableStock();
    }

    private ActivityCacheVO loadFromDb(Long activityId) {
        FlashActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            return null;
        }
        Product product = productMapper.selectById(activity.getProductId());
        return new ActivityCacheVO(
                activity.getId(),
                activity.getProductId(),
                activity.getMerchantId(),
                activity.getTitle(),
                product == null ? "" : product.getTitle(),
                product == null ? "" : product.getDescription(),
                activity.getFlashPrice(),
                product == null ? 0 : product.getOriginPrice(),
                product == null ? "#4f7cff" : product.getCoverColor(),
                activity.getTotalStock(),
                activity.getLimitPerUser(),
                activity.getStartTime().format(TIME_FORMAT),
                activity.getEndTime().format(TIME_FORMAT),
                activity.getStatus());
    }

    private Map<String, Object> toListItem(FlashActivity activity) {
        Product product = productMapper.selectById(activity.getProductId());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", activity.getId());
        item.put("title", activity.getTitle());
        item.put("productTitle", product == null ? "" : product.getTitle());
        item.put("flashPrice", activity.getFlashPrice());
        item.put("originPrice", product == null ? 0 : product.getOriginPrice());
        item.put("coverColor", product == null ? "#4f7cff" : product.getCoverColor());
        item.put("totalStock", activity.getTotalStock());
        item.put("remainingStock", currentStock(activity.getId(), activity.getAvailableStock()));
        item.put("limitPerUser", activity.getLimitPerUser());
        item.put("startTime", activity.getStartTime().format(TIME_FORMAT));
        item.put("endTime", activity.getEndTime().format(TIME_FORMAT));
        item.put("status", activity.getStatus());
        return item;
    }

    /** 事务提交后再注册，避免回滚活动残留在过滤器中，也避免并发读先看到未提交数据。 */
    private void registerBloomAfterCommit(Long activityId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            activityBloomFilter.register(activityId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                activityBloomFilter.register(activityId);
            }
        });
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
