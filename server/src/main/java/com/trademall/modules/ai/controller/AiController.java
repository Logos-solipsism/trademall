package com.trademall.modules.ai.controller;

import com.trademall.common.context.UserContext;
import com.trademall.common.limiter.SlidingWindowLimit;
import com.trademall.common.result.R;
import com.trademall.common.trace.TraceUtil;
import com.trademall.modules.ai.client.AgentChatClient;
import com.trademall.modules.ai.client.AgentChatCommand;
import com.trademall.modules.ai.client.AgentChatResponse;
import com.trademall.modules.ai.client.AgentSearchClient;
import com.trademall.modules.ai.client.AgentSearchCommand;
import com.trademall.modules.ai.client.AgentSearchResponse;
import com.trademall.monitor.metrics.AiMetrics;
import io.micrometer.core.instrument.Timer;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
 *
 * <p>{@code /search} 走同一条"浏览器 -> Java -> Python"的链路，但降级口径不同：搜索失败
 * <b>绝不</b>返回空列表，而是 {@code R.fail(503, ...)}——空列表的含义是"没有匹配的商品"，
 * 拿它冒充失败等于对调用方说假话：前端会画出"没找到"，用户以为目录里真的没有。
 */
@Slf4j
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiController {

    /** 降级文案：任何失败路径都回它，前端始终能展示。 */
    public static final String FALLBACK_ANSWER = "助手暂时不可用，请稍后再试。";

    /** 搜索降级文案：失败回 503 带这句，绝不回空列表（空列表是"没有匹配"，不是"坏了"）。 */
    public static final String SEARCH_FALLBACK_MESSAGE = "搜索服务暂时不可用，请稍后再试。";

    /** 默认 topK：与 Python 侧 /search 的默认值一致，前端不传时不会因为 null 被 422。 */
    public static final int DEFAULT_TOP_K = 10;

    private final AgentChatClient agentChatClient;

    private final AgentSearchClient agentSearchClient;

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

    /**
     * 商品搜索：浏览器 -> 本控制器 -> Python {@code /search}（目录查询 + 内存打分）。
     *
     * <p>搜索比对话轻，额度和读超时都更严：单用户 60 秒 30 次，下游读超时 5s（见 {@code AgentSearchClient}）。
     *
     * <p>失败语义：任何异常、以及下游 {@code data} 为 null / {@code hits} 为 null，统一回
     * {@code R.fail(503)}，<b>不回空列表</b>。空列表是业务结论（"没有匹配"），
     * 服务故障不是业务结论；把两者混为一谈，前端就没法区分"该换关键词"和"该稍后重试"。
     */
    @SlidingWindowLimit(key = "ai_search", windowSeconds = 60, maxRequests = 30,
            dimension = SlidingWindowLimit.Dimension.USER, message = "搜索太频繁啦，慢一点")
    @PostMapping("/search")
    public R<List<AgentSearchResponse.Hit>> search(@Valid @RequestBody SearchRequest request) {
        Long userId = UserContext.userId();
        String traceId = MDC.get(TraceUtil.MDC_KEY);
        Timer.Sample sample = aiMetrics.start();
        try {
            AgentSearchResponse response = agentSearchClient.search(new AgentSearchCommand(
                    userId, request.query(), request.topK() == null ? DEFAULT_TOP_K : request.topK(), traceId));
            if (response == null || response.hits() == null) {
                aiMetrics.recordFailure(sample);
                log.error("AI 搜索结果为空 traceId={}, userId={}, query={}", traceId, userId, request.query());
                return R.fail(503, SEARCH_FALLBACK_MESSAGE);
            }
            aiMetrics.recordSuccess(sample);
            return R.ok(response.hits());
        } catch (Exception e) {
            aiMetrics.recordFailure(sample);
            // 不回 500、不回栈：对外只暴露一句文案，细节进日志（带 traceId 才能和 Python 侧日志对上）
            log.error("AI 搜索转发失败 traceId={}, userId={}, query={}, cause={}",
                    traceId, userId, request.query(), e.getMessage());
            return R.fail(503, SEARCH_FALLBACK_MESSAGE);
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

    /**
     * 请求体：query 长度上限 200 与 Python 侧对齐，topK 缺省 10、范围 1..50（{@code top_k}）。
     * 上限 50 是给下游留的余量——一次搜索回几百条既撑爆响应体，也没人往下翻。
     */
    public record SearchRequest(@NotBlank @Size(max = 200) String query,
                                @Min(1) @Max(50) Integer topK) {
    }
}