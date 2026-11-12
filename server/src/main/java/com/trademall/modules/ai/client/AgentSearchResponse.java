package com.trademall.modules.ai.client;

import java.util.List;

/**
 * Python Agent 的商品搜索结果。
 *
 * <p>字段全可空，且<b>不设默认值</b>：缺字段就是 null，绝不塞 0 冒充"真实的价格 / 库存 / 分数"。
 * {@code hits} 为 null 表示下游没给出命中列表（按失败处理），空列表才表示"确实没有匹配"——
 * 这两种语义由调用方区分，解析层不做归并。
 */
public record AgentSearchResponse(String query, List<Hit> hits, Integer indexed) {

    /** 一条命中：id 是商品 id，minPrice / skuCount 由目录侧聚合，score 是内存打分的相关度（不是金额）。 */
    public record Hit(Long id, String title, Integer minPrice, Integer skuCount, Double score) {
    }
}
