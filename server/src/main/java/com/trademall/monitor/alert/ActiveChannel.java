package com.trademall.monitor.alert;

/**
 * 可自述"当前是否真的启用"的渠道。引擎只对 active 的渠道分发，避免配置为空时
 * 还去构造请求（渠道侧不做无用功）。
 */
public interface ActiveChannel {

    boolean isActive();
}
