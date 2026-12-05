package com.trademall.modules.ai.client;

import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.trademall.modules.ai.auth.InternalTicketSigner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 转发客户端：用 JDK 自带的 {@link HttpServer} 起一个真实端口桩（不引 wiremock / mockwebserver），
 * 钉住"请求长什么样"与"响应怎么解析"两件事——这两件事都没有 mock 能替它证明。
 *
 * <p>这里断言的是跨语言契约的 Java 半边：票据头格式、请求体三字段、以及 HTTP 状态码优先于 body。
 */
class AgentChatClientTest {

    private static final String SECRET = "test-secret";

    private HttpServer server;

    private final Map<String, String> lastHeaders = new ConcurrentHashMap<>();

    private volatile String lastBody = "";

    private volatile int responseStatus = 200;

    private volatile String responseBody = "";

    private volatile String responseContentType = "application/json";

    private final AtomicInteger hits = new AtomicInteger();

    private AgentChatClient client;

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            hits.incrementAndGet();
            capture(exchange);
            respond(exchange, responseStatus, responseBody);
        });
        server.createContext("/health", exchange -> {
            hits.incrementAndGet();
            capture(exchange);
            respond(exchange, responseStatus, responseBody);
        });
        server.start();
        client = new AgentChatClient(new InternalTicketSigner(SECRET), new ObjectMapper(),
                "http://127.0.0.1:" + server.getAddress().getPort(), 2000, 45000);
    }

    @AfterEach
    void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void capture(HttpExchange exchange) throws IOException {
        lastHeaders.clear();
        exchange.getRequestHeaders().forEach((name, values) -> lastHeaders.put(name.toLowerCase(), values.get(0)));
        lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", responseContentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String successEnvelope() {
        return "{\"code\":0,\"message\":\"ok\",\"data\":{\"answer\":\"你好\",\"session_id\":\"s-1\","
                + "\"tool_calls\":[{\"name\":\"query_orders\",\"arguments\":\"{\\\"userId\\\":7}\"}],"
                + "\"usage\":{\"input\":11,\"output\":22,\"total\":33}}}";
    }

    /** data 里带 sources 的信封：字段名与 Python 侧逐字一致（下划线 product_id）。 */
    private static String envelopeWithSources() {
        return "{\"code\":0,\"message\":\"ok\",\"data\":{\"answer\":\"推荐这两双\",\"session_id\":\"s-1\","
                + "\"tool_calls\":[],\"usage\":{\"input\":11,\"output\":22,\"total\":33},"
                + "\"sources\":["
                + "{\"product_id\":45,\"title\":\"轻量跑步鞋\",\"tool\":\"search_products\"},"
                + "{\"product_id\":46,\"title\":\"越野跑鞋\",\"tool\":\"get_product_detail\"}]}}";
    }

    @Test
    @DisplayName("请求头带 X-Internal-Ticket，且格式为 userId.ts.nonce.hex64")
    void sendsInternalTicketHeader() {
        responseStatus = 200;
        responseBody = successEnvelope();
        client.chat(new AgentChatCommand(7L, null, "hi", "t-1"));

        String ticket = lastHeaders.get("x-internal-ticket");
        assertNotNull(ticket, "没有票据头，Python 侧会直接 401");
        assertTrue(ticket.matches("^7\\.\\d+\\.\\w+\\.[0-9a-f]{64}$"), "票据格式不符: " + ticket);
        assertTrue(new InternalTicketSigner(SECRET).verify(ticket, Long.parseLong(ticket.split("\\.")[1])),
                "签出的票要能被同一 secret 验过，否则说明格式与验签逻辑不一致");
    }

    @Test
    @DisplayName("请求体只有 message/session_id/trace_id，绝不带 user_id")
    void bodyHasExactlyThreeFields() throws Exception {
        responseStatus = 200;
        responseBody = successEnvelope();
        client.chat(new AgentChatCommand(7L, "s-1", "帮我查订单", "trace-9"));

        var node = new ObjectMapper().readTree(lastBody);
        assertEquals(3, node.size(), "字段多一个都会被 Python 的 extra=forbid 打成 422: " + lastBody);
        assertEquals("帮我查订单", node.path("message").asText());
        assertEquals("s-1", node.path("session_id").asText());
        assertEquals("trace-9", node.path("trace_id").asText());
        assertTrue(node.path("user_id").isMissingNode(), "用户身份只能来自票据，请求体带 user_id 是越权红线");
    }

    @Test
    @DisplayName("成功响应被完整解析：answer / sessionId / toolCalls / 三个 token")
    void parsesSuccessEnvelope() {
        responseStatus = 200;
        responseBody = successEnvelope();
        AgentChatResponse response = client.chat(new AgentChatCommand(7L, null, "hi", null));

        assertEquals("你好", response.answer());
        assertEquals("s-1", response.sessionId());
        assertEquals(1, response.toolCalls().size());
        assertEquals("query_orders", response.toolCalls().get(0).name());
        assertEquals("{\"userId\":7}", response.toolCalls().get(0).arguments());
        assertEquals(11, response.tokenInput());
        assertEquals(22, response.tokenOutput());
        assertEquals(33, response.tokenTotal());
    }

    @Test
    @DisplayName("HTTP 200 但 code!=0 -> IllegalStateException（不能当成功吞掉）")
    void nonZeroCodeThrows() {
        responseStatus = 200;
        responseBody = "{\"code\":500,\"message\":\"内部错误\",\"data\":null}";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chat(new AgentChatCommand(7L, null, "hi", null)));
        assertTrue(e.getMessage().contains("500"), "异常信息要带 code 才能排查: " + e.getMessage());
    }

    @Test
    @DisplayName("HTTP 500 -> IllegalStateException，消息里带状态码与信封 code")
    void httpErrorThrowsWithStatus() {
        responseStatus = 500;
        responseBody = "{\"code\":502,\"message\":\"上游模型不可用\",\"data\":null}";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chat(new AgentChatCommand(7L, null, "hi", null)));
        assertTrue(e.getMessage().contains("500"), "HTTP 状态码必须在异常信息里: " + e.getMessage());
        assertTrue(e.getMessage().contains("502"), "信封里的 code 也要带出来: " + e.getMessage());
    }

    @Test
    @DisplayName("HTTP 401（票据被拒）-> IllegalStateException，不是静默成功")
    void ticketRejectedThrows() {
        responseStatus = 401;
        responseBody = "{\"code\":401,\"message\":\"internal ticket 无效或已过期\",\"data\":null}";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chat(new AgentChatCommand(7L, null, "hi", null)));
        assertTrue(e.getMessage().contains("401"));
    }

    @Test
    @DisplayName("非 JSON 错误响应 -> 退回 'Agent 服务返回 HTTP <status>'")
    void nonJsonErrorFallsBackToStatus() {
        responseStatus = 500;
        responseBody = "<html>gateway error</html>";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chat(new AgentChatCommand(7L, null, "hi", null)));
        assertTrue(e.getMessage().contains("HTTP 500"), e.getMessage());
    }

    @Test
    @DisplayName("data.sources 被完整解析：product_id -> productId，顺序与 Python 一致")
    void parsesSources() {
        responseStatus = 200;
        responseBody = envelopeWithSources();
        AgentChatResponse response = client.chat(new AgentChatCommand(7L, null, "hi", null));

        assertEquals(2, response.sources().size());
        assertEquals(45L, response.sources().get(0).productId());
        assertEquals("轻量跑步鞋", response.sources().get(0).title());
        assertEquals("search_products", response.sources().get(0).tool());
        assertEquals(46L, response.sources().get(1).productId());
        assertEquals("get_product_detail", response.sources().get(1).tool());
    }

    @Test
    @DisplayName("没有 sources 字段 -> 空列表而不是 null：前端少一次判空")
    void missingSourcesYieldsEmptyList() {
        responseStatus = 200;
        responseBody = successEnvelope();
        AgentChatResponse response = client.chat(new AgentChatCommand(7L, null, "hi", null));

        assertNotNull(response.sources(), "sources 缺失时给空列表，绝不给 null");
        assertTrue(response.sources().isEmpty());
    }

    @Test
    @DisplayName("sources 里条目残缺 -> 缺的字段是 null，不抛也不补默认值")
    void partialSourceYieldsNulls() {
        responseStatus = 200;
        responseBody = "{\"code\":0,\"message\":\"ok\",\"data\":{\"answer\":\"答\",\"session_id\":\"s-1\","
                + "\"sources\":[{\"product_id\":45}]}}";
        AgentChatResponse response = client.chat(new AgentChatCommand(7L, null, "hi", null));

        assertEquals(1, response.sources().size());
        assertEquals(45L, response.sources().get(0).productId());
        assertNull(response.sources().get(0).title(), "缺字段就是 null，不塞空串冒充\"有标题\"");
        assertNull(response.sources().get(0).tool());
    }

    @Test
    @DisplayName("sources 不是数组 -> 空列表，不把下游的坏形状当异常抛给上层")
    void nonArraySourcesYieldsEmptyList() {
        responseStatus = 200;
        responseBody = "{\"code\":0,\"message\":\"ok\",\"data\":{\"answer\":\"答\",\"session_id\":\"s-1\","
                + "\"sources\":\"oops\"}}";
        AgentChatResponse response = client.chat(new AgentChatCommand(7L, null, "hi", null));

        assertTrue(response.sources().isEmpty());
    }

    @Test
    @DisplayName("data 为 null -> 返回全 null 的响应，由调用方决定降级文案")
    void nullDataYieldsNulls() {
        responseStatus = 200;
        responseBody = "{\"code\":0,\"message\":\"ok\",\"data\":null}";
        AgentChatResponse response = client.chat(new AgentChatCommand(7L, null, "hi", null));
        assertNull(response.answer());
        assertNull(response.sessionId());
        assertNull(response.tokenInput());
        assertNull(response.tokenOutput());
        assertNull(response.tokenTotal());
        assertTrue(response.sources().isEmpty(), "data 为 null 时 sources 是空列表，不是 null");
    }

    @Test
    @DisplayName("healthy()：200 + ok=true -> true；500 -> false（不抛）")
    void healthyReadsFlagAndSwallowsErrors() {
        responseStatus = 200;
        responseBody = "{\"ok\":true,\"llm\":\"fake\",\"version\":\"0.1.0\",\"sessions\":\"memory\"}";
        assertTrue(client.healthy());

        responseStatus = 500;
        responseBody = "boom";
        assertFalse(client.healthy(), "下游挂了应该返 false，而不是把异常抛给调用方");
    }

    @Test
    @DisplayName("每次 chat 都新签一张票据：nonce 一次性，复用第二次就 401")
    void signsFreshTicketPerCall() {
        responseStatus = 200;
        responseBody = successEnvelope();
        client.chat(new AgentChatCommand(7L, null, "hi", null));
        String first = lastHeaders.get("x-internal-ticket");
        client.chat(new AgentChatCommand(7L, null, "hi", null));
        String second = lastHeaders.get("x-internal-ticket");

        assertNotNull(first);
        assertNotNull(second);
        assertFalse(first.equals(second), "两次请求用了同一张票，第二次会被 Python 当重放拒绝");
        assertEquals(2, hits.get());
    }
}
