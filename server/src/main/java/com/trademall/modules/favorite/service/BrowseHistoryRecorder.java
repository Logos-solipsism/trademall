package com.trademall.modules.favorite.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 浏览足迹的<b>异步落库</b>：商品详情接口调它记一笔，但绝不等待它完成。
 *
 * <p><b>为什么必须异步</b>：足迹是附带产物，商品详情是主链路。同步写会让每一次详情页访问
 * 多一次数据库往返（详情本身已经是一次 selectById，足迹再插一条就是它的两倍），
 * 而这个数字只影响「我的足迹」这个没人天天看的页面。用主链路的延迟换它，账算不过来。
 *
 * <p><b>为什么不直接 {@code @Async}</b>：那需要 {@code @EnableAsync} 与一个可配置的执行器，
 * 而 Spring 默认的 {@code SimpleAsyncTaskExecutor} 是<b>每任务一个线程、无上限</b> ——
 * 详情页被打热时它会瞬间拉起几千个线程，把足迹的延后成本变成一次真实的故障。
 * 这与 {@code RedisCacheClient} 里的重建线程池是同一类问题，也用同一类解法：
 * 有界队列 + 固定上限 + 显式拒绝。
 *
 * <p><b>队列满了怎么办：丢掉这次足迹</b>（{@link ThreadPoolExecutor.AbortPolicy} 被调用方捕获）。
 * 反过来（CallerRunsPolicy）会让请求线程自己去做那次插入，等于把「异步」失效成「同步」，
 * 而且正好是在系统最忙的时候。丢一条足迹的代价是「这次浏览没进足迹」，
 * 阻塞详情页的代价是所有人打不开商品 —— 前者显然更轻。
 *
 * <p><b>线程上下文</b>：任务里<b>不碰 UserContext</b>。userId 在提交任务之前就已经取出来
 * 当参数传进来了（它是线程局部的，池里的线程看不到请求线程的那个值），
 * 这样也没有「复用线程残留上一个用户身份」的风险 —— 那会直接把 A 的足迹记到 B 头上。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BrowseHistoryRecorder {

    /** 队列容量：堆积超过这个数就丢 —— 足迹不值得为它排队 */
    private static final int QUEUE_CAPACITY = 500;

    private final FavoriteService favoriteService;

    private final ExecutorService pool = new ThreadPoolExecutor(
            2, 2,
            60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger();

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "browse-history-" + seq.incrementAndGet());
                    // 守护线程：应用关闭时不必等它把队列排完，足迹丢了就丢了
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.AbortPolicy());

    /**
     * 提交一条足迹。这个方法<b>不做任何阻塞操作</b>，可以安心放在详情接口的返回路径上。
     *
     * <p>任何失败都在这里吞掉：足迹的写入失败绝不能变成用户看到的 500。
     * 这与 AGENTS.md 第 8 条「埋点失败必须静默」是同一条原则 —— 附带数据不能拖垮主链路。
     *
     * @param userId    调用方在请求线程里用 {@code UserContext} 取好再传进来，池里的线程看不到 ThreadLocal
     * @param productId 被浏览的商品
     */
    public void record(Long userId, Long productId) {
        if (userId == null || productId == null) {
            return;
        }
        try {
            pool.submit(() -> favoriteService.recordBrowse(userId, productId));
        } catch (RejectedExecutionException rejected) {
            // 队列已满：放弃这次足迹。这里不能重试、不能降级成同步写 —— 降级成同步写
            // 正好会把压力还给那个已经忙不过来的请求线程
            log.debug("足迹队列已满，丢弃本次浏览 userId={}, productId={}", userId, productId);
        } catch (Exception e) {
            log.warn("提交足迹任务失败（不影响商品详情） userId={}, productId={}, cause={}",
                    userId, productId, e.getMessage());
        }
    }
}
