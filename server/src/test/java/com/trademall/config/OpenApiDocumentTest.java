package com.trademall.config;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.trademall.common.auth.AuthInterceptor;
import com.trademall.common.exception.GlobalExceptionHandler;
import com.trademall.modules.agent.auth.AgentAuthInterceptor;
import com.trademall.modules.activity.mapper.FlashActivityMapper;
import com.trademall.modules.activity.service.ActivityService;
import com.trademall.modules.order.mapper.SeckillOrderMapper;
import com.trademall.modules.product.mapper.ProductMapper;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收「knife4j → springdoc」这一步：springdoc 必须真的把 OpenAPI 文档发出来。
 *
 * <p>为什么用真实端口而不是 MockMvc：knife4j 删掉后，/v3/api-docs 是 springdoc 自己注册的
 * {@code OpenApiWebMvcResource}，它是否挂上取决于 springdoc 的自动配置有没有生效。
 * 用 MockMvc 单独装配控制器测不到这一层；起真 Tomcat 才能证明「这个 URL 在生产上真的能打开」。
 */
@SpringBootTest(
        classes = OpenApiDocumentTest.App.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OpenApiDocumentTest {

    @SpringBootApplication(scanBasePackages = "com.trademall.modules.agent", exclude = {
            DataSourceAutoConfiguration.class,
            MybatisPlusAutoConfiguration.class,
            DataRedisAutoConfiguration.class,
            DataRedisRepositoriesAutoConfiguration.class,
            RocketMQAutoConfiguration.class})
    @Import({WebConfig.class, GlobalExceptionHandler.class})
    static class App {
    }

    @LocalServerPort
    int port;

    @MockitoBean
    AuthInterceptor authInterceptor;

    @MockitoBean
    AgentAuthInterceptor agentAuthInterceptor;

    // 文档生成会把控制器的方法签名与返回类型都反射一遍，控制器依赖的 Mapper 必须能装配出来，
    // 这里只给空 Mock：本测试只关心 OpenAPI 文档是否生成，不关心数据。
    @MockitoBean
    ActivityService activityService;
    @MockitoBean
    FlashActivityMapper flashActivityMapper;
    @MockitoBean
    SeckillOrderMapper seckillOrderMapper;
    @MockitoBean
    ProductMapper productMapper;
    @MockitoBean
    ProductSkuMapper productSkuMapper;
    @MockitoBean
    TradeOrderMapper tradeOrderMapper;
    @MockitoBean
    TradeOrderItemMapper tradeOrderItemMapper;
    @MockitoBean
    AfterSaleMapper afterSaleMapper;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("/v3/api-docs 返回 OpenAPI JSON，且收进了 @Operation 标注的路径")
    void apiDocsServed() throws Exception {
        HttpResponse<String> response = get("/v3/api-docs");

        assertEquals(200, response.statusCode(), "body=" + response.body());
        String body = response.body();
        assertTrue(body.contains("\"openapi\""), "不是 OpenAPI 文档: " + body.substring(0, Math.min(300, body.length())));
        assertTrue(body.contains("/api/agent/"), "paths 里没有 agent 接口: " + body.substring(0, Math.min(400, body.length())));
    }
}
