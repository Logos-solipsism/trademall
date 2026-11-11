package com.trademall.monitor.metrics;

import com.trademall.monitor.MetricsNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.List;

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
