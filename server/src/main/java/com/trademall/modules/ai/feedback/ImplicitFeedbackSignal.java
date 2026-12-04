package com.trademall.modules.ai.feedback;

import java.util.Set;

/**
 * 一条<b>隐式</b>反馈信号：由用户行为反推出的"这条回答没满足我"，不是用户显式点踩。
 *
 * <p>为什么要有它：用户不会主动点踩，但行为会说话。重新生成、中途掐断、扫一眼就走、
 * 复制出来大改——每一种都指向不同的问题（答非所问 / 太慢 / 没用 / 内容不对），
 * 所以 signalType 必须有区分度，不能糊成一条"不满意"。
 *
 * <p>字段一律由调用方显式给出，<b>userId 不在这里</b>：它只能取服务端上下文
 * （{@code UserContext}），请求体里传 userId 等于让客户端自己认领别人的样本。
 */
public record ImplicitFeedbackSignal(
        /** 被反馈的那次对话请求的 traceId（前端从响应的 X-Trace-Id 头拿到），用于和 Java/Python 日志对齐 */
        String traceId,
        /** 对话会话 id */
        String sessionId,
        /** 信号类型，取值见下面四个常量 */
        String signalType,
        /** 信号发生时刻（epoch 毫秒），缺省由服务端补 */
        long ts,
        /** 信号发生时这条回答已经生成的字数（中断/快速关闭时最有意义） */
        Integer answerChars,
        /** 从发问到信号发生的毫秒数 */
        Long elapsedMs,
        /** 首字延迟（毫秒），没等到首字就是 null——它把"太慢"和"答得不好"分开 */
        Long firstTokenMs,
        /** 细分原因（user_stop / new_message / page_hide / unmount ...），便于排查 */
        String detail) {

    /** ① 对同一条回答点「重新生成」：上一次白答了 */
    public static final String REGENERATED = "regenerated";

    /** ② 流式过程中被掐断（点停止 / 发新消息 / 关页面）：太慢或已经看出跑偏 */
    public static final String INTERRUPTED = "interrupted";

    /** ③ 首字到达后极短时间内离开：答案没被读完就已经被判了死刑 */
    public static final String QUICK_CLOSE = "quick_close";

    /** ④ 把回答复制走再大改后重发：最强的负反馈，说明方向对但内容不对 */
    public static final String REWRITE = "rewrite";

    /** 允许的取值集合：与前端 emitSignal 的取值一一对应，落库/告警都按它归一 */
    public static final Set<String> TYPES = Set.of(REGENERATED, INTERRUPTED, QUICK_CLOSE, REWRITE);
}
