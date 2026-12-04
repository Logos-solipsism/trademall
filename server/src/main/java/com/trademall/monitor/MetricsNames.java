package com.trademall.monitor;

/**
 * 业务指标名与标签值的唯一来源。
 * 埋点侧只允许引用这里的常量，避免字符串拼写漂移导致看板与告警读到不同的 meter。
 */
public final class MetricsNames {

    /** AI 对话耗时（Timer，tag: result）。 */
    public static final String AI_CHAT = "trademall.ai.chat";
    /**
     * AI 转发耗时（Timer，tag: result）：Java 调 Python 的往返，不含本层自身的解析与鉴权。
     * 与 {@link #AI_CHAT} 用同一个 Timer.Sample 口径起算，只是停得更早。
     */
    public static final String AI_FORWARD = "trademall.ai.forward";
    /**
     * AI 请求的本层开销（Timer，tag: result）= 总耗时 - 转发耗时。
     * 单独立一个 meter 而不让人去看差值：告警与看板只读单个 meter，
     * "两个 meter 相减"这种口径没法配成规则。
     */
    public static final String AI_OVERHEAD = "trademall.ai.overhead";
    /** AI token 消耗（Counter，tag: type）。 */
    public static final String AI_TOKENS = "trademall.ai.tokens";
    /** AI 工具调用次数（Counter，tag: tool）。 */
    public static final String AI_TOOL_CALLS = "trademall.ai.tool.calls";
    /** AI 隐式反馈信号条数（Counter，tag: signal）。 */
    public static final String AI_IMPLICIT_FEEDBACK = "trademall.ai.feedback.implicit";
    /** MQ 消费耗时（Timer，tag: topic / group / result）。 */
    public static final String MQ_CONSUME = "trademall.mq.consume";
    /** 死信队列条数（Counter，tag: topic）。 */
    public static final String MQ_DLQ = "trademall.mq.dlq";

    public static final String TAG_RESULT = "result";
    public static final String TAG_TOOL = "tool";
    public static final String TAG_SIGNAL = "signal";
    public static final String TAG_TYPE = "type";
    public static final String TAG_TOPIC = "topic";
    public static final String TAG_GROUP = "group";

    public static final String RESULT_SUCCESS = "success";
    public static final String RESULT_FAILURE = "failure";
    public static final String RESULT_SKIPPED = "skipped";

    public static final String TOKEN_INPUT = "input";
    public static final String TOKEN_OUTPUT = "output";
    public static final String TOKEN_TOTAL = "total";

    private MetricsNames() {
    }
}
