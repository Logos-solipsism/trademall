package com.trademall.monitor.alert;

/** 规则可用的量纲。 */
public enum AlertMetricKind {
    /** 失败占比，需要分子/分母两套标签。 */
    ERROR_RATE,
    /** 计数型增量（如死信条数）。 */
    COUNT,
    /** 窗口内平均耗时（毫秒）。 */
    AVG_LATENCY_MS,
    /**
     * 百分位耗时（毫秒），默认 P99。
     *
     * <p>读的是 Micrometer 定时器<b>进程累计快照里的百分位</b>，<b>不是窗口增量</b>：百分位不可做差
     * （两次快照的 P99 相减没有意义），所以这个量纲不参与基线减法，直接读当前快照值。
     * 快照由客户端时间窗维护（默认约 2 分钟环形窗口），且必须先配置
     * {@code management.metrics.distribution.percentiles} 才会产生数据。
     */
    PERCENTILE_MS
}
