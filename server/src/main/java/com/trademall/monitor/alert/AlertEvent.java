package com.trademall.monitor.alert;

import java.time.Instant;

/** 一次命中告警的事实快照，交给 {@link AlertChannel} 分发。 */
public record AlertEvent(
        String ruleId,
        AlertLevel level,
        String title,
        String detail,
        double observed,
        double threshold,
        Instant occurredAt) {
}
