package com.trademall.modules.ai.client;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.trademall.modules.ai.auth.InternalTicketSigner;
import com.trademall.modules.ai.client.AgentChatResponse.Source;
import com.trademall.modules.ai.client.AgentChatResponse.ToolCall;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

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

    /**
     * 流式调用要自己开 HttpURLConnection（<b>RestClient 是同步取全量</b>，
     * 它会一直读到响应结束才返回，拿不到"边收边给"的效果）。所以单独存一份 baseUrl 与超时。
     */
    private final String baseUrl;

    private final int connectTimeoutMillis;

    private final int readTimeoutMillis;

    public AgentChatClient(InternalTicketSigner ticketSigner,
                           ObjectMapper objectMapper,
                           @Value("${trademall.ai.base-url:http://127.0.0.1:8010}") String baseUrl,
                           @Value("${trademall.ai.connect-timeout-millis:2000}") int connectTimeoutMillis,
                           @Value("${trademall.ai.read-timeout-millis:45000}") int readTimeoutMillis) {
        this.ticketSigner = ticketSigner;
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl;
        this.connectTimeoutMillis = connectTimeoutMillis;
        this.readTimeoutMillis = readTimeoutMillis;
        // Boot 4 删掉了 org.springframework.boot.web.client（含 ClientHttpRequestFactories/Settings）。
        // 替代品 ClientHttpRequestFactoryBuilder 在 spring-boot-http-client 模块里，本项目没引那个模块，
        // 故直接构造 SimpleClientHttpRequestFactory —— 这正是 Boot 3.5 下 detectBuilder() 探测不到
        // HttpComponents/Jetty/Reactor 时回退到的那同一个工厂，超时语义不变。
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofMillis(connectTimeoutMillis));
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMillis));
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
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


    /**
     * 流式对话：把 Python 侧 SSE 里的 delta 逐块交给 onDelta，done 时把 sessionId 交给 onDone。
     *
     * <p><b>为什么不用 RestClient</b>：RestClient 是同步取全量——它会一直读到响应结束才返回，
     * 拿不到「边收边给」。所以这里自己开 {@link HttpURLConnection}，按行读 {@code data:} 帧。
     *
     * <p><b>为什么不用 WebClient</b>：为了一条链路引 spring-webflux（含 reactor-netty）整套依赖，
     * 而这个项目其余部分全是同步 MVC。多一套线程模型带来的运维成本，远大于「少写 40 行 IO」。
     *
     * <p><b>回调式而不是返回 Iterable</b>：调用方是 {@code SseEmitter}，它本来就是推一个算一个；
     * 返回一个列表会让「流式」在 Java 这一层退化成「攒完再发」，白做。
     *
     * <p><b>超时语义与同步路径不同</b>：同步路径的 read-timeout 是「整个响应 45s」；
     * 流式下每一次 read 都受 connect/read timeout 约束，等于「分片空闲超时」——
     * 只要上游还在吐字就不会超时，这才是流式该有的超时语义。
     *
     * @param onDelta 收到一段增量文本时调用（可能多次）
     * @param onDone  正常结束时调用，带上 session_id
     * @throws IllegalStateException 连接失败、非 2xx、或帧里带 error
     */
    public void chatStream(AgentChatCommand command, Consumer<String> onDelta, Consumer<AgentChatResponse> onDone) {
        String ticket = ticketSigner.sign(command.userId());
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(baseUrl + CHAT_PATH).toURL().openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(connectTimeoutMillis);
            conn.setReadTimeout(readTimeoutMillis);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty(TICKET_HEADER, ticket);

            Map<String, Object> payload = requestBody(command);
            payload.put("stream", true);
            byte[] bytes = objectMapper.writeValueAsBytes(payload);
            conn.getOutputStream().write(bytes);

            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                // 非 2xx 时 Python 回的是 JSON 信封，不是 SSE；读出来交给上层统一降级
                throw new IllegalStateException("Agent 服务流式返回 HTTP " + status + describeBody(conn));
            }

            String sessionId = null;
            JsonNode doneFrame = null;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring("data:".length()).trim();
                    if (data.isEmpty()) {
                        continue;
                    }
                    JsonNode frame = objectMapper.readTree(data);
                    String type = frame.path("type").asString("");
                    if ("delta".equals(type)) {
                        String text = frame.path("text").asString("");
                        if (!text.isEmpty()) {
                            onDelta.accept(text);
                        }
                    } else if ("done".equals(type)) {
                        doneFrame = frame;
                        sessionId = frame.path("session_id").asString(null);
                        break;
                    } else if ("error".equals(type)) {
                        // Python 侧在流里报错：抛出去让上层统一降级，不要静默结束
                        throw new IllegalStateException(
                                "Agent 服务流式失败: " + frame.path("message").asString(""));
                    }
                }
            }
            // done 帧是唯一能证明「回答完整 + 会话已落盘」的信号：Python 侧的 done 是在
            // store.append 之后才吐的。没有它，说明连接在流中途断了（对端正常关闭也是一种断法，
            // JDK 不会报错，readLine 只是返回 null）。
            //
            // 为什么必须在这里拦而不是让上层判断：AiController 收到 onDone 就会
            // recordSuccess + 推 done 事件，半截回答会被当成成功上报，把成功率与耗时指标污染，
            // 也正好抵消 Python 侧把 done 放在 append 之后的用意。
            if (doneFrame == null) {
                throw new IllegalStateException("Agent 服务流式响应未以 done 帧结束，连接可能已中断");
            }
            // 把 done 帧里的 tool_calls 与 usage 一并交给调用方：
            // 流式路径与同步路径的埋点口径必须一致，否则监控上看不出流式用了多少 token。
            onDone.accept(toChatResponse(sessionId, doneFrame));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Agent 服务流式调用失败: " + e.getMessage(), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 从 done 帧组装出与同步路径同形的响应对象，供埋点与 sources 使用。
     *
     * <p>done 帧里的 sources 与同步路径的 data.sources 由 Python 侧同一个函数产生，
     * 所以这里不需要任何"流式版本的特殊处理"——两边形状一致，解析也就只有一份。
     */
    private AgentChatResponse toChatResponse(String sessionId, JsonNode doneFrame) {
        if (doneFrame == null) {
            return new AgentChatResponse(null, sessionId, List.of(), null, null, null, List.of());
        }
        JsonNode usage = doneFrame.path("usage");
        return new AgentChatResponse(
                null,
                sessionId,
                toolCalls(doneFrame.path("tool_calls")),
                usage.path("input").isNumber() ? usage.path("input").asInt() : null,
                usage.path("output").isNumber() ? usage.path("output").asInt() : null,
                usage.path("total").isNumber() ? usage.path("total").asInt() : null,
                sources(doneFrame.path("sources")));
    }

    /** 读非 2xx 响应体（最多取一小段），用于错误文案；读不出来就返回空串。 */
    private String describeBody(HttpURLConnection conn) {
        try (var err = conn.getErrorStream()) {
            if (err == null) {
                return "";
            }
            String text = new String(err.readNBytes(512), StandardCharsets.UTF_8);
            return text.isBlank() ? "" : ", body=" + text;
        } catch (Exception ignored) {
            return "";
        }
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
            String message = root.path("message").asString("");
            throw new IllegalStateException("Agent 服务返回失败 code=" + code + ", message=" + message);
        }
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull()) {
            return new AgentChatResponse(null, null, null, null, null, null, List.of());
        }
        JsonNode usage = data.path("usage");
        return new AgentChatResponse(
                data.path("answer").isMissingNode() ? null : data.path("answer").asString(null),
                data.path("session_id").isMissingNode() ? null : data.path("session_id").asString(null),
                toolCalls(data.path("tool_calls")),
                usage.path("input").isNumber() ? usage.path("input").asInt() : null,
                usage.path("output").isNumber() ? usage.path("output").asInt() : null,
                usage.path("total").isNumber() ? usage.path("total").asInt() : null,
                sources(data.path("sources")));
    }

    /**
     * 解析 sources。缺失 / 为 null / 不是数组一律给空列表——**不伪造**也不报错。
     *
     * <p>为什么与 {@link AgentSearchResponse} 的 hits 口径不同（那边 null 当失败）：
     * sources 是<b>增强信息</b>，没有它答案照样完整可读；而 hits 为空是搜索的业务结论。
     * 把"这一轮没有引用"当成下游故障，会把一次正常的寒暄对话记成失败。
     */
    private List<Source> sources(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<Source> out = new ArrayList<>();
        for (JsonNode item : node) {
            out.add(new Source(
                    item.path("product_id").isNumber() ? item.path("product_id").asLong() : null,
                    item.path("title").isString() ? item.path("title").asString() : null,
                    item.path("tool").isString() ? item.path("tool").asString() : null));
        }
        return out;
    }

    private List<ToolCall> toolCalls(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : node) {
            String arguments = item.path("arguments").isMissingNode() || item.path("arguments").isNull()
                    ? null
                    : item.path("arguments").isString() ? item.path("arguments").asString() : item.path("arguments").toString();
            calls.add(new ToolCall(item.path("name").asString(null), arguments));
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
