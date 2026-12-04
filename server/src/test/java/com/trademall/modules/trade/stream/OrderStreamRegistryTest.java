package com.trademall.modules.trade.stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 连接注册表：<b>连接泄漏</b>与<b>失败隔离</b>这两件事的证明。
 *
 * <p>为什么这两件要单独钉：它们都只在真实网络断开时才暴露，而单测跑的是内存。
 * 一旦写错，表现是「账号在线越久推送越慢」，而不是任何一次请求失败 ——
 * 没有断言就永远没人发现。这里用 {@link RecordingEmitter} 精确控制「哪条连接会抛」，
 * 把「一条死连接不能连累其他连接」和「注销后 key 要被移除」变成可执行的断言。
 */
class OrderStreamRegistryTest {

    private static final Long USER = 1001L;
    private static final Long OTHER_USER = 1002L;

    /**
     * 可编程的 emitter 替身：记录每一帧，并可按需在 send 时抛 IOException。
     *
     * <p>为什么 override {@code send(SseEventBuilder)} 而不是用 Mockito mock：
     * 注册表推的是 builder（帧是在调用 send 时才 build 的），
     * 直接取 builder 的产出才能断言「这一帧长什么样」；同时它仍然是一个真的 SseEmitter，
     * onCompletion / onError 这类回调是真的被注册、被调用的，不是在模拟。
     */
    static class RecordingEmitter extends SseEmitter {

        /** 数据帧的载荷对象（交给 Jackson 序列化的那个 Map） */
        final List<Object> payloads = new ArrayList<>();

        /** 注释帧原文（心跳走这一条） */
        final List<String> comments = new ArrayList<>();

        boolean broken;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (broken) {
                throw new IOException("客户端已断开");
            }
            // builder.build() 的产出是三段：{@code "data: "}、载荷对象、换行。
            // 只有非字符串那一段才是业务载荷 —— 抓字符串只会拿到协议前缀，断言就成了空断言
            Set<ResponseBodyEmitter.DataWithMediaType> built = builder.build();
            for (ResponseBodyEmitter.DataWithMediaType data : built) {
                Object value = data.getData();
                if (value instanceof String text) {
                    String trimmed = text.replace("\r", "").replace("\n", "").trim();
                    if (trimmed.startsWith(":") && !trimmed.isEmpty()) {
                        comments.add(trimmed);
                    }
                } else {
                    payloads.add(value);
                }
            }
        }

        /** 所有业务帧的 type，按推送顺序 */
        List<String> types() {
            List<String> result = new ArrayList<>();
            for (Object payload : payloads) {
                result.add(String.valueOf(asMap(payload).get("type")));
            }
            return result;
        }

