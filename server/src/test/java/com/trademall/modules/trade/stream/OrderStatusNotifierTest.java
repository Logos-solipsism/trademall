package com.trademall.modules.trade.stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 推送的<b>时机</b>：只有事务提交之后才推，回滚一帧都不推。
 *
 * <p>为什么这条要用 {@link TransactionSynchronizationManager} 的真语义钉住，而不是"调用一下看看"：
 * 这个类是错误的成本最高的那种 —— 推送一旦提前到事务里，事务回滚时用户手机上就躺着
 * 一条「商家已发货」，而数据库里订单还是 {@code PAID}。这种不一致没有任何回收手段，
 * 消息已经送到浏览器了。所以这里直接把 Spring 的提交/回滚两条路径各走一遍。
 */
class OrderStatusNotifierTest {

    private static final Long USER = 1001L;
    private static final String ORDER_NO = "TR-20260101001";

    /** 记录每一次真正的推送：{userId, payload} */
    private final List<Pushed> pushed = new ArrayList<>();

    private final OrderStreamRegistry registry = new OrderStreamRegistry() {
        @Override
        public int push(Long userId, Map<String, Object> payload) {
            pushed.add(new Pushed(userId, payload));
            return 1;
        }
    };

    private final OrderStatusNotifier notifier = new OrderStatusNotifier(registry);

    @AfterEach
    void clearTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    /** 模拟一个活跃事务：Spring 在 @Transactional 方法里做的就是这两步 */
    private void beginTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
    }

    @Test
    @DisplayName("在事务里 notify：提交前<b>一帧都不推</b>，afterCommit 才推")
    void notificationWaitsForCommit() {
        beginTransaction();

        notifier.notify(ORDER_NO, USER, "SHIPPED");

        assertTrue(pushed.isEmpty(), "事务还没提交就推送，等于把可能回滚的状态提前告诉用户");

        // 事务提交：Spring 在提交成功后对每个登记项调用 afterCommit
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }

        assertEquals(1, pushed.size());
        assertEquals(USER, pushed.get(0).userId());
        assertEquals("order_status", pushed.get(0).payload().get("type"));
        assertEquals(ORDER_NO, pushed.get(0).payload().get("orderNo"));
        assertEquals("SHIPPED", pushed.get(0).payload().get("status"));
        assertNotNull(pushed.get(0).payload().get("ts"), "ts 是前端判断消息新鲜度的依据，不能缺");
    }

    @Test
    @DisplayName("事务回滚：afterCommit 不会被调用，用户收不到任何推送")
    void rolledBackTransactionNeverNotifies() {
        beginTransaction();

        notifier.notify(ORDER_NO, USER, "PAID");

        // 回滚路径：Spring 只调用 afterCompletion(STATUS_ROLLED_BACK)，永远不调用 afterCommit
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }

        assertTrue(pushed.isEmpty(), "回滚的订单绝不能推送：库里的状态和用户看到的状态必须一致");
    }

    @Test
    @DisplayName("没有事务上下文时直接推（发货这类单条条件 UPDATE 本身就自带原子性）")
    void notificationWithoutTransactionIsImmediate() {
        notifier.notify(ORDER_NO, USER, "SHIPPED");

        assertEquals(1, pushed.size(), "没有事务就不能把推送挂到一个永远不会 afterCommit 的同步器上");
        assertEquals("SHIPPED", pushed.get(0).payload().get("status"));
    }

    @Test
    @DisplayName("推送炸了也不能往外抛：事务已经提交，接口不能因为推不出去就报错")
    void pushFailureIsSwallowed() {
        OrderStreamRegistry exploding = new OrderStreamRegistry() {
            @Override
            public int push(Long userId, Map<String, Object> payload) {
                throw new IllegalStateException("注册表炸了");
            }
        };
        OrderStatusNotifier brokenNotifier = new OrderStatusNotifier(exploding);

        assertDoesNotThrow(() -> brokenNotifier.notify(ORDER_NO, USER, "PAID"));
    }

    @Test
    @DisplayName("afterCommit 里炸了也不能把异常带回提交链路")
    void pushFailureInAfterCommitIsSwallowed() {
        OrderStreamRegistry exploding = new OrderStreamRegistry() {
            @Override
            public int push(Long userId, Map<String, Object> payload) {
                throw new IllegalStateException("注册表炸了");
            }
        };
        OrderStatusNotifier brokenNotifier = new OrderStatusNotifier(exploding);
        beginTransaction();
        brokenNotifier.notify(ORDER_NO, USER, "PAID");

        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            assertDoesNotThrow(synchronization::afterCommit,
                    "afterCommit 抛异常会顺着提交链路冒到调用方：事务已提交、接口却 500");
        }
    }

    @Test
    @DisplayName("参数不全不推：宁可少一帧，也不要推一帧前端无法解释的数据")
    void incompleteArgumentsAreIgnored() {
        notifier.notify(null, USER, "PAID");
        notifier.notify(ORDER_NO, null, "PAID");
        notifier.notify(ORDER_NO, USER, null);

        assertTrue(pushed.isEmpty());
    }

    @Test
    @DisplayName("推给订单所有者，不是当前登录用户（商家发货时登录的是商家）")
    void pushesToOrderOwner() {
        notifier.notify(ORDER_NO, USER, "SHIPPED");

        assertEquals(USER, pushed.get(0).userId());
        assertFalse(pushed.get(0).payload().containsKey("userId"),
                "帧里不放 userId：连接本身已经按用户隔离，多带一个身份字段只是多一个泄露面");
    }

    private record Pushed(Long userId, Map<String, Object> payload) {
    }
}
