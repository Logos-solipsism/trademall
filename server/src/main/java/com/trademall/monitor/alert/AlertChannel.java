package com.trademall.monitor.alert;

/** 告警出口。实现方必须自己吞掉发送异常，渠道故障不得影响业务线程。 */
public interface AlertChannel {

    /** 渠道名，用于日志与排障。 */
    String name();

    void send(AlertEvent event);
}