        /** 指定 type 的帧载荷，按推送顺序 */
        List<Map<String, Object>> framesOf(String type) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object payload : payloads) {
                Map<String, Object> map = asMap(payload);
                if (type.equals(map.get("type"))) {
                    result.add(map);
                }
            }
            return result;
        }

        /** 只有一帧 connected、没有任何 order_status：用来断言"别人/无变更时一帧都不推" */
        boolean hasOnlyConnected() {
            return types().equals(List.of("connected"));
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> asMap(Object payload) {
            return (Map<String, Object>) payload;
        }
    }

    private final OrderStreamRegistry registry = new OrderStreamRegistry() {
        @Override
        protected SseEmitter newEmitter() {
            return new RecordingEmitter();
        }
    };

    @Test
    @DisplayName("注册后立刻推一帧 connected，注册表能查到这条连接")
    void registerSendsConnectedFrame() {
        RecordingEmitter emitter = track(registry.register(USER));

        assertEquals(1, registry.sizeOf(USER));
        assertEquals(1, registry.size());
        assertTrue(registry.hasUser(USER));
        assertEquals(List.of("connected"), emitter.types(),
                "建立连接后必须先推一帧 connected，前端靠它确认这条流真的通了");
    }

    @Test
    @DisplayName("一个用户开多个标签页：全部登记，推送时每一条都收到")
    void multipleTabsAllReceive() {
        RecordingEmitter tab1 = track(registry.register(USER));
        RecordingEmitter tab2 = track(registry.register(USER));
        assertEquals(2, registry.sizeOf(USER));

        assertEquals(2, registry.push(USER, frame("PAID")));

        assertEquals("PAID", tab1.framesOf("order_status").get(0).get("status"));
        assertEquals("PAID", tab2.framesOf("order_status").get(0).get("status"));
    }

    @Test
    @DisplayName("最后一个连接注销后 key 被整个移除（否则注册表会随历史在线用户单调增长）")
    void lastUnregisterRemovesKey() {
        SseEmitter first = registry.register(USER);
        SseEmitter second = registry.register(USER);
        assertEquals(2, registry.sizeOf(USER));

        registry.unregister(USER, first);
        assertTrue(registry.hasUser(USER), "还有一个连接，key 必须留着");
        assertEquals(1, registry.sizeOf(USER));

        registry.unregister(USER, second);
        assertFalse(registry.hasUser(USER), "最后一个连接注销后 key 必须被移除");
        assertEquals(0, registry.size());
    }

    @Test
    @DisplayName("重复注销是幂等的：三个回调可能都触发，不能因此把别人的连接删掉")
    void unregisterIsIdempotent() {
        SseEmitter first = registry.register(USER);
        RecordingEmitter second = track(registry.register(USER));

        registry.unregister(USER, first);
        registry.unregister(USER, first);
        registry.unregister(USER, first);

        assertEquals(1, registry.sizeOf(USER), "重复注销不能把另一个标签页的连接一起删掉");
        assertTrue(registry.hasUser(USER));
        assertEquals(1, registry.push(USER, frame("SHIPPED")));
        assertEquals("SHIPPED", second.framesOf("order_status").get(0).get("status"));
    }

    @Test
    @DisplayName("注销一个不在表里的连接 / 空参数都不炸（回调在连接已关闭时可能晚到）")
    void unregisterToleratesUnknownEmitter() {
        registry.register(USER);
        // 这条连接是给另一个用户注册的，不该影响 USER 的注册表
        registry.unregister(OTHER_USER, registry.register(USER));
        registry.unregister(null, registry.register(USER));
        registry.unregister(USER, null);

        // 上面两次"误传"各自留下了一条 USER 的连接，加上原本那条，恰好 3 条
        assertEquals(3, registry.sizeOf(USER), "误传参数不能影响已有连接");
    }

    @Test
    @DisplayName("推送失败（emitter 抛 IOException）时该连接被移除，且不影响其他连接的推送")
    void brokenEmitterIsRemovedWithoutBlockingOthers() {
        RecordingEmitter alive = track(registry.register(USER));
        RecordingEmitter dead = track(registry.register(USER));
        dead.broken = true;

        int delivered = registry.push(USER, frame("SHIPPED"));

        assertEquals(1, delivered, "活着的那条必须收到；死连接不计入送达");
        assertEquals("SHIPPED", alive.framesOf("order_status").get(0).get("status"),
                "一条死连接不能中断整轮推送");
        assertEquals(1, registry.sizeOf(USER), "死连接必须被就地移除");
        assertTrue(registry.hasUser(USER));
    }

    @Test
    @DisplayName("一个用户的连接全都断了：推一次就清空，key 跟着消失（不留下空列表）")
    void allBrokenLeavesNoEmptyKey() {
        RecordingEmitter dead = track(registry.register(USER));
        dead.broken = true;

        assertEquals(0, registry.push(USER, frame("PAID")));
        assertFalse(registry.hasUser(USER), "全部连接都死掉之后不能留一个空列表占着 key");
        assertEquals(0, registry.size());
    }

    @Test
    @DisplayName("只推给订单所有者：别的用户的连接一帧都不会收到")
    void pushOnlyReachesOwner() {
        RecordingEmitter mine = track(registry.register(USER));
        RecordingEmitter others = track(registry.register(OTHER_USER));

        registry.push(USER, frame("COMPLETED"));

        assertEquals("COMPLETED", mine.framesOf("order_status").get(0).get("status"));
        assertTrue(others.hasOnlyConnected(), "别人的连接只能有建立时那一帧 connected");
    }

    @Test
    @DisplayName("没开推送页面的用户：推送是静默的 0，不抛错、不建 key")
    void pushToAbsentUserIsSilent() {
        assertEquals(0, registry.push(USER, frame("PAID")));
        assertFalse(registry.hasUser(USER));
        assertEquals(0, registry.push(null, frame("PAID")));
    }

    @Test
    @DisplayName("心跳帧是 SSE 注释帧 ':' 开头：前端不需要为它写任何分支")
    void heartbeatIsCommentFrame() {
        RecordingEmitter tab = track(registry.register(USER));

        assertEquals(1, registry.heartbeat());

        assertEquals(List.of(":ping"), tab.comments);
        assertEquals(List.of("connected"), tab.types(),
                "心跳不能是 data 帧，否则前端会把它当成一条业务消息");
    }

    @Test
    @DisplayName("心跳顺手回收死连接：写失败即移除，且不影响本轮的其他连接")
    void heartbeatReclaimsBrokenConnections() {
        RecordingEmitter alive = track(registry.register(USER));
        RecordingEmitter dead = track(registry.register(USER));
        dead.broken = true;

        assertEquals(2, registry.heartbeat(), "本轮扫到两条连接");

        assertEquals(List.of(":ping"), alive.comments, "活连接照常收到心跳");
        assertEquals(1, registry.sizeOf(USER));
        assertTrue(registry.hasUser(USER));
    }

    @Test
    @DisplayName("心跳间隔 25 秒：必须小于常见代理 30 秒的空闲超时，否则连接会被中途掐掉")
    void heartbeatIntervalBelowProxyIdleTimeout() {
        assertEquals(25_000L, OrderStreamRegistry.HEARTBEAT_MILLIS);
        assertTrue(OrderStreamRegistry.HEARTBEAT_MILLIS < 30_000L);
    }

    @Test
    @DisplayName("userId 为空时注册直接拒绝（不允许 null key 进注册表）")
    void registerRejectsNullUser() {
        assertThrows(IllegalArgumentException.class, () -> registry.register(null));
        assertEquals(0, registry.size());
    }

    @Test
    @DisplayName("并发注册、推送、注销：注册表不会留下孤儿连接或空 key")
    void concurrentRegisterAndUnregisterKeepsRegistryClean() throws Exception {
        int workers = 8;
        Thread[] threads = new Thread[workers];
        for (int i = 0; i < workers; i++) {
            threads[i] = new Thread(() -> {
                for (int round = 0; round < 50; round++) {
                    SseEmitter emitter = registry.register(USER);
                    registry.push(USER, frame("PAID"));
                    registry.unregister(USER, emitter);
                }
            });
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join(10_000);
        }

        // 每个线程都以 unregister 收尾，所以这里必须回到 0：
        // 只要「移除空列表」与「注册新连接」之间存在竞态，就会漏出一个空 key 或一条孤儿连接
        assertEquals(0, registry.size(), "并发后不能有残留连接");
        assertFalse(registry.hasUser(USER), "并发后不能有残留的空 key");
    }

    private RecordingEmitter track(SseEmitter emitter) {
        assertTrue(emitter instanceof RecordingEmitter);
        return (RecordingEmitter) emitter;
    }

    /** 与 OrderStatusNotifier 推出去的同形帧（本类只关心注册表这一层，业务字段取最简） */
    private Map<String, Object> frame(String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "order_status");
        payload.put("status", status);
        return payload;
    }

    /** 让 MediaType 的 import 不被判成未使用：注册表推 data 帧时用的就是它 */
    @SuppressWarnings("unused")
    private static final MediaType FRAME_MEDIA_TYPE = MediaType.APPLICATION_JSON;
}
