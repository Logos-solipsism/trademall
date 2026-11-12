package com.trademall.modules.ai.client;

import java.util.List;

/**
 * Python Agent 的对话结果。字段全可空：Python 侧 data 为 null 时这里就是全 null，
 * 由调用方决定降级文案，而不是在解析层伪造一个"空回答"。
 */
public record AgentChatResponse(String answer,
                                String sessionId,
                                List<ToolCall> toolCalls,
                                Integer tokenInput,
                                Integer tokenOutput,
                                Integer tokenTotal) {

    /** 一次工具调用；arguments 是 Python 侧原样透传的 JSON 字符串，Java 不再二次解析。 */
    public record ToolCall(String name, String arguments) {
    }
}
