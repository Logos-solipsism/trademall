package com.trademall.modules.ai.feedback;

import com.trademall.common.context.UserContext;
import com.trademall.monitor.metrics.AiMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 隐式反馈信号的落地：<b>结构化日志 + 指标计数</b>，不落库。
 *
 * <p>为什么落日志而不是建表：信号是"发现问题样本"的原料，不参与任何业务判断。
 * 建一张表就要有清理策略、索引、迁移，而它的读取方式只有一种——按 signalType + 时间捞几条样本看。
 * 结构化单行日志正好满足这个用法（grep 得到样本，看板得到比例），成本近乎为零。
 *
 * <p><b>吞异常是设计，不是偷懒</b>：埋点属于旁路，任何失败都不能反向影响聊天主链路。
 * 这里兜住一切 Throwable-to-Exception，连指标组件挂了都只是少一个计数。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ImplicitFeedbackService {

    private final AiMetrics aiMetrics;

    /**
     * 记一条信号。**永不抛异常**。
     *
     * @param signal 已通过字段校验的信号；null 直接忽略
     */
    public void record(ImplicitFeedbackSignal signal) {
        if (signal == null) {
            return;
        }
        try {
            // userId 取服务端上下文：请求体里没有、也不该有这个字段
            log.info("AI 隐式反馈 signalType={}, chatTraceId={}, userId={}, sessionId={}, ts={}, "
                            + "answerChars={}, elapsedMs={}, firstTokenMs={}, detail={}",
                    signal.signalType(), signal.traceId(), UserContext.userId(), signal.sessionId(),
                    signal.ts(), signal.answerChars(), signal.elapsedMs(), signal.firstTokenMs(),
                    signal.detail());
            aiMetrics.recordImplicitFeedback(signal.signalType());
        } catch (Exception e) {
            // 旁路失败不外溢：日志/指标各自挂了都不该让上报返回错误，更不该影响聊天
            log.warn("AI 隐式反馈落地失败(已忽略) signalType={}, cause={}", signal.signalType(), e.getMessage());
        }
    }
}
