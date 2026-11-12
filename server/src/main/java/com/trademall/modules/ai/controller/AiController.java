package com.trademall.modules.ai.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.limiter.SlidingWindowLimit;
import com.trademall.common.result.R;
import com.trademall.common.trace.TraceUtil;
import com.trademall.modules.ai.client.AgentChatClient;
import com.trademall.modules.ai.client.AgentChatCommand;
import com.trademall.modules.ai.client.AgentChatResponse;
import com.trademall.monitor.metrics.AiMetrics;
import io.micrometer.core.instrument.Timer;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 浏览器侧 AI 对话入口。
 *
 * <p>链路是 浏览器 -> 本控制器 -> Python Agent(:8010) -> 大模型。这里只做四件事：鉴权（JWT 拦截器）、
 * 限流、签发内部票据与埋点，<b>不调模型</b>。
 *
 * <p>降级口径：Python 挂了 / 超时 / 回包为空，一律回 {@link #FALLBACK_ANSWER} 而不是 500。
 * 前端拿到字符串就能直接渲染，聊天框不会因为后端一次抖动变成一篇报错栈。
 */
@Slf4j
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiController {

    /** 降级文案：任何失败路径都回它，前端始终能展示。 */
    public static final String FALLBACK_ANSWER = "助手暂时不可用，请稍后再试。";

    private final AgentChatClient agentChatClient;

    private final AiMetrics aiMetrics;

    @SlidingWindowLimit(key = "ai_chat", windowSeconds = 60, maxRequests = 10,
            dimension = SlidingWindowLimit.Dimension.USER, message = "提问太快啦，休息一下再问")
    @PostMapping("/chat")
    public R<String> chat(@Valid @RequestBody ChatRequest request) {
        Long userId = UserContext.userId();
        String traceId = MDC.get(TraceUtil.MDC_KEY);
        Timer.Sample sample = aiMetrics.start();
        try {
            AgentChatResponse response = agentChatClient.chat(
                    new AgentChatCommand(userId, request.sessionId(), request.message(), traceId));
            String answer = response == null ? null : response.answer();
            if (answer == null || answer.isBlank()) {
                aiMetrics.recordFailure(sample);
                return R.ok(FALLBACK_ANSWER);
            }
            aiMetrics.recordTokens(response.tokenInput(), response.tokenOutput(), response.tokenTotal());
            aiMetrics.recordToolCalls(toolNames(response.toolCalls()));
            aiMetrics.recordSuccess(sample);
            return R.ok(answer);
        } catch (Exception e) {
            aiMetrics.recordFailure(sample);
            // 不回 500、不回栈：对外只暴露一句文案，细节进日志（带 traceId 才能和 Python 侧日志对上）
            log.error("AI 对话转发失败 traceId={}, userId={}, cause={}", traceId, userId, e.getMessage());
            return R.ok(FALLBACK_ANSWER);
        }
    }

    private static List<String> toolNames(List<AgentChatResponse.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return List.of();
        }
        return toolCalls.stream().map(AgentChatResponse.ToolCall::name).toList();
    }

    /** 请求体：sessionId 可空（首轮由 Python 生成并回传），message 长度与 Python 侧 1..2000 对齐。 */
    public record ChatRequest(@NotBlank @Size(max = 2000) String message, String sessionId) {
    }
}
