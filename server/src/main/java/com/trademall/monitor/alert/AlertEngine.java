package com.trademall.monitor.alert;

import com.trademall.monitor.MetricsNames;
import com.trademall.monitor.config.MonitorProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.search.Search;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;

/**
 * 阈值告警引擎。
 *
 * <p>每个 tick 读 Micrometer 的<b>累计</b>值，与上一 tick 的基线做差得到窗口增量，再交给
 * {@link AlertRuleEvaluator} 判定。首次 tick 只建基线不判定——否则会把进程启动至今的历史量误当成
 * "这一窗口"的量。
 *
 * <p>例外是 {@link AlertMetricKind#PERCENTILE_MS}：百分位<b>不可做差</b>（两次快照的 P99 相减没有意义），
 * 所以这一路不参与基线减法，直接读每个 timer 当前快照的百分位。代价是它反映的是 Micrometer 客户端
 * 时间窗（默认约 2 分钟环形窗口）内的情况，而不是规则里写的 {@code window-seconds}。
 */
@Component
public class AlertEngine {

    private static final Logger log = LoggerFactory.getLogger(AlertEngine.class);
    private static final String DEFAULT_NUMERATOR_TAG = MetricsNames.TAG_RESULT;

    private final MeterRegistry registry;
    private final MonitorProperties properties;
    private final List<AlertChannel> channels;
    private final CumulativeDelta delta = new CumulativeDelta();
    private final Map<String, Instant> lastAlertAt = new LinkedHashMap<>();

    public AlertEngine(MeterRegistry registry, MonitorProperties properties, List<AlertChannel> channels) {
        this.registry = registry;
        this.properties = properties;
        this.channels = channels == null ? List.of() : channels;
    }

    @Scheduled(fixedDelayString = "${trademall.monitor.alert.check-interval-millis:30000}")
    public void tick() {
        if (properties == null || !properties.isEnabled()) {
            return;
        }
        List<AlertRule> rules = properties.getAlert().getRules();
        if (rules == null || rules.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        for (AlertRule rule : rules) {
            try {
                evaluate(rule, now);
            } catch (RuntimeException e) {
                // 单条规则读表失败不能拖垮整轮：其余规则照常判定
                log.warn("ALERT rule evaluation failed ruleId={} error={}", rule == null ? null : rule.id(), e.toString());
            }
        }
    }

    private void evaluate(AlertRule rule, Instant now) {
        if (rule == null || rule.id() == null || rule.meter() == null || rule.kind() == null) {
            return;
        }
        AlertRuleEvaluator.WindowSnapshot window;
        if (rule.kind() == AlertMetricKind.PERCENTILE_MS) {
            window = percentileWindow(rule);
            if (window == null) {
                // fail-safe：没有任何 timer 暴露百分位（未配 publishPercentiles），无从判定，宁可不报
                log.debug("ALERT percentile unavailable, skip ruleId={} meter={}", rule.id(), rule.meter());
                return;
            }
        } else {
            OptionalDouble countDelta;
            OptionalDouble auxDelta;
            if (rule.kind() == AlertMetricKind.COUNT) {
                countDelta = delta.record(rule.id() + "|count", sumCounters(rule.meter(), rule.tagsOrEmpty()));
                auxDelta = OptionalDouble.of(0d);
            } else if (rule.kind() == AlertMetricKind.AVG_LATENCY_MS) {
                countDelta = delta.record(rule.id() + "|count", sumTimerCount(rule.meter(), rule.tagsOrEmpty()));
                auxDelta = delta.record(rule.id() + "|time", sumTimerTime(rule.meter(), rule.tagsOrEmpty()));
            } else {
                countDelta = delta.record(rule.id() + "|count", sumTimerCount(rule.meter(), rule.tagsOrEmpty()));
                auxDelta = delta.record(rule.id() + "|failure", sumTimerCount(rule.meter(), numeratorTags(rule)));
            }
            if (countDelta.isEmpty() || auxDelta.isEmpty()) {
                // 该规则首次出现：本轮只建基线
                return;
            }
            window = new AlertRuleEvaluator.WindowSnapshot(countDelta.getAsDouble(), auxDelta.getAsDouble(), 0d);
        }
        if (!AlertRuleEvaluator.breaches(rule, window)) {
            return;
        }
        if (!cooldownElapsed(rule, now)) {
            return;
        }
        dispatch(rule, window, now);
    }

    /**
     * 百分位快照：{@code count} 取匹配标签的全部 timer 的累计计数之和（只用于 minSamples 门槛），
     * 观测值取这些 timer 各自快照里目标分位的<b>最大值</b>（一次 tick 会匹配到多个 uri 的 timer，
     * 取最坏的那个）。
     *
     * @return 匹配到的 timer 都没有百分位数据时返回 null，调用方据此跳过本轮
     */
    private AlertRuleEvaluator.WindowSnapshot percentileWindow(AlertRule rule) {
        double percentile = rule.percentileOrDefault();
        double count = 0d;
        double worstMillis = Double.NaN;
        for (Timer timer : find(rule.meter(), rule.tagsOrEmpty()).timers()) {
            count += timer.count();
            ValueAtPercentile matched = atPercentile(timer, percentile);
            if (matched == null) {
                continue;
            }
            double millis = matched.value(TimeUnit.MILLISECONDS);
            if (Double.isNaN(worstMillis) || millis > worstMillis) {
                worstMillis = millis;
            }
        }
        if (Double.isNaN(worstMillis)) {
            return null;
        }
        return new AlertRuleEvaluator.WindowSnapshot(count, 0d, worstMillis);
    }

    /** 从 timer 当前快照里取目标分位；该 timer 未发布这个分位时返回 null。 */
    private ValueAtPercentile atPercentile(Timer timer, double percentile) {
        for (ValueAtPercentile value : timer.takeSnapshot().percentileValues()) {
            if (Math.abs(value.percentile() - percentile) < 1e-9) {
                return value;
            }
        }
        return null;
    }

    private void dispatch(AlertRule rule, AlertRuleEvaluator.WindowSnapshot window, Instant now) {
        lastAlertAt.put(rule.id(), now);
        double observed = AlertRuleEvaluator.observedValue(rule, window);
        AlertEvent event = new AlertEvent(
                rule.id(),
                rule.level(),
                rule.kind() + " " + rule.meter(),
                buildDetail(rule, window),
                observed,
                rule.threshold(),
                now);
        for (AlertChannel channel : channels) {
            if (channel instanceof ActiveChannel active && !active.isActive()) {
                continue;
            }
            try {
                channel.send(event);
            } catch (RuntimeException e) {
                // 渠道自行吞异常，这里兜底一层：一个渠道炸了不影响后续渠道
                log.warn("ALERT channel dispatch failed channel={} ruleId={} error={}",
                        channel.name(), rule.id(), e.toString());
            }
        }
    }

    private String buildDetail(AlertRule rule, AlertRuleEvaluator.WindowSnapshot window) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("window=").append(rule.windowSeconds()).append('s')
                .append(" samples=").append((long) window.count());
        if (rule.kind() == AlertMetricKind.ERROR_RATE) {
            sb.append(" failures=").append((long) window.totalTimeMillis());
        } else if (rule.kind() == AlertMetricKind.AVG_LATENCY_MS) {
            sb.append(" totalMillis=").append((long) window.totalTimeMillis());
        } else if (rule.kind() == AlertMetricKind.PERCENTILE_MS) {
            sb.append(" p").append(Math.round(rule.percentileOrDefault() * 100))
                    .append("=").append((long) window.maxMillis()).append("ms(客户端时间窗快照)");
        }
        if (rule.tagsOrEmpty().isEmpty() == false) {
            sb.append(" tags=").append(rule.tagsOrEmpty());
        }
        return sb.toString();
    }

