package com.trademall.monitor.alert;

import java.util.Map;

/**
 * 一条告警规则，直接由 yml 绑定（{@code trademall.monitor.alert.rules}）。
 *
 * @param id              规则唯一标识，同时作为窗口基线与冷却时间的 key
 * @param level           告警等级
 * @param kind            判定量纲
 * @param meter           Micrometer meter 名
 * @param tags            分母过滤标签；为空 Map 表示不做标签过滤
 * @param numeratorTags   仅 {@link AlertMetricKind#ERROR_RATE} 使用；为 null 时取 {@code tags + {result: failure}}
 * @param threshold       阈值，判定一律用严格大于
 * @param windowSeconds   窗口长度（秒），仅用于文案
 * @param cooldownSeconds 同一规则两次告警之间的最小间隔（秒）
 * @param minSamples      最小样本数，样本不足时不判定
 * @param percentile      仅 {@link AlertMetricKind#PERCENTILE_MS} 使用，取值如 0.99；
 *                        yml 不写时为 null，<b>null 一律按 P99（0.99）处理</b>
 */
public record AlertRule(
        String id,
        AlertLevel level,
        AlertMetricKind kind,
        String meter,
        Map<String, String> tags,
        Map<String, String> numeratorTags,
        double threshold,
        int windowSeconds,
        int cooldownSeconds,
        int minSamples,
        Double percentile) {

    /** 未配置 {@code percentile} 时采用的默认分位。 */
    public static final double DEFAULT_PERCENTILE = 0.99d;

    public AlertRule {
        // yml 不写 tags 时绑定结果是 null，这里统一归一成空 Map，下游不必各自判空
        tags = tags == null ? Map.of() : Map.copyOf(tags);
    }

    /** 分母标签，永不返回 null。 */
    public Map<String, String> tagsOrEmpty() {
        return tags == null ? Map.of() : tags;
    }

    /** 规则使用的分位，未配置时按 P99；只有 {@link AlertMetricKind#PERCENTILE_MS} 会读它。 */
    public double percentileOrDefault() {
        return percentile == null ? DEFAULT_PERCENTILE : percentile;
    }
}
