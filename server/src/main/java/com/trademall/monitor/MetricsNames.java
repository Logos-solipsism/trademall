package com.trademall.monitor;

/**
 * 业务指标名与标签值的唯一来源。
 * 埋点侧只允许引用这里的常量，避免字符串拼写漂移导致看板与告警读到不同的 meter。
 */
public final class MetricsNames {

    /** AI 对话耗时（Timer，tag: result）。 */
    public static final String AI_CHAT = "trademall.ai.chat";
    /** AI token 消耗（Counter，tag: type）。 */
    public static final String AI_TOKENS = "trademall.ai.tokens";
    /** AI 工具调用次数（Counter，tag: tool）。 */
    public static final String AI_TOOL_CALLS = "trademall.ai.tool.calls";
    /** MQ 消费耗时（Timer，tag: topic / group / result）。 */
    public static final String MQ_CONSUME = "trademall.mq.consume";
    /** 死信队列条数（Counter，tag: topic）。 */
    public static final String MQ_DLQ = "trademall.mq.dlq";

    public static final String TAG_RESULT = "result";
    public static final String TAG_TOOL = "tool";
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