    private boolean cooldownElapsed(AlertRule rule, Instant now) {
        Instant last = lastAlertAt.get(rule.id());
        if (last == null) {
            return true;
        }
        long elapsedMillis = now.toEpochMilli() - last.toEpochMilli();
        return elapsedMillis >= rule.cooldownSeconds() * 1000L;
    }

    /** 分子标签：未显式配置时取 {@code tags + {result: failure}}。 */
    static Map<String, String> numeratorTags(AlertRule rule) {
        Map<String, String> numerator = rule.numeratorTags();
        if (numerator != null) {
            return numerator;
        }
        Map<String, String> merged = new LinkedHashMap<>(rule.tagsOrEmpty());
        merged.put(DEFAULT_NUMERATOR_TAG, MetricsNames.RESULT_FAILURE);
        return merged;
    }

    private double sumTimerCount(String meter, Map<String, String> tags) {
        double sum = 0d;
        for (Timer timer : find(meter, tags).timers()) {
            sum += timer.count();
        }
        return sum;
    }

    private double sumTimerTime(String meter, Map<String, String> tags) {
        double sum = 0d;
        for (Timer timer : find(meter, tags).timers()) {
            sum += timer.totalTime(TimeUnit.MILLISECONDS);
        }
        return sum;
    }

    private double sumCounters(String meter, Map<String, String> tags) {
        double sum = 0d;
        for (Counter counter : find(meter, tags).counters()) {
            sum += counter.count();
        }
        return sum;
    }

    private Search find(String meter, Map<String, String> tags) {
        Search search = registry.find(meter);
        if (tags != null && !tags.isEmpty()) {
            List<String> flat = new ArrayList<>(tags.size() * 2);
            tags.forEach((k, v) -> {
                flat.add(k);
                flat.add(v);
            });
            search = search.tags(flat.toArray(new String[0]));
        }
        return search;
    }
}
