package com.trademall.modules.trade.stream;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 订单状态推送的连接注册表：{@code userId -> List<SseEmitter>}，一个用户可开多个标签页。
 *
 * <p><b>为什么是 SSE 而不是 WebSocket</b>：
 * <ol>
 *   <li>项目里 {@code AiController#chatStream} 已经在用 {@link SseEmitter}，是同一套 MVC 异步出口，
 *       <b>不引新依赖</b>；WebSocket 要额外引 {@code spring-boot-starter-websocket}，
 *       而本工程的验收命令是 {@code mvn -o}（离线构建），加依赖直接失败；</li>
 *   <li>这个场景是<b>单向</b>推送（服务端 → 浏览器），WebSocket 的全双工能力用不上，
 *       多出来的握手、心跳帧、连接状态机全是净成本；</li>
 *   <li>SSE 自带断线重连语义（浏览器 {@code EventSource} 原生支持），WebSocket 重连要自己写。</li>
 * </ol>
 * 前端没有用 {@code EventSource} 而是 {@code fetch + ReadableStream}，原因见 {@code web/src/api.js}
 * 里 {@code streamOrderStatus} 的注释：{@code EventSource} 不能带 {@code Authorization} 头。
 *
 * <p><b>已知边界（不是 bug，是这批不做）</b>：注册表在<b>进程内存</b>里。多实例部署时，
 * A 实例推的消息到不了连在 B 实例上的用户 —— 用户能不能收到取决于他连到了哪台机器。
 * 正确做法是接 Redis Pub/Sub 或 MQ 广播：每次状态变更往一个 topic 发，
 * 每个实例订阅后只推给<b>自己</b>注册表里的连接。本批不做，因为那要先引入一套广播中间件语义
 * （消息去重、订阅断线重连、实例上下线），而当前部署就是单实例。
 * 换句话说：单机能用，扩容前必须先补这一层，<b>不要以为它能跨实例</b>。
 *
 * <p><b>连接泄漏是这里最大的坑</b>，也是这个类存在的主要理由：一个没被注销的 emitter 会一直留在表里，
 * 之后每一次推送都要为它走一遍 send（抛 IOException）、记一条日志，账号在线越久越慢。
 * 所以三件事一起做：
 * <ol>
 *   <li>{@code onCompletion} / {@code onTimeout} / {@code onError} <b>三个回调都注销</b> ——
 *       只挂 onCompletion 的话，超时与推送异常这两条路径留下的就是死连接；</li>
 *   <li>注销后列表<b>为空就把 key 整个移除</b> —— 留着空列表，{@link #size()} 与迭代都会随在线用户数单调增长；</li>
 *   <li>{@link #push} 里单条连接失败<b>静默移除那一条</b>，绝不因为一条死连接中断整轮推送：
 *       一个用户的两个标签页里关掉一个，另一个必须照常收到。</li>
 * </ol>
 *
 * <p>并发：{@link ConcurrentHashMap} + {@link CopyOnWriteArrayList}。
 * 前者保证「注册/注销/推送」看见的是同一份映射，后者让「推送遍历」不必加锁 ——
 * 推送频率远高于注册频率，读多写少的场景正是 COW 的适用面（注册时复制一次数组的代价可以忽略）。
 * 注意：<b>不要在遍历时改列表</b>，{@link #push} 因此先收集失败项，遍历结束后再删。
 */
@Slf4j
@Component
public class OrderStreamRegistry {

    /**
     * 心跳间隔（毫秒）：25 秒推一帧 SSE 注释帧 {@code :ping}。
     *
     * <p>为什么需要心跳：连接长时间没有字节流动时，中间的 Nginx / 负载均衡 / 云厂商 SLB
     * 会按「空闲超时」把它当死连接掐掉（常见阈值 30s~60s），而两端都以为连接还在，
     * 表现就是「页面开着，但再也收不到推送」。25 秒 < 常见的 30 秒阈值，留了一点抖动余量。
     *
     * <p>为什么用注释帧（{@code :} 开头）而不是 data 帧：注释帧在 SSE 规范里被客户端<b>忽略</b>，
     * 前端不需要为心跳写任何分支，它只负责让链路上有字节流过。
     */
    public static final long HEARTBEAT_MILLIS = 25_000L;

    /**
     * 连接的最大存活时间：0 = 不设上限。
     *
     * <p>不设上限是有意的：订单状态变更可能发生在任何时刻（商家半夜发货），
     * 给连接设一个「到点必断」的硬超时只会让用户在看订单的时候被踢下线。
     * 真正的回收交给心跳与三个回调 —— 连接断了会被立刻发现，而不是等到某个超时。
     */
    private static final long CONNECTION_TIMEOUT_MILLIS = 0L;

    private final Map<Long, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();

    /** 心跳帧序号：只用于日志与测试可观测，业务上无意义 */
    private final AtomicLong heartbeatTicks = new AtomicLong();

    /**
     * 为一个用户建立一条长连接并登记。
     *
     * <p>登记与三个注销回调在<b>同一个方法里</b>成对出现，而不是让调用方自己记得挂回调：
     * 「注册了但忘了注销」是这类代码唯一难查的错误，把它收敛到一个方法里就只剩一处可能写错。
     *
     * @param userId 只能来自 {@code UserContext}，永远不是请求参数
     */
    public SseEmitter register(Long userId) {
        if (userId == null) {
            // 拦截器已经把匿名请求挡在外面；这里再挡一次是为了不让 null key 进注册表
            // （ConcurrentHashMap 会直接 NPE，而那句异常信息跟业务毫无关系）
            throw new IllegalArgumentException("userId 不能为空");
        }
        SseEmitter emitter = newEmitter();
        // 三个回调都要挂：客户端正常关页面走 onCompletion，代理/网络断开走 onError，
        // 服务端自己 complete 也走 onCompletion。少挂一个就等于留了一条不会自愈的死连接
        emitter.onCompletion(() -> unregister(userId, emitter));
        emitter.onTimeout(() -> unregister(userId, emitter));
        emitter.onError(e -> unregister(userId, emitter));
        CopyOnWriteArrayList<SseEmitter> list = emitters.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        // 建立后先推一帧 connected：前端靠它确认「这条流真的通了」，
        // 否则用户看到的是一个没有任何反馈的空白长连接，分不清是后端没推还是自己没连上
        sendQuietly(emitter, frame("connected"));
        // 用刚才那个 list 的 size 而不是重新 get(userId)：并发下这一刻 key 可能刚被别的线程移除，
        // 重新 get 会拿到 null 并在日志语句里 NPE —— 一条日志不该能把连接建立搞崩
        log.info("订单状态推送连接已建立 userId={}, 当前连接数={}", userId, list.size());
        return emitter;
    }

    /**
     * 连接工厂：抽成一个方法只为了让测试能换上"会按需抛 IOException"的替身。
     *
     * <p>换成构造参数或 setter 都会把测试的关注点漏进生产 API；
     * 一个 protected 的工厂方法既不影响调用方，也让并发/失败隔离这些行为能在真实回调下被验证，
     * 而不是靠 mock 出 SseEmitter 再假设它的生命周期与真的一致。
     */
    protected SseEmitter newEmitter() {
        return new SseEmitter(CONNECTION_TIMEOUT_MILLIS);
    }

    /**
     * 注销一条连接；该用户的列表空了就把 key 一起删掉。
     *
     * <p>幂等：onCompletion / onError / onTimeout 在真实环境里可能都触发（浏览器断开时先 error 后 completion），
     * 重复注销必须是无害的 —— 所以用 {@code remove} 的返回值判断，而不是「先 contains 再 remove」。
     */
    public void unregister(Long userId, SseEmitter emitter) {
        if (userId == null || emitter == null) {
            return;
        }
        List<SseEmitter> list = emitters.get(userId);
        if (list == null) {
            return;
        }
        list.remove(emitter);
        if (list.isEmpty()) {
            // 用 remove(key, value) 而不是无条件 remove(key)：并发下另一个线程可能刚为这个用户
            // 注册了一条新连接，无条件删除会把那条刚建好的连接连列表一起丢掉（于是它永远收不到推送）。
            // remove(key, value) 只在「映射仍然是这个空列表」时才删，等价于一次 CAS
            emitters.remove(userId, list);
        }
        log.debug("订单状态推送连接已注销 userId={}, 剩余连接数={}", userId, list.size());
    }

    /**
     * 把一帧推给某个用户的<b>全部</b>连接，单条失败不影响其余连接。
     *
     * <p>失败处理是这里的核心：客户端关掉页面之后，服务端直到下一次 write 才会知道连接已死。
     * 若把 send 的 IOException 往外抛，一次推送就会在末尾中断，后面那些还活着的连接
     * （同一个用户的其他标签页、以及调用方后续要推的下一个用户）全被跳过。
     * 所以这里是逐条 try/catch，失败的<b>静默移除</b>：日志用 debug，因为用户关页面是正常场景，
     * 不是错误；记 error 会让日志里全是无意义的堆栈。
     *
     * @return 真正推成功的连接数，供调用方与测试断言（不参与业务判断）
     */
    public int push(Long userId, Map<String, Object> payload) {
        if (userId == null) {
            return 0;
        }
        List<SseEmitter> list = emitters.get(userId);
        if (list == null || list.isEmpty()) {
            // 用户没开推送页面：这不是错误，订单该付照付
            return 0;
        }
        int delivered = 0;
        for (SseEmitter emitter : list) {
            if (sendQuietly(emitter, payload)) {
                delivered++;
            } else {
                // 遍历期间不能改 COW 列表的结构（会拿到旧快照，白改），所以就地注销：
                // unregister 内部是 remove + 空判断，对 COW 来说是安全的（COW 的 remove 自己会复制数组）
                unregister(userId, emitter);
            }
        }
        return delivered;
    }

    /**
     * 给<b>全部</b>在线连接推一帧心跳注释。
     *
     * <p>由 {@code OrderStreamHeartbeat} 定时调用。这里同样逐条 try/catch：
     * 某条连接写失败只说明它已经死了，移除即可，不能让一次心跳失败把整轮心跳打断。
     *
     * @return 本轮心跳涉及的连接数
     */
    public int heartbeat() {
        long tick = heartbeatTicks.incrementAndGet();
        int touched = 0;
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : emitters.entrySet()) {
            Long userId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                touched++;
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (Exception e) {
                    // 断开的连接在这一刻被识别并回收：这正是心跳的第二个作用
                    log.debug("心跳写入失败，回收该连接 userId={}, tick={}", userId, tick);
                    unregister(userId, emitter);
                }
            }
        }
        return touched;
    }

    /** 当前登记在册的连接总数（跨用户）：只给测试与排障用，不参与业务判断 */
    public int size() {
        int total = 0;
        for (List<SseEmitter> list : emitters.values()) {
            total += list.size();
        }
        return total;
    }

    /** 某个用户当前的连接数；0 表示这个 key 已经从注册表里移除 */
    public int sizeOf(Long userId) {
        List<SseEmitter> list = emitters.get(userId);
        return list == null ? 0 : list.size();
    }

    /** 注册表里还有没有这个用户的 key：专门用来钉「最后一个连接注销后 key 被移除」 */
    public boolean hasUser(Long userId) {
        return emitters.containsKey(userId);
    }

    /** 清空：只给测试与进程内重置用（生产代码没有调用点） */
    public void clear() {
        emitters.clear();
    }

    /**
     * 推一帧并吞掉异常。
     *
     * @return true = 推成功；false = 客户端已断开
     */
    private boolean sendQuietly(SseEmitter emitter, Map<String, Object> payload) {
        try {
            emitter.send(SseEmitter.event().data(payload, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException e) {
            // IOException：socket 已断；IllegalStateException：连接已被 complete/timeout 收口，
            // 两种都等价于「这条连接不能用了」，调用方据此移除
            return false;
        }
    }

    /** 统一的帧形状：{@code {"type":...}} 开头，其余字段由调用方追加 */
    private Map<String, Object> frame(String type) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        return payload;
    }
}
