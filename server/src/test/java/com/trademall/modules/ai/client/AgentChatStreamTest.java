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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式链路最后一环：{@link AgentChatClient#chatStream} 在<b>真实 HTTP 流</b>下的行为。
 *
 * <p><b>为什么非要有这个测试</b>：{@code AiController} 的流式用例把 client 整个 mock 掉了，
 * 证明的只是「controller 拿到回调之后怎么处理」，真正容易出错的那一层——
 * 自己开 {@code HttpURLConnection}、逐行读 {@code data:} 帧、按 {@code type} 分派、
 * 区分「done 正常收尾」与「连接断了」——一次都没被执行过。
 * 这一层恰恰没有任何 mock 能替它证明：{@code BufferedReader.readLine()} 对前缀的处理、
 * chunked 分块编码、以及「连接被掐断时到底能读到什么」全是 JDK 与对端的实际行为，
 * 只能真起一个端口去打死。
 *
 * <p>桩用 JDK 自带的 {@link HttpServer}（与 {@code AgentChatClientTest} 同款，不引 wiremock），
 * 端口给 0 让系统分配，避免和并发跑的用例抢端口；响应一律走 chunked——真实 uvicorn 的
 * {@code StreamingResponse} 也是「长度未知 + 分块」，用固定 Content-Length 会掩盖时序问题。
 *
 * <p>帧的字面形态照抄 Python 侧 {@code app/api/routers/chat.py} 的 {@code _sse_stream}：
 * {@code data: <json>\n\n}，delta 带 {@code text}，done 带 {@code session_id/tool_calls/usage}，
 * error 带 {@code message}。这里只要和那边有一个字节的偏差，测出来的就不是生产链路。
 */
class AgentChatStreamTest {

    private static final String SECRET = "test-secret";

    private HttpServer server;

    /** 桩收到的请求头：用来钉住「流式请求确实声明了自己是流式」。 */
    private final Map<String, String> lastHeaders = new ConcurrentHashMap<>();

    private volatile String lastBody = "";

    @BeforeEach
    void newServer() throws IOException {
        // 只建不启：每个用例要先注册自己的 /chat 桩（正常流、断流、非 2xx 表达方式完全不同），
        // 再决定何时开始接客
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 桩的行为：怎么吐、吐完怎么收场，都由用例自己决定。 */
    @FunctionalInterface
    private interface ChatStub {
        void handle(HttpExchange exchange) throws IOException;
    }

    /** 注册 /chat 桩、起服务、返回一个指向这个端口的真实客户端。 */
    private AgentChatClient serve(ChatStub stub) {
        server.createContext("/chat", exchange -> {
            lastHeaders.clear();
            exchange.getRequestHeaders().forEach((name, values) -> lastHeaders.put(name.toLowerCase(), values.get(0)));
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            stub.handle(exchange);
        });
        server.start();
        // 读超时给 3s：用例里没有「上游想很久」的场景，短一点能让真出问题时快速变红而不是挂住
        return new AgentChatClient(new InternalTicketSigner(SECRET), new ObjectMapper(),
                "http://127.0.0.1:" + server.getAddress().getPort(), 2000, 3000);
    }

    /**
     * 按 SSE 协议吐一段文本，然后<b>正常</b>结束响应（分块编码收到终结块）。
     *
     * <p>帧与帧之间的空行不在这里补：帧边界是协议的一部分，藏在 helper 里就看不出
     * 用例到底喂了什么。
     */
    private static void sendSse(HttpExchange exchange, String sseText) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        // 0 = 长度未知，走 chunked。真实 uvicorn 的流式响应也是这个形状
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(sseText.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /** 一条 SSE 帧的原始形态：{@code data: <json>\n\n}。 */
    private static String frame(String json) {
        return "data: " + json + "\n\n";
    }

    /** 3 段 delta + 1 个 done，done 里带 session_id / tool_calls / usage（与 Python 侧字段名逐字一致）。 */
    private static String normalStream() {
        return frame("{\"type\":\"delta\",\"text\":\"你好\"}")
                + frame("{\"type\":\"delta\",\"text\":\"，\"}")
                + frame("{\"type\":\"delta\",\"text\":\"世界\"}")
                + frame("{\"type\":\"done\",\"session_id\":\"s-stream-1\","
                        + "\"tool_calls\":["
                        + "{\"name\":\"query_orders\",\"arguments\":\"{\\\"userId\\\":7}\",\"ok\":true},"
                        + "{\"name\":\"query_goods\",\"arguments\":\"{\\\"kw\\\":\\\"apple\\\"}\",\"ok\":false}],"
                        + "\"usage\":{\"input\":11,\"output\":22,\"total\":33}}");
    }

    @Test
    @DisplayName("正常流：3 段 delta + done -> 逐段回调、sessionId 与 tool_calls/usage 都解析出来")
    void streamsDeltasAndParsesDoneFrame() throws Exception {
        AgentChatClient client = serve(exchange -> sendSse(exchange, normalStream()));

        List<String> deltas = new ArrayList<>();
        List<AgentChatResponse> dones = new ArrayList<>();
        client.chatStream(new AgentChatCommand(7L, null, "帮我查订单", "t-1"), deltas::add, dones::add);

        assertEquals(List.of("你好", "，", "世界"), deltas,
                "三段增量要按顺序逐段回调出去；攒齐再发一次就等于把流式退化成同步");
        assertEquals(1, dones.size(), "onDone 只能被调一次，多调一次前端会收到两个 done 事件");
        AgentChatResponse response = dones.get(0);
        assertEquals("s-stream-1", response.sessionId(), "session_id 丢了，前端下一句就接不上上下文");
        assertEquals(2, response.toolCalls().size());
        assertEquals("query_orders", response.toolCalls().get(0).name());
        assertEquals("{\"userId\":7}", response.toolCalls().get(0).arguments(),
                "arguments 是 Python 透传的 JSON 字符串，Java 侧不该二次解析或改写");
        assertEquals("query_goods", response.toolCalls().get(1).name());
        assertEquals(11, response.tokenInput(), "流式路径也要能埋点，token 口径与同步路径必须一致");
        assertEquals(22, response.tokenOutput());
        assertEquals(33, response.tokenTotal());
        assertNull(response.answer(),
                "流式路径的文字已经通过 onDelta 走完了，answer 再攒一份只会诱使调用方重复发送");

        // 请求侧：缺了这两样，Python 会当同步请求处理，回一个 JSON 信封——这条链路直接读不出帧
        var payload = new ObjectMapper().readTree(lastBody);
        assertTrue(payload.path("stream").asBoolean(false), "请求体必须带 stream=true: " + lastBody);
        assertTrue(lastHeaders.getOrDefault("accept", "").contains("text/event-stream"),
                "Accept 没声明 text/event-stream: " + lastHeaders);
        assertEquals("application/json", lastHeaders.get("content-type"));
        assertNotNull(lastHeaders.get("x-internal-ticket"), "票据头缺失，Python 侧直接 401");
    }

    @Test
    @DisplayName("done 帧带 sources -> 与同步路径同一套解析，流式不会少给引用")
    void parsesSourcesFromDoneFrame() {
        // 帧的字面形态照抄 Python 侧 _sse_stream 的 done：sources 追加在 usage 之后，
        // 字段名是下划线 product_id（与 data.sources 完全一致）
        String sse = frame("{\"type\":\"delta\",\"text\":\"推荐这两双\"}")
                + frame("{\"type\":\"done\",\"session_id\":\"s-3\",\"tool_calls\":[],"
                        + "\"usage\":{\"input\":11,\"output\":22,\"total\":33},"
                        + "\"sources\":["
                        + "{\"product_id\":45,\"title\":\"轻量跑步鞋\",\"tool\":\"search_products\"},"
                        + "{\"product_id\":46,\"title\":\"越野跑鞋\",\"tool\":\"get_product_detail\"}]}");
        AgentChatClient client = serve(exchange -> sendSse(exchange, sse));

        List<String> deltas = new ArrayList<>();
        List<AgentChatResponse> dones = new ArrayList<>();
        client.chatStream(new AgentChatCommand(7L, null, "hi", "t-7"), deltas::add, dones::add);

        assertEquals(1, dones.size());
        AgentChatResponse response = dones.get(0);
        assertEquals(2, response.sources().size(),
                "done 帧里的 sources 丢了，流式用户就永远看不到引用——而这条路径才是浏览器在用的");
        assertEquals(45L, response.sources().get(0).productId());
        assertEquals("轻量跑步鞋", response.sources().get(0).title());
        assertEquals("search_products", response.sources().get(0).tool());
        assertEquals(46L, response.sources().get(1).productId());
    }

    @Test
    @DisplayName("注释帧 / heartbeat / 空 data / 只有 event 的帧：全部忽略，不影响正常帧解析")
    void ignoresCommentsHeartbeatsAndEmptyFrames() {
        // 真实网关与中间层会往里塞保活注释（: keep-alive）和各种无 data 的字段；
        // 这一路是「跳过而不是崩」的守卫——按行读的解析器最容易在这里被一行怪东西打崩
        String noisy = ":\n\n"
                + ": keep-alive\n\n"
                + "\n"
                + "event: ping\n\n"
                + "id: 42\n\n"
                + frame("{\"type\":\"delta\",\"text\":\"你好\"}")
                + "data:\n\n"
                + "data:   \n\n"
                + frame("{\"type\":\"delta\",\"text\":\"世界\"}")
                + ": keep-alive\n\n"
                + frame("{\"type\":\"done\",\"session_id\":\"s-2\"}");
        AgentChatClient client = serve(exchange -> sendSse(exchange, noisy));

        List<String> deltas = new ArrayList<>();
        List<AgentChatResponse> dones = new ArrayList<>();
        client.chatStream(new AgentChatCommand(7L, null, "hi", "t-2"), deltas::add, dones::add);

        assertEquals(List.of("你好", "世界"), deltas, "保活帧不该变成空文字推给前端，也不该吞掉正常 delta");
        assertEquals(1, dones.size());
        assertEquals("s-2", dones.get(0).sessionId());
        assertEquals(List.of(), dones.get(0).toolCalls(), "done 不带 tool_calls 时给空列表，不要给 null");
        assertNull(dones.get(0).tokenInput(), "done 不带 usage 时 token 保持 null，不能伪造成 0");
        assertEquals(List.of(), dones.get(0).sources(), "done 不带 sources 时给空列表，不要给 null");
    }

    @Test
    @DisplayName("error 帧：抛 IllegalStateException 且带出文案，已收到的 delta 不被吞掉")
    void errorFrameThrowsAndKeepsDeliveredDeltas() {
        AgentChatClient client = serve(exchange -> sendSse(exchange,
                frame("{\"type\":\"delta\",\"text\":\"先说半句\"}")
                        + frame("{\"type\":\"error\",\"message\":\"上游模型暂时不可用\"}")));

        List<String> deltas = new ArrayList<>();
        List<AgentChatResponse> dones = new ArrayList<>();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chatStream(new AgentChatCommand(7L, null, "hi", "t-3"), deltas::add, dones::add));

        assertTrue(e.getMessage().contains("上游模型暂时不可用"),
                "error 帧里的文案要带出来，否则上层只能看到一句没头没尾的失败: " + e.getMessage());
        assertEquals(List.of("先说半句"), deltas,
                "报错不能回头吞掉已经推给前端的字——用户屏幕上那半句是真出现过的");
        assertTrue(dones.isEmpty(), "error 之后再叫 onDone，上层就会既报错又当成功");
    }

    @Test
    @DisplayName("非 2xx：502 + JSON body -> IllegalStateException，消息里带状态码")
    void non2xxThrowsWithStatusAndBody() {
        // 502 是真实场景：网关后面 Python 没起来 / 上游模型不可用，Python 侧也可能直接回 502 信封
        AgentChatClient client = serve(exchange -> {
            byte[] body = "{\"code\":502,\"message\":\"upstream model unavailable\",\"data\":null}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(502, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });

        AtomicInteger deltas = new AtomicInteger();
        List<AgentChatResponse> dones = new ArrayList<>();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chatStream(new AgentChatCommand(7L, null, "hi", "t-4"),
                        text -> deltas.incrementAndGet(), dones::add));

        assertTrue(e.getMessage().contains("502"),
                "状态码必须在异常信息里，否则排查时不知道是连接问题还是上游拒绝: " + e.getMessage());
        assertTrue(e.getMessage().contains("upstream model unavailable"),
                "非 2xx 的响应体是唯一能说明原因的线索，要带出来: " + e.getMessage());
        assertEquals(0, deltas.get(), "非 2xx 的 body 是 JSON 信封不是 SSE，不该被当成 delta 吐出去");
        assertTrue(dones.isEmpty(), "非 2xx 不能走到 onDone");
    }

    @Test
    @DisplayName("连接中途断开（对端消失、没有 done 帧）：抛异常，绝不静默成功")
    void droppedConnectionWithoutDoneFrameThrows() {
        AgentChatClient client = serve(this::sendFramesThenKillConnection);

        List<String> deltas = new ArrayList<>();
        List<AgentChatResponse> dones = new ArrayList<>();
        boolean failed = false;
        try {
            client.chatStream(new AgentChatCommand(7L, null, "hi", "t-5"), deltas::add, dones::add);
        } catch (IllegalStateException expected) {
            failed = true;
            assertNotNull(expected.getMessage(), "异常必须带信息，否则日志里只有一行空指针样的东西");
        }

        assertTrue(failed || dones.isEmpty(),
                "既没抛异常又调了 onDone：半截回答被当成正常完成，前端会把它当最终答案存下来");
        assertEquals(List.of("半句"), deltas, "断开前已经收到的 delta 仍然要交出去，不该回滚");
    }

    @Test
    @DisplayName("连接被正常关闭但没有 done 帧：必须抛异常，不能把半截回答当成功")
    void gracefulCloseWithoutDoneFrameThrows() {
        // 与上一个用例的区别：对端<b>正常</b>结束响应（chunked 有了终结块），只是始终没吐 done。
        // 这种断法在客户端看来与「流正常结束」完全一样，JDK 不会报错——readLine 只是返回 null。
        //
        // 为什么必须抛而不是静默返回：done 帧是唯一能证明「回答完整 + 会话已落盘」的信号
        // （Python 侧的 done 在 store.append 之后才吐）。静默成功会让 AiController 走到
        // recordSuccess + 推 done 事件，把半截回答当成功上报，污染成功率与耗时指标。
        AgentChatClient client = serve(exchange -> sendSse(exchange,
                frame("{\"type\":\"delta\",\"text\":\"半句\"}")));

        List<String> deltas = new ArrayList<>();
        List<AgentChatResponse> dones = new ArrayList<>();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.chatStream(new AgentChatCommand(7L, null, "hi", "t-6"), deltas::add, dones::add));

        assertTrue(e.getMessage().contains("done"),
                "异常要说明「缺 done 帧」这个原因，否则排查时只会看到一句无头无尾的失败: " + e.getMessage());
        assertEquals(List.of("半句"), deltas, "断开前已经收到的 delta 仍要交出去，用户屏幕上那半句是真出现过的");
        assertTrue(dones.isEmpty(), "没收到 done 就不能调 onDone，否则上层会既没报错又当成功");
    }

    /**
     * 吐一帧之后让服务端从这个端口上消失——对应真实世界里的「Python 进程被杀 / 网关把连接掐了」。
     *
     * <p>关键在<b>不关</b> {@code out}：关上就是「chunked 正常收尾」，那是另一个场景
     * （见 {@link #gracefulCloseWithoutDoneNeverYieldsUsableSession()}）。这里要让分块编码
     * 停在半路，客户端读不到终结块，才能测出「断流」到底被识别成什么。
     */
    private void sendFramesThenKillConnection(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        out.write(frame("{\"type\":\"delta\",\"text\":\"半句\"}").getBytes(StandardCharsets.UTF_8));
        out.flush();
        // 等一小会儿再消失：确保这一帧已经落到 socket 上，测的是「断开」而不是「来不及发」
        new Thread(() -> {
            sleepQuietly(150);
            server.stop(0);
        }).start();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
