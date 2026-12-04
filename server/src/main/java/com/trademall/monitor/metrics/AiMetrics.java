package com.trademall.monitor.metrics;

import com.trademall.monitor.MetricsNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * AI 侧业务指标：对话耗时、token 消耗、工具调用次数。
 * 埋点只做"累加"，不在这里做阈值判断——判定归告警引擎。
 */
@Component
public class AiMetrics {

    private static final String UNKNOWN = "unknown";

    private final MeterRegistry registry;

    public AiMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public Timer.Sample start() {
        return Timer.start(registry);
    }

    /**
     * 转发阶段（Java -&gt; Python 往返）的计时起点。
     *
     * <p><b>复用 {@link #start()} 的同一套 Timer.Sample，不另起一套计时机制</b>：
     * 一个 Sample 只能 stop 一次，所以两个阶段各起一个 Sample，但两者都来自 Micrometer
     * 的同一个 Clock（实现就是 System.nanoTime()），因而与下面的 startedNanos 同一时间轴。
     */
    public Timer.Sample startForward() {
        return start();
    }

    /**
     * 收口转发阶段：Sample 停到 {@link MetricsNames#AI_FORWARD}，本层自身开销记到
     * {@link MetricsNames#AI_OVERHEAD}。
     *
     * <p>为什么要多记一个开销：真要被回答的问题是"这段时间花在谁身上"。
     * 只有总耗时一个数字时，"Python 慢"和"Java 自己慢"（鉴权、限流、序列化）分不开；
     * 两个 meter 一起看就能直接归因，且不依赖任何采样或追踪系统。
     *
     * <p><b>为什么参数是"起点时刻"而不是"总耗时"</b>：Sample 是在<b>这里</b>才 stop 的，
     * 若由调用方在停表之前算好 totalNanos 传进来，算出的开销恒为负数——因为在这个方法内部
     * 又花掉了一段真实时间。传入起点后，两段计时都在同一时刻（这个方法里）取差分，
     * 得到的是"总 = 转发 + 开销"的干净分解。
     *
     * @param forward      转发阶段的 Sample（{@link #startForward()} 的返回值）；null 时直接返回
     * @param startedNanos 控制器方法开始时的 System.nanoTime()
     * @param result       与总耗时同一个 result 标签值
     */
    public void recordForward(Timer.Sample forward, long startedNanos, String result) {
        if (forward == null) {
            return;
        }
        long forwardNanos = forward.stop(Timer.builder(MetricsNames.AI_FORWARD)
                .tag(MetricsNames.TAG_RESULT, result)
                .register(registry));
        // 同一时刻取总耗时：与上面那一行共享几乎相同的 now，分解才不会出现负值
        long overheadNanos = System.nanoTime() - startedNanos - forwardNanos;
        if (overheadNanos >= 0L) {
            // 负数只可能来自两次采样之间的时钟抖动：宁可不记，也不往看板里灌负值
            Timer.builder(MetricsNames.AI_OVERHEAD)
                    .tag(MetricsNames.TAG_RESULT, result)
                    .register(registry)
                    .record(overheadNanos, TimeUnit.NANOSECONDS);
        }
    }

    public void recordSuccess(Timer.Sample sample) {
        stop(sample, MetricsNames.RESULT_SUCCESS);
    }

    public void recordFailure(Timer.Sample sample) {
        stop(sample, MetricsNames.RESULT_FAILURE);
    }

    /**
     * 登记 input/output/total 三个维度的增量。
     * total 为空时用 input+output 兜底（部分 OpenAI 兼容服务不返回 total）。
     */
    public void recordTokens(Integer input, Integer output, Integer total) {
        if (input == null && output == null && total == null) {
            return;
        }
        Long inputValue = toLong(input);
        Long outputValue = toLong(output);
        Long totalValue = toLong(total);
        if (totalValue == null) {
            totalValue = (inputValue == null ? 0L : inputValue) + (outputValue == null ? 0L : outputValue);
        }
        incrementTokens(MetricsNames.TOKEN_INPUT, inputValue);
        incrementTokens(MetricsNames.TOKEN_OUTPUT, outputValue);
        incrementTokens(MetricsNames.TOKEN_TOTAL, totalValue);
    }

    /** 按工具名逐条累加调用次数；工具名为空时记到 {@code unknown}，避免丢样本。 */
    public void recordToolCalls(List<String> toolNames) {
        if (toolNames == null || toolNames.isEmpty()) {
            return;
        }
        for (String tool : toolNames) {
            Counter.builder(MetricsNames.AI_TOOL_CALLS)
                    .tag(MetricsNames.TAG_TOOL, isBlank(tool) ? UNKNOWN : tool)
                    .register(registry)
                    .increment();
        }
    }

    /**
     * 按信号类型累加隐式反馈条数。
     *
     * <p>不在这里做阈值判断（那是告警引擎的事），只保证"看板上问得出每种信号各有多少条"——
     * 比例才是判断"用户到底哪不满意"的入口，单条日志只能看个例。
     *
     * @param signalType 见 {@code ImplicitFeedbackSignal.TYPES}；为空归到 {@code unknown}，避免丢样本
     */
    public void recordImplicitFeedback(String signalType) {
        Counter.builder(MetricsNames.AI_IMPLICIT_FEEDBACK)
                .tag(MetricsNames.TAG_SIGNAL, isBlank(signalType) ? UNKNOWN : signalType)
                .register(registry)
                .increment();
    }

    private void stop(Timer.Sample sample, String result) {
        if (sample == null) {
            return;
        }
        sample.stop(Timer.builder(MetricsNames.AI_CHAT)
                .tag(MetricsNames.TAG_RESULT, result)
                .register(registry));
    }

    private void incrementTokens(String type, Long amount) {
        if (amount == null || amount <= 0L) {
            return;
        }
        Counter.builder(MetricsNames.AI_TOKENS)
                .tag(MetricsNames.TAG_TYPE, type)
                .register(registry)
                .increment(amount);
    }

    private static Long toLong(Integer value) {
        return value == null ? null : value.longValue();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
