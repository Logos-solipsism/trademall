package com.trademall.monitor.alert;

/**
 * 纯函数判定器：只根据一条规则与一个窗口快照给出结论，不依赖 Spring，也不读写任何状态。
 *
 * <p>窗口快照的字段约定（三个量纲共用同一个 record，按约定复用字段而不是为每种量纲各开一个）：
 * <ul>
 *   <li>{@link AlertMetricKind#COUNT}：{@code count} = 窗口内增量计数；{@code totalTimeMillis}/{@code maxMillis} 不参与判定。</li>
 *   <li>{@link AlertMetricKind#AVG_LATENCY_MS}：{@code count} = 窗口内请求数，{@code totalTimeMillis} = 窗口内累计耗时，
 *       平均值 = {@code totalTimeMillis / count}。</li>
 *   <li>{@link AlertMetricKind#ERROR_RATE}：{@code count} = 窗口内<b>总样本数</b>，
 *       {@code totalTimeMillis} 这里被复用为<b>失败计数</b>，错误率 = {@code totalTimeMillis / count}。</li>
 *   <li>{@link AlertMetricKind#PERCENTILE_MS}：{@code count} = 累计样本数（只用于 minSamples 门槛），
 *       {@code maxMillis} 承载<b>百分位耗时</b>（毫秒），{@code totalTimeMillis} 不参与判定。
 *       这个量纲的观测值不是窗口增量，而是进程累计快照里的百分位。</li>
 * </ul>
 * 判定一律用严格大于：恰好等于阈值不触发。
 */
public final class AlertRuleEvaluator {

    private AlertRuleEvaluator() {
    }

    /**
     * 窗口快照。
     *
     * <p>{@code maxMillis} 原先「仅用于文案」；自 {@link AlertMetricKind#PERCENTILE_MS} 起，它承载
     * <b>百分位耗时（毫秒）</b>并被判定直接读取。其余量纲仍不读它。
     */
    public record WindowSnapshot(double count, double totalTimeMillis, double maxMillis) {
    }

    /** 是否越过阈值。样本不足（含 0 样本）一律不触发。 */
    public static boolean breaches(AlertRule rule, WindowSnapshot window) {
        if (rule == null || rule.kind() == null || window == null) {
            return false;
        }
        switch (rule.kind()) {
            case ERROR_RATE: {
                if (window.count() == 0 || window.count() < rule.minSamples()) {
                    return false;
                }
                return observedValue(rule, window) > rule.threshold();
            }
            case COUNT:
                return window.count() >= rule.minSamples() && window.count() > rule.threshold();
            case AVG_LATENCY_MS: {
                if (window.count() == 0 || window.count() < rule.minSamples()) {
                    return false;
                }
                return observedValue(rule, window) > rule.threshold();
            }
            case PERCENTILE_MS: {
                if (window.count() == 0 || window.count() < rule.minSamples()) {
                    return false;
                }
                return observedValue(rule, window) > rule.threshold();
            }
            default:
                return false;
        }
    }

    /** 当前观测值：错误率 / 平均耗时 / 计数 / 百分位耗时。空窗口返回 0。 */
    public static double observedValue(AlertRule rule, WindowSnapshot window) {
        if (rule == null || rule.kind() == null || window == null || window.count() == 0) {
            return 0d;
        }
        switch (rule.kind()) {
            case ERROR_RATE:
            case AVG_LATENCY_MS:
                return window.totalTimeMillis() / window.count();
            case COUNT:
                return window.count();
            case PERCENTILE_MS:
                return window.maxMillis();
            default:
                return 0d;
        }
    }
}
