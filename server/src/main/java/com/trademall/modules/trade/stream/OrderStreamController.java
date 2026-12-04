package com.trademall.modules.trade.stream;

import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 订单状态实时推送端点（SSE）。
 *
 * <p>为什么单独一个控制器：{@link com.trademall.modules.order.controller.OrderController}
 * 的返回体是 JSON 信封 {@code R<T>}，而这个端点的响应是 {@code text/event-stream} 长连接。
 * 一个方法只能有一个 {@code produces}，两条路径分开之后，
 * 老的 {@code /api/order/**} 契约一个字节都没变。
 *
 * <p>路径 {@code /api/order/stream} 与 {@code GET /api/order/{orderNo}} 不冲突：
 * Spring 的路径匹配里<b>字面量优先于模板变量</b>，{@code /stream} 永远命中这里。
 *
 * <p>鉴权仍走 {@code AuthInterceptor}（{@code /api/**} 全拦）：用户身份只能来自
 * {@code UserContext}，这个端点<b>不接受任何 userId 参数</b> —— 能指定 userId 就等于能订阅别人的订单。
 */
@Tag(name = "订单状态推送")
@RestController
@RequestMapping("/api/order")
@RequiredArgsConstructor
public class OrderStreamController {

    private final OrderStreamRegistry registry;

    /**
     * 订阅自己的订单状态变更。
     *
     * <p>连接建立后立刻推一帧 {@code {"type":"connected"}}：前端据此确认这条流真的通了。
     * 之后只有三帧：{@code order_status}（订单变更）、{@code :ping} 注释帧（每 25 秒一次心跳）。
     */
    @Operation(summary = "订阅订单状态变更（SSE 长连接，只推自己的订单）",
            description = "先推 {type:connected}，之后每次状态变更推 {type:order_status,orderNo,status,ts}；每 25 秒一帧 :ping 心跳")
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        Long userId = UserContext.userId();
        if (userId == null) {
            // 拦截器已经把匿名请求挡住了；这里是第二道闸：让"没有身份就绝不建长连接"成为本方法自己的保证
            throw new BizException(401, "未登录或登录已过期");
        }
        return registry.register(userId);
    }
}
