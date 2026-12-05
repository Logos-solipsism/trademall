package com.trademall.modules.ai.client;

import java.util.List;

/**
 * Python Agent 的对话结果。字段全可空：Python 侧 data 为 null 时这里就是全 null，
 * 由调用方决定降级文案，而不是在解析层伪造一个"空回答"。
 *
 * <p>{@code sources} 是<b>追加在末尾</b>的：前面的字段顺序一个字节都不能动。
 * 之所以是列表而不是别的东西，见 {@link Source} 的注释。
 */
public record AgentChatResponse(String answer,
                                String sessionId,
                                List<ToolCall> toolCalls,
                                Integer tokenInput,
                                Integer tokenOutput,
                                Integer tokenTotal,
                                List<Source> sources) {

    /**
     * 兼容旧调用方（含既有测试）的构造器：不给 sources 时是空列表而不是 null。
     *
     * <p>为什么用空列表而不是 null：sources 缺失与"这次真的一条来源都没有"在展示上是同一件事，
     * 但 null 会逼每个调用方写一次判空，漏写就是 NPE。空列表让"没有引用"这条常见路径零分支。
     */
    public AgentChatResponse(String answer,
                             String sessionId,
                             List<ToolCall> toolCalls,
                             Integer tokenInput,
                             Integer tokenOutput,
                             Integer tokenTotal) {
        this(answer, sessionId, toolCalls, tokenInput, tokenOutput, tokenTotal, List.of());
    }

    /** 一次工具调用；arguments 是 Python 侧原样透传的 JSON 字符串，Java 不再二次解析。 */
    public record ToolCall(String name, String arguments) {
    }

    /**
     * 一条引用来源。{@code productId} 是答案里提到、且**工具确实返回过**的商品 id。
     *
     * <p>Python 侧字段是下划线的 {@code product_id}（与同一份响应体里的 {@code session_id}
     * 保持一致的风格），到 Java 这一层转成 camelCase 再给前端——与 {@code min_price} →
     * {@code minPrice} 是同一套映射，前端不需要为这个字段记特例。
     *
     * <p>字段全可空：Python 侧若某天给出残缺的一条来源，这里不补默认值，
     * 由渲染层决定怎么降级（例如标题为空就只显示 id）。
     */
    public record Source(Long productId, String title, String tool) {
    }
}
