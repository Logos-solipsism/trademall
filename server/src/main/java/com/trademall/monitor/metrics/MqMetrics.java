package com.trademall.monitor.metrics;

import com.trademall.monitor.MetricsNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/** MQ 侧业务指标：消费耗时/结果、死信条数。埋点失败不能影响消费、重试或死信处理。 */
@Component
public class MqMetrics {

    private static final String UNKNOWN = "unknown";

    private final MeterRegistry registry;

    public MqMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public Timer.Sample start() {
        try {
            return Timer.start(registry);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 记录一次消费结果。
     *
     * @param result {@link MetricsNames#RESULT_SUCCESS} / {@link MetricsNames#RESULT_FAILURE} / {@link MetricsNames#RESULT_SKIPPED}
     */
    public void recordConsume(Timer.Sample sample, String topic, String group, String result) {
        if (sample == null) {
            return;
        }
        try {
            sample.stop(Timer.builder(MetricsNames.MQ_CONSUME)
                    .tag(MetricsNames.TAG_TOPIC, orUnknown(topic))
                    .tag(MetricsNames.TAG_GROUP, orUnknown(group))
                    .tag(MetricsNames.TAG_RESULT, orUnknown(result))
                    .register(registry));
        } catch (RuntimeException ignored) {
        }
    }

    public void recordDlq(String topic) {
        try {
            Counter.builder(MetricsNames.MQ_DLQ)
                    .tag(MetricsNames.TAG_TOPIC, orUnknown(topic))
                    .register(registry)
                    .increment();
        } catch (RuntimeException ignored) {
        }
    }

    private static String orUnknown(String value) {
        return value == null || value.isBlank() ? UNKNOWN : value;
    }
}
