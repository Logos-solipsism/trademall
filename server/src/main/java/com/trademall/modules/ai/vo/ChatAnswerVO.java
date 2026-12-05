package com.trademall.modules.ai.vo;

import java.util.List;

/**
 * {@code POST /api/ai/chat} 的 data 体：回答正文 + 引用来源。
 *
 * <h2>为什么不再直接回 {@code R<String>}</h2>
 *
 * <p>引用的价值就是<b>给用户看</b>——用户要能点着来源去商品详情，才知道这句话不是模型编的。
 * 只把 sources 记进日志与埋点（方案 B）等于做了个用户永远看不见的功能，
 * 而 Python 侧已经完整产出了这份数据，Java 这一层把它丢掉是纯粹的浪费。
 *
 * <p>改前端会破坏既有测试吗？不会：浏览器侧只调 {@code /api/ai/chat/stream}
 * （见 web/src/api.js 的 streamChat），同步 {@code /api/ai/chat} 在浏览器里根本没有调用点。
 * 所以这次改的是"Java 对外的 data 形状"，影响面是 {@code AiControllerTest} 里那几条
 * 逐字断言的 {@code $.data}，改断言即可，没有真实前端会被它打断。
 *
 * <p>降级路径同样用这个类型（answer=FALLBACK_ANSWER、sources=空列表）：
 * 这样前端只有一种解析形状，"失败时字段突然变少"这种坑不存在。
 */
public record ChatAnswerVO(String answer, List<Source> sources) {

    /**
     * 一条引用来源：答案提到、且<b>工具确实返回过</b>的商品。
     *
     * <p>字段与 Python 侧的 {@code {productId, title, tool}} 对齐（Python 那边是
     * {@code product_id}，由 {@code AgentChatClient} 映射成 camelCase）。
     */
    public record Source(Long productId, String title, String tool) {
    }
}
