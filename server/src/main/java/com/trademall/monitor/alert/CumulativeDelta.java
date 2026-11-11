package com.trademall.monitor.alert;

import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把 Micrometer 的累计值换算成"上一 tick 到本 tick"的窗口增量。
 *
 * <p>首次见到某个 key 时只建基线、返回 {@link OptionalDouble#empty()}——调用方据此跳过本轮判定。
 * 后值小于前值时（进程重启、meter 重置、计数器回绕）视为基线重建，增量为 0，绝不产出负数。
 */
public final class CumulativeDelta {

    private final Map<String, Double> baselines = new ConcurrentHashMap<>();

    /**
     * @param key        基线键（规则 id + 维度后缀）
     * @param cumulative 本次读到的累计值
     * @return 窗口增量；首次调用返回 empty
     */
    public OptionalDouble record(String key, double cumulative) {
        if (key == null) {
            return OptionalDouble.empty();
        }
        boolean[] first = new boolean[1];
        double[] delta = new double[1];
        baselines.compute(key, (k, previous) -> {
            if (previous == null) {
                first[0] = true;
                return cumulative;
            }
            double diff = cumulative - previous;
            delta[0] = diff < 0d ? 0d : diff;
            return cumulative;
        });
        return first[0] ? OptionalDouble.empty() : OptionalDouble.of(delta[0]);
    }

    /** 丢弃全部基线，下一次 record 重新当作首轮。 */
    public void reset() {
        baselines.clear();
    }
}
