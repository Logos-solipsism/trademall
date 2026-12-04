package com.trademall.modules.trade.stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 心跳调度器的两条底线：转发给注册表、自己出错不炸调度线程。
 *
 * <p>为什么单独钉「出错不炸」：{@code @Scheduled} 方法抛出异常时，Spring 只是记一条日志、
 * 下一轮照跑，看起来"没事"；但如果异常发生在遍历中途，后面的连接这一轮就没收到心跳 ——
 * 连着几次失败之后，被代理掐掉的恰恰是那些"总也轮不到"的连接。所以这里要求它自己不抛。
 */
class OrderStreamHeartbeatTest {

    @Test
    @DisplayName("tick 把心跳转给注册表（不在调度器里另写一套遍历）")
    void tickDelegatesToRegistry() {
        int[] calls = {0};
        OrderStreamRegistry registry = new OrderStreamRegistry() {
            @Override
            public int heartbeat() {
                calls[0]++;
                return 0;
            }
        };

        new OrderStreamHeartbeat(registry).tick();

        assertEquals(1, calls[0]);
    }

    @Test
    @DisplayName("注册表抛异常时 tick 自己吞掉：调度线程不能因为一次心跳失败就停下")
    void tickSwallowsExceptions() {
        OrderStreamRegistry exploding = new OrderStreamRegistry() {
            @Override
            public int heartbeat() {
                throw new IllegalStateException("遍历炸了");
            }

            @Override
            public int push(Long userId, Map<String, Object> payload) {
                throw new IllegalStateException("遍历炸了");
            }
        };

        assertDoesNotThrow(() -> new OrderStreamHeartbeat(exploding).tick());
    }
}
