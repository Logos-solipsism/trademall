package com.trademall.modules.ai.client;

import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 搜索转发客户端：与 {@link AgentChatClientTest} 同一个套路，用 JDK 自带的 {@link HttpServer}
 * 起一个真实端口桩，钉住"请求长什么样"与"响应怎么解析"。
 *
 * <p>跨语言契约的 Java 半边在这里断言：票据头格式、请求体严格三字段（Python 侧 extra=forbid，
 * 多一个字段就 422）、真 HTTP 状态码优先于 body、以及缺字段解析成 null 而不是 0。
 */
class AgentSearchClientTest {

    private static final String SECRET = "test-secret";

    private HttpServer server;

    private final Map<String, String> lastHeaders = new ConcurrentHashMap<>();

    private volatile String lastBody = "";

    private volatile int responseStatus = 200;

    private volatile String responseBody = "";

    private final AtomicInteger hits = new AtomicInteger();

    private AgentSearchClient client;

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> {
            hits.incrementAndGet();
            capture(exchange);
            respond(exchange, responseStatus, responseBody);
        });
        server.start();
        client = new AgentSearchClient(new InternalTicketSigner(SECRET), new ObjectMapper(),
                "http://127.0.0.1:" + server.getAddress().getPort(), 2000, 5000);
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
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String successEnvelope() {
        return "{\"code\":0,\"message\":\"ok\",\"data\":{\"query\":\"跑步鞋\",\"hits\":["
                + "{\"id\":3,\"title\":\"跑步鞋\",\"min_price\":12900,\"sku_count\":2,\"score\":3.276},"
                + "{\"id\":9,\"title\":\"休闲跑鞋\",\"min_price\":8900,\"sku_count\":1,\"score\":1.5}],"
                + "\"indexed\":150}}";
    }

    @Test
    @DisplayName("请求头带 X-Internal-Ticket，且格式为 userId.ts.nonce.hex64")
    void sendsInternalTicketHeader() {
        responseStatus = 200;
        responseBody = successEnvelope();
        client.search(new AgentSearchCommand(7L, "跑步鞋", 10, "t-1"));

        String ticket = lastHeaders.get("x-internal-ticket");
        assertNotNull(ticket, "没有票据头，Python 侧会直接 401");
        assertTrue(ticket.matches("^7\\.\\d+\\.\\w+\\.[0-9a-f]{64}$"), "票据格式不符: " + ticket);
        assertTrue(new InternalTicketSigner(SECRET).verify(ticket, Long.parseLong(ticket.split("\\.")[1])),
                "签出的票要能被同一 secret 验过，否则说明格式与验签逻辑不一致");
    }

    @Test
    @DisplayName("请求体只有 query/top_k/trace_id 三个字段，多一个就是 422")
    void bodyHasExactlyThreeFields() throws Exception {
        responseStatus = 200;
        responseBody = successEnvelope();
        client.search(new AgentSearchCommand(7L, "跑步鞋", 10, "trace-9"));

        var node = new ObjectMapper().readTree(lastBody);
        assertEquals(3, node.size(), "字段多一个都会被 Python 的 extra=forbid 打成 422: " + lastBody);
        assertEquals("跑步鞋", node.path("query").asText());
        assertEquals(10, node.path("top_k").asInt());
        assertEquals("trace-9", node.path("trace_id").asText());
        assertTrue(node.path("user_id").isMissingNode(), "用户身份只能来自票据，请求体带 user_id 是越权红线");
    }

    @Test
    @DisplayName("成功响应被完整解析：query / hits（id/title/min_price/sku_count/score）/ indexed")
    void parsesSuccessEnvelope() {
        responseStatus = 200;
        responseBody = successEnvelope();
        AgentSearchResponse response = client.search(new AgentSearchCommand(7L, "跑步鞋", 10, null));

        assertEquals("跑步鞋", response.query());
        assertEquals(150, response.indexed());
        assertEquals(2, response.hits().size());

        AgentSearchResponse.Hit first = response.hits().get(0);
        assertEquals(3L, first.id());
        assertEquals("跑步鞋", first.title());
        assertEquals(12900, first.minPrice(), "金额只用 Integer 分，解析时不能被转成浮点");
        assertEquals(2, first.skuCount());
        assertEquals(3.276, first.score(), 1e-9);
    }

    @Test
    @DisplayName("缺失字段解析成 null，不塞 0 冒充真实的价格 / 库存 / 分数")
    void missingFieldsAreNullNotZero() {
        responseStatus = 200;
        responseBody = "{\"code\":0,\"message\":\"ok\",\"data\":{\"hits\":[{\"id\":3}]}}";
        AgentSearchResponse response = client.search(new AgentSearchCommand(7L, "q", 10, null));

        assertNull(response.query(), "data 里没有 query 就是 null，不能编一个空串");
        assertNull(response.indexed());
        AgentSearchResponse.Hit hit = response.hits().get(0);
        assertEquals(3L, hit.id());
        assertNull(hit.title());
        assertNull(hit.minPrice(), "min_price 缺失时给 0 等于告诉前端这件商品白送");
        assertNull(hit.skuCount());
        assertNull(hit.score());
    }

    @Test
    @DisplayName("data 为 null -> hits 也是 null（不是空列表），由控制器判失败")
    void nullDataYieldsNullHits() {
        responseStatus = 200;
        responseBody = "{\"code\":0,\"message\":\"ok\",\"data\":null}";
        AgentSearchResponse response = client.search(new AgentSearchCommand(7L, "q", 10, null));

        assertNull(response.query());
        assertNull(response.hits(), "null 与空列表语义不同：null 是下游没给数据，空列表才是没有匹配");
        assertNull(response.indexed());
    }

    @Test
    @DisplayName("HTTP 502（目录上游超时）-> IllegalStateException，消息里带状态码与信封 code")
    void upstreamTimeoutThrowsWithStatus() {
        responseStatus = 502;
        responseBody = "{\"code\":502,\"message\":\"商品目录上游超时(10.0s): ReadTimeout\",\"data\":null}";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.search(new AgentSearchCommand(7L, "q", 10, null)));
        assertTrue(e.getMessage().contains("502"), "HTTP 状态码必须在异常信息里: " + e.getMessage());
        assertTrue(e.getMessage().contains("商品目录上游超时"), "信封里的 message 要带出来才能排查: " + e.getMessage());
    }

    @Test
    @DisplayName("HTTP 401（票据被拒）-> IllegalStateException，不是静默成功")
    void ticketRejectedThrows() {
        responseStatus = 401;
        responseBody = "{\"code\":401,\"message\":\"internal ticket 无效或已过期\",\"data\":null}";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.search(new AgentSearchCommand(7L, "q", 10, null)));
        assertTrue(e.getMessage().contains("401"));
    }

    @Test
    @DisplayName("HTTP 200 但 code!=0 -> IllegalStateException（不能当成功吞掉）")
    void nonZeroCodeThrows() {
        responseStatus = 200;
        responseBody = "{\"code\":500,\"message\":\"内部错误\",\"data\":null}";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.search(new AgentSearchCommand(7L, "q", 10, null)));
        assertTrue(e.getMessage().contains("500"), "异常信息要带 code 才能排查: " + e.getMessage());
    }

    @Test
    @DisplayName("非 JSON 错误响应 -> 退回 'Agent 服务返回 HTTP <status>'")
    void nonJsonErrorFallsBackToStatus() {
        responseStatus = 502;
        responseBody = "<html>gateway error</html>";
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.search(new AgentSearchCommand(7L, "q", 10, null)));
        assertTrue(e.getMessage().contains("HTTP 502"), e.getMessage());
    }

    @Test
    @DisplayName("读超时真的生效：桩故意慢于配置的读超时，必须抛异常而不是把调用方挂住")
    void readTimeoutIsEnforced() {
        server.removeContext("/search");
        server.createContext("/search", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, successEnvelope());
        });
        AgentSearchClient shortTimeout = new AgentSearchClient(new InternalTicketSigner(SECRET),
                new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(), 2000, 300);

        long startedAt = System.nanoTime();
        // 读超时到点必须是异常：返回 null 或空结果都会被控制器误判成"没有匹配"
        assertThrows(Exception.class, () -> shortTimeout.search(new AgentSearchCommand(7L, "q", 10, null)));
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L;
        assertTrue(elapsedMillis < 1400,
                "读超时没有生效，请求被桩的 1.5s 拖住了: " + elapsedMillis + "ms");
    }

    @Test
    @DisplayName("每次 search 都新签一张票据：nonce 一次性，复用第二次就 401")
    void signsFreshTicketPerCall() {
        responseStatus = 200;
        responseBody = successEnvelope();
        client.search(new AgentSearchCommand(7L, "q", 10, null));
        String first = lastHeaders.get("x-internal-ticket");
        client.search(new AgentSearchCommand(7L, "q", 10, null));
        String second = lastHeaders.get("x-internal-ticket");

        assertNotNull(first);
        assertNotNull(second);
        assertFalse(first.equals(second), "两次请求用了同一张票，第二次会被 Python 当重放拒绝");
        assertEquals(2, hits.get());
    }
}
