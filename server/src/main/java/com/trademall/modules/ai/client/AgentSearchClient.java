package com.trademall.modules.ai.client;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.trademall.modules.ai.auth.InternalTicketSigner;
import com.trademall.modules.ai.client.AgentSearchResponse.Hit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 与 Python Agent 服务（tradepilot）的<b>商品搜索</b>出网处，与 {@link AgentChatClient} 同一套规矩：
 * 每次请求新签一张内部票据、显式超时、失败按 HTTP 状态码判定。
 *
 * <p>为什么不复用 {@code AgentChatClient} 的 RestClient：两者的读超时不是同一个量级，见下。
 *
 * <h2>读超时必须短（默认 5s）</h2>
 * 搜索是"查商品目录 + 内存打分"，不是模型推理：Python 侧正常的 P99 在几十毫秒级。
 * 5 秒还不回，只可能是 Python 进程卡住、或它依赖的上游目录接口挂了，这时候继续等不会让结果变好，
 * 只会把 Tomcat 线程钉死在一次早已没意义的请求上。45 秒的读超时是留给大模型推理的，
 * 套到这个端点上等于把线程池的容量借给一个已经坏掉的下游。
 *
 * <p>请求体严格三字段 {@code query / top_k / trace_id}：Python 侧 {@code extra="forbid"}，多一个就 422。
 * 失败语义是真 HTTP 状态码（401 票据无效、502 上游超时、422 参数不合法），不是 200 + code。
 */
@Component
public class AgentSearchClient {

    private static final String SEARCH_PATH = "/search";

    private final InternalTicketSigner ticketSigner;

    private final ObjectMapper objectMapper;

    private final RestClient restClient;

    public AgentSearchClient(InternalTicketSigner ticketSigner,
                             ObjectMapper objectMapper,
                             @Value("${trademall.ai.base-url:http://127.0.0.1:8010}") String baseUrl,
                             @Value("${trademall.ai.connect-timeout-millis:2000}") int connectTimeoutMillis,
                             @Value("${trademall.ai.search-read-timeout-millis:5000}") int readTimeoutMillis) {
        this.ticketSigner = ticketSigner;
        this.objectMapper = objectMapper;
        // 与 AgentChatClient 同一处替换：Boot 4 移除了 org.springframework.boot.web.client。
        // 读超时是本类的核心约束（见类注释），必须继续显式生效，故直接设到工厂上。
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofMillis(connectTimeoutMillis));
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMillis));
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }

    public AgentSearchResponse search(AgentSearchCommand command) {
        // 每次请求新签一张票：nonce 在 Python 侧是一次性的，复用同一张票第二次就是 401
        String ticket = ticketSigner.sign(command.userId());
        String body;
        try {
            body = restClient.post()
                    .uri(SEARCH_PATH)
                    .header(AgentChatClient.TICKET_HEADER, ticket)
                    .body(requestBody(command))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            throw new IllegalStateException(describeHttpError(e));
        }
        return parse(body);
    }

    private Map<String, Object> requestBody(AgentSearchCommand command) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", command.query());
        payload.put("top_k", command.topK());
        payload.put("trace_id", command.traceId());
        return payload;
    }

    private AgentSearchResponse parse(String body) {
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
            String message = root.path("message").asString("");
            throw new IllegalStateException("Agent 服务返回失败 code=" + code + ", message=" + message);
        }
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull()) {
            return new AgentSearchResponse(null, null, null);
        }
        return new AgentSearchResponse(
                text(data, "query"),
                hits(data.path("hits")),
                integer(data, "indexed"));
    }

    /** hits 缺失 / 为 null / 不是数组一律返回 null（下游契约被破坏），不伪造空列表。 */
    private List<Hit> hits(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<Hit> hits = new ArrayList<>();
        for (JsonNode item : node) {
            hits.add(new Hit(
                    longValue(item, "id"),
                    text(item, "title"),
                    integer(item, "min_price"),
                    integer(item, "sku_count"),
                    decimal(item, "score")));
        }
        return hits;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asString();
    }

    private static Integer integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asInt() : null;
    }

    private static Long longValue(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asLong() : null;
    }

    private static Double decimal(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asDouble() : null;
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
                    String text = message == null || message.isMissingNode() ? "" : message.asString("");
                    return "Agent 服务返回 HTTP " + status + ", code=" + code.asInt() + ", message=" + text;
                }
            } catch (Exception ignored) {
                // 不是 JSON 就走下面的兜底文案，不把解析异常当业务原因
            }
        }
        return "Agent 服务返回 HTTP " + status;
    }
}
