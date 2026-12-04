package com.trademall.modules.ai.feedback;

import com.trademall.common.limiter.SlidingWindowLimit;
import com.trademall.common.result.R;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 隐式反馈上报入口：{@code POST /api/ai/feedback/implicit}。
 *
 * <p><b>为什么单独一个控制器</b>：{@link com.trademall.modules.ai.controller.AiController}
 * 承载 {@code /chat} 与 {@code /chat/stream} 两条既有契约，本需求的红线是"既有契约一个字节都不许动"。
 * 埋点是个新旁路，塞进老控制器只会让它的依赖表变长、让老测试被迫改构造参数——分开就没有这个风险。
 *
 * <p><b>为什么极轻量</b>：这条接口在用户关页面时也会被调用（前端用 keepalive 发），
 * 任何"顺手查个库/查个缓存"都会把埋点变成主链路的负担。这里只做：限流 → 字段校验 → 交给
 * {@link ImplicitFeedbackService} 打一行日志 + 计一个数。
 *
 * <p><b>失败静默</b>：即便落地环节抛异常，也照样回 {@code code=0}。上报方（前端）是 fire-and-forget，
 * 给它一个 500 除了污染错误监控没有任何用处。
 */
@Slf4j
@RestController
@RequestMapping("/api/ai/feedback")
@RequiredArgsConstructor
public class ImplicitFeedbackController {

    /** 单用户 60 秒最多 60 条：一次对话最多产出 2 条信号（中断 + 快速关闭只会二选一），
     *  正常用户远远用不到；这条限流的真实用途是挡住前端埋点写错导致的死循环上报。 */
    public static final int FEEDBACK_MAX_PER_MINUTE = 60;

    private final ImplicitFeedbackService feedbackService;

    @SlidingWindowLimit(key = "ai_feedback", windowSeconds = 60, maxRequests = FEEDBACK_MAX_PER_MINUTE,
            dimension = SlidingWindowLimit.Dimension.USER, message = "反馈上报太频繁啦，先歇一会儿")
    @PostMapping("/implicit")
    public R<Void> implicit(@Valid @RequestBody ImplicitFeedbackRequest request) {
        try {
            feedbackService.record(new ImplicitFeedbackSignal(
                    request.traceId(),
                    request.sessionId(),
                    request.signalType(),
                    // ts 缺省用服务端时间：客户端时钟不可信，但"没给"比"给个假值"更常见，
                    // 这条样本没有必要因为一个字段缺失就丢掉。
                    request.ts() == null ? System.currentTimeMillis() : request.ts(),
                    request.answerChars(),
                    request.elapsedMs(),
                    request.firstTokenMs(),
                    request.detail()));
        } catch (Exception e) {
            // 兜底：service 内部已经吞过一次，这里再兜一次是为了保证"上报接口永不 500"
            log.warn("AI 隐式反馈上报异常(已忽略) signalType={}, cause={}",
                    request.signalType(), e.getMessage());
        }
        return R.ok();
    }

    /**
     * 上报请求体。所有数值都用 {@code @Min} 卡死下界：埋点里的负数没有任何解释空间，
     * 一定是前端算错了（例如负数耗时），放进来只会污染样本。
     *
     * <p>{@code ts} 允许缺省（服务端补 now）；{@code sessionId} / {@code signalType} 必填——
     * 没有会话 id 的样本无法回放到具体对话，没有类型的样本无法归类，两者都没有分析价值。
     */
    public record ImplicitFeedbackRequest(
            /** 被反馈的那次对话请求的 traceId（前端从 X-Trace-Id 响应头取） */
            @Size(max = 64) String traceId,
            @NotBlank @Size(max = 64) String sessionId,
            @NotBlank @Size(max = 32)
            @Pattern(regexp = "regenerated|interrupted|quick_close|rewrite",
                    message = "signalType 只能是 regenerated / interrupted / quick_close / rewrite")
            String signalType,
            /** 信号发生时刻（epoch 毫秒），缺省由服务端补 */
            @Min(0) Long ts,
            /** 信号发生时回答已生成的字数 */
            @Min(0) @Max(100_000) Integer answerChars,
            /** 从发问到信号发生的毫秒数 */
            @Min(0) Long elapsedMs,
            /** 首字延迟（毫秒） */
            @Min(0) Long firstTokenMs,
            /** 细分原因，例如 user_stop / new_message / page_hide */
            @Size(max = 64) String detail) {
    }
}
