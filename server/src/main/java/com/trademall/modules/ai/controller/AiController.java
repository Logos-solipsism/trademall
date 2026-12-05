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
import com.trademall.modules.ai.vo.ChatAnswerVO;
import com.trademall.monitor.MetricsNames;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;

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

    /**
     * 同步对话：data 是 {@link ChatAnswerVO}（回答正文 + 引用来源）。
     *
     * <p>为什么从 {@code R<String>} 换成 {@code R<ChatAnswerVO>}：sources 的价值在于给用户看，
     * 只写日志等于做了个用户看不见的功能。详见 {@link ChatAnswerVO} 的注释。
     *
     * <p>降级路径也回同一个形状（answer=FALLBACK_ANSWER / sources=空列表）：
     * 前端只解析一种结构，不会出现"失败时字段突然消失"。
     */
    @SlidingWindowLimit(key = "ai_chat", windowSeconds = 60, maxRequests = 10,
            dimension = SlidingWindowLimit.Dimension.USER, message = "提问太快啦，休息一下再问")
    @PostMapping("/chat")
    public R<ChatAnswerVO> chat(@Valid @RequestBody ChatRequest request) {
        Long userId = UserContext.userId();
        String traceId = MDC.get(TraceUtil.MDC_KEY);
        // 总耗时与转发耗时各用一个 Sample：Sample 只能 stop 一次，两次 stop 就是两个样本，
        // 而它们同源（同一个 Micrometer Clock），所以差值（本层开销）有确定含义。
        Timer.Sample sample = aiMetrics.start();
        // 起点必须在 start() 之后取：start() 内部也要读一次时钟，若把起点放在它之前，
        // 那段 [startedNanos, sample.start] 就被算进 overhead、却不被算进 total，
        // 于是「转发 + 开销 <= 总耗时」这条恒等式只在高负载下才偶然成立。
        // 放在 start() 之后，两者共用同一个起点区间，分解结果恒等。
        long startedNanos = System.nanoTime();
        Timer.Sample forward = aiMetrics.startForward();
        try {
            AgentChatResponse response = agentChatClient.chat(
                    new AgentChatCommand(userId, request.sessionId(), request.message(), traceId));
            String answer = response == null ? null : response.answer();
            if (answer == null || answer.isBlank()) {
                aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_FAILURE);
                aiMetrics.recordFailure(sample);
                return R.ok(fallback());
            }
            // 停止信号只跟"下游往返"这一段绑定：token/工具名只是对返回体的解读，不属于转发
            aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_SUCCESS);
            aiMetrics.recordTokens(response.tokenInput(), response.tokenOutput(), response.tokenTotal());
            aiMetrics.recordToolCalls(toolNames(response.toolCalls()));
            aiMetrics.recordSuccess(sample);
            // 引用只跟着成功答案出去：降级路径上面已经返回，不会留下"答案没了却还有来源"的半截体
            return R.ok(new ChatAnswerVO(answer, sources(response)));
        } catch (Exception e) {
            aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_FAILURE);
            aiMetrics.recordFailure(sample);
            // 不回 500、不回栈：对外只暴露一句文案，细节进日志（带 traceId 才能和 Python 侧日志对上）
            log.error("AI 对话转发失败 traceId={}, userId={}, cause={}", traceId, userId, e.getMessage());
            return R.ok(fallback());
        }
    }

    /** 降级答案 + 空来源：任何失败路径都用这一个值，前端只有一种解析形状。 */
    private static ChatAnswerVO fallback() {
        return new ChatAnswerVO(FALLBACK_ANSWER, List.of());
    }

    /**
     * 把 Python 侧的 sources 映射成对外的 {@link ChatAnswerVO.Source}。
     *
     * <p>这里刻意<b>不做</b>两件事：不过滤、不重排。sources 已经是 Python 侧按工具返回
     * 顺序去重后的结果，Java 再"顺手整理"一次就多了一处可能与护栏判据分叉的地方。
     * 唯一做的是 null → 空列表（解析层已保证，这里只是防御）。
     */
    private static List<ChatAnswerVO.Source> sources(AgentChatResponse response) {
        if (response == null || response.sources() == null || response.sources().isEmpty()) {
            return List.of();
        }
        return response.sources().stream()
                .map(s -> new ChatAnswerVO.Source(s.productId(), s.title(), s.tool()))
                .toList();
    }


    /**
     * 流式对话：<b>浏览器 &lt;- SSE &lt;- 本控制器 &lt;- SSE &lt;- Python</b>。
     *
     * <p>为什么单独开一个端点而不是给 {@code /chat} 加参数：两条路径的<b>响应形状</b>不同
     * （一个是 JSON 信封，一个是 SSE 事件流），一个方法只能有一个 produces。分成两个端点后，
     * 老的 {@code /chat} 契约<b>一个字节都没变</b>，前端可以选择性升级。
     *
     * <p><b>为什么用 SseEmitter 而不是直接返回 Flux</b>：项目其余部分是同步 MVC，
     * 为一条链路引 WebFlux 要换线程模型。SseEmitter 是 MVC 自带的流式出口，够用且不引入新依赖。
     *
     * <p><b>线程模型</b>：下游读是阻塞 IO（HttpURLConnection），所以放到单独的线程里跑，
     * 不能让 Tomcat 的请求线程去等——那样和同步路径没区别，只是换了个返回类型。
     *
     * <p><b>降级</b>：与同步路径同一口径——失败也<b>不</b>返回错误码，而是推一条
     * {@code error} 事件再结束，前端已经收到的字不会消失。
     */
    @SlidingWindowLimit(key = "ai_chat", windowSeconds = 60, maxRequests = 10,
            dimension = SlidingWindowLimit.Dimension.USER, message = "提问太快啦，休息一下再问")
    @PostMapping("/chat/stream")
    public SseEmitter chatStream(@Valid @RequestBody ChatRequest request) {
        Long userId = UserContext.userId();
        String traceId = MDC.get(TraceUtil.MDC_KEY);
        // 0L = 不设整体超时：流式下由「分片空闲超时」界定（见 AgentChatClient#chatStream），
        // 设一个整体超时会把长答案中途掐断。
        SseEmitter emitter = new SseEmitter(0L);
        // 与同步路径同口径：总耗时 + 转发耗时各一个 Sample，起点都在这里。
        Timer.Sample sample = aiMetrics.start();
        // 起点必须在 start() 之后取：start() 内部也要读一次时钟，若把起点放在它之前，
        // 那段 [startedNanos, sample.start] 就被算进 overhead、却不被算进 total，
        // 于是「转发 + 开销 <= 总耗时」这条恒等式只在高负载下才偶然成立。
        // 放在 start() 之后，两者共用同一个起点区间，分解结果恒等。
        long startedNanos = System.nanoTime();
        Timer.Sample forward = aiMetrics.startForward();

        // 单线程跑阻塞读：不能让 Tomcat 请求线程在这儿等，否则流式只是换了个返回类型。
        Thread worker = new Thread(() -> {
            try {
                agentChatClient.chatStream(
                        new AgentChatCommand(userId, request.sessionId(), request.message(), traceId),
                        text -> send(emitter, "delta", Map.of("text", text)),
                        response -> {
                            // 流式的"转发耗时"止于 done 帧：它证明回答完整且下游已收口，
                            // 与同步路径"chat() 返回"是同义的边界。
                            aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_SUCCESS);
                            // 埋点口径与同步路径一致：token 与工具调用都要记，
                            // 否则监控上"流式用了多少 token / 调了几次工具"没有答案。
                            if (response != null) {
                                aiMetrics.recordTokens(response.tokenInput(), response.tokenOutput(), response.tokenTotal());
                                aiMetrics.recordToolCalls(toolNames(response.toolCalls()));
                            }
                            Map<String, Object> done = new LinkedHashMap<>();
                            if (response != null && response.sessionId() != null) {
                                done.put("session_id", response.sessionId());
                            }
                            // sources 只加在 done 帧末尾：delta 帧的既有结构一个字节都不动。
                            // 与 Python 侧一致——一帧只该有一件事，来源属于"这条流的完整账"。
                            done.put("sources", sources(response));
                            send(emitter, "done", done);
                            aiMetrics.recordSuccess(sample);
                            emitter.complete();
                        });
            } catch (Exception e) {
                aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_FAILURE);
                aiMetrics.recordFailure(sample);
                // 与同步路径同口径：细节进日志，对外只给一句可读文案
                log.error("AI 流式对话失败 traceId={}, userId={}, cause={}", traceId, userId, e.getMessage());
                send(emitter, "error", Map.of("message", FALLBACK_ANSWER));
                emitter.complete();
            }
        }, "ai-chat-stream-" + userId);
        worker.setDaemon(true);
        // 客户端断开（关页面 / 点停止）时让读线程也尽快退出，而不是继续往死连接里写
        emitter.onCompletion(worker::interrupt);
        emitter.onTimeout(worker::interrupt);
        worker.start();
        return emitter;
    }

    /** 往 SseEmitter 推一帧；客户端已断开时 send 会抛，这里吞掉并让调用方结束。 */
    private void send(SseEmitter emitter, String type, Map<String, Object> data) {
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", type);
            frame.putAll(data);
            emitter.send(SseEmitter.event().data(frame, MediaType.APPLICATION_JSON));
        } catch (Exception ignored) {
            // 断开是正常场景（用户关页面），不是错误：不记 error、不重试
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
        // 起点必须在 start() 之后取：start() 内部也要读一次时钟，若把起点放在它之前，
        // 那段 [startedNanos, sample.start] 就被算进 overhead、却不被算进 total，
        // 于是「转发 + 开销 <= 总耗时」这条恒等式只在高负载下才偶然成立。
        // 放在 start() 之后，两者共用同一个起点区间，分解结果恒等。
        long startedNanos = System.nanoTime();
        Timer.Sample forward = aiMetrics.startForward();
        try {
            AgentSearchResponse response = agentSearchClient.search(new AgentSearchCommand(
                    userId, request.query(), request.topK() == null ? DEFAULT_TOP_K : request.topK(), traceId));
            if (response == null || response.hits() == null) {
                aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_FAILURE);
                aiMetrics.recordFailure(sample);
                log.error("AI 搜索结果为空 traceId={}, userId={}, query={}", traceId, userId, request.query());
                return R.fail(503, SEARCH_FALLBACK_MESSAGE);
            }
            aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_SUCCESS);
            aiMetrics.recordSuccess(sample);
            return R.ok(response.hits());
        } catch (Exception e) {
            aiMetrics.recordForward(forward, startedNanos, MetricsNames.RESULT_FAILURE);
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