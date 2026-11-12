package com.trademall.modules.ai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trademall.modules.ai.auth.InternalTicketSigner;
import com.trademall.modules.ai.client.AgentChatResponse.ToolCall;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 与 Python Agent 服务（tradepilot）对话的<b>唯一</b>出网处。
 *
 * <p>三条硬约束，改这个类之前先读：
 * <ol>
 *   <li><b>不碰大模型</b>：这里只发 HTTP，模型调用在 Python 侧。Java 不引任何模型 SDK。</li>
 *   <li><b>必须显式超时</b>：RestClient 默认没有读超时，Python 卡住会一直占着 Tomcat 线程；
 *       连接超时 2s 防"服务没起来"，读超时 45s 给模型留推理时间。</li>
 *   <li><b>请求体只有 message/session_id/trace_id</b>：Python 侧 {@code extra="forbid"}，
 *       用户身份只能来自 {@code X-Internal-Ticket}，带 user_id 会被 422 拒。</li>
 * </ol>
 *
 * <p>失败语义按 HTTP 状态码判：票据类 401、上游模型 502 都是真状态码，不是 200+code。
 */
@Slf4j
@Component
public class AgentChatClient {

    public static final String TICKET_HEADER = "X-Internal-Ticket";

    private static final String CHAT_PATH = "/chat";

    private static final String HEALTH_PATH = "/health";

    private final InternalTicketSigner ticketSigner;

    private final ObjectMapper objectMapper;

    private final RestClient restClient;

    public AgentChatClient(InternalTicketSigner ticketSigner,
                           ObjectMapper objectMapper,
                           @Value("${trademall.ai.base-url:http://127.0.0.1:8010}") String baseUrl,
                           @Value("${trademall.ai.connect-timeout-millis:2000}") int connectTimeoutMillis,
                           @Value("${trademall.ai.read-timeout-millis:45000}") int readTimeoutMillis) {
        this.ticketSigner = ticketSigner;
        this.objectMapper = objectMapper;
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(Duration.ofMillis(connectTimeoutMillis))
                .withReadTimeout(Duration.ofMillis(readTimeoutMillis));
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(ClientHttpRequestFactories.get(settings))
                .build();
    }

    public AgentChatResponse chat(AgentChatCommand command) {
        // 每次请求新签一张票：nonce 在 Python 侧是一次性的，复用同一张票第二次就是 401
        String ticket = ticketSigner.sign(command.userId());
        String body;
        try {
            body = restClient.post()
                    .uri(CHAT_PATH)
                    .header(TICKET_HEADER, ticket)
                    .body(requestBody(command))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            throw new IllegalStateException(describeHttpError(e));
        }
        return parse(body);
    }

    public boolean healthy() {
        try {
            String body = restClient.get().uri(HEALTH_PATH).retrieve().body(String.class);
            JsonNode root = objectMapper.readTree(body);
            return root != null && root.path("ok").asBoolean(false);
        } catch (Exception e) {
            log.warn("Agent 服务健康检查失败: {}", e.getMessage());
            return false;
        }
    }

    private Map<String, Object> requestBody(AgentChatCommand command) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", command.message());
        payload.put("session_id", command.sessionId());
        payload.put("trace_id", command.traceId());
        return payload;
    }

    private AgentChatResponse parse(String body) {
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException("Agent 服务响应不是合法 JSON: " + e.getMessage(), e);
        }
        if (root == null || root.isNull()) {
            throw new IllegalStateException("Agent 服务响应体为空");
        }
        int code = root.path("code").asInt(0);
        if (code != 0) {
            String message = root.path("message").asText("");
            throw new IllegalStateException("Agent 服务返回失败 code=" + code + ", message=" + message);
        }
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull()) {
            return new AgentChatResponse(null, null, null, null, null, null);
        }
        JsonNode usage = data.path("usage");
        return new AgentChatResponse(
                data.path("answer").isMissingNode() ? null : data.path("answer").asText(null),
                data.path("session_id").isMissingNode() ? null : data.path("session_id").asText(null),
                toolCalls(data.path("tool_calls")),
                usage.path("input").isNumber() ? usage.path("input").asInt() : null,
                usage.path("output").isNumber() ? usage.path("output").asInt() : null,
                usage.path("total").isNumber() ? usage.path("total").asInt() : null);
    }

    private List<ToolCall> toolCalls(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : node) {
            String arguments = item.path("arguments").isMissingNode() || item.path("arguments").isNull()
                    ? null
                    : item.path("arguments").isTextual() ? item.path("arguments").asText() : item.path("arguments").toString();
            calls.add(new ToolCall(item.path("name").asText(null), arguments));
        }
        return calls;
    }

    /** 从 Python 的 JSON 信封里取 code/message；不是 JSON 就退回状态码描述。 */
    private String describeHttpError(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        String raw = e.getResponseBodyAsString();
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(raw);
                JsonNode code = root == null ? null : root.path("code");
                JsonNode message = root == null ? null : root.path("message");
                if (code != null && code.isNumber()) {
                    String text = message == null || message.isMissingNode() ? "" : message.asText("");
                    return "Agent 服务返回 HTTP " + status + ", code=" + code.asInt() + ", message=" + text;
                }
            } catch (Exception ignored) {
                // 不是 JSON 就走下面的兜底文案，不把解析异常当业务原因
            }
        }
        return "Agent 服务返回 HTTP " + status;
    }
}
