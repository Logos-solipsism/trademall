package com.trademall.monitor.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 兜底渠道：永远注册，把告警打成一行结构化 warn 日志。 */
@Component
public class LogAlertChannel implements AlertChannel {

    private static final Logger log = LoggerFactory.getLogger(LogAlertChannel.class);

    @Override
    public String name() {
        return "log";
    }

    @Override
    public void send(AlertEvent event) {
        if (event == null) {
            return;
        }
        log.warn("ALERT level={} ruleId={} observed={} threshold={} at={} title={} detail={}",
                event.level(), event.ruleId(), event.observed(), event.threshold(),
                event.occurredAt(), event.title(), event.detail());
    }
}
