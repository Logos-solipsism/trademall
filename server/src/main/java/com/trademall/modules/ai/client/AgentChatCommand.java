package com.trademall.modules.ai.client;

/**
 * 转发给 Python Agent 的一次对话请求。
 *
 * <p>userId 只用于签票据，<b>不会</b>出现在请求体里：Python 侧请求体 {@code extra="forbid"}，
 * 用户身份的唯一来源是 {@code X-Internal-Ticket}。
 */
public record AgentChatCommand(Long userId, String sessionId, String message, String traceId) {
}
