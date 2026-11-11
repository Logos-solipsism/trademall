package com.trademall.modules.agent.vo;

import java.util.List;

/**
 * 面向外部 Agent 服务的商品详情：商品本体 + 在售 SKU。
 *
 * <p>下架 SKU 一律不出现。这不是"过滤得干净一点"的问题，而是正确性问题：
 * 下架 SKU 不可下单，AI 导购把它念给用户就是在承诺一个做不到的交易。
 *
 * @param skus 在售 SKU 列表，按 price ASC, id ASC 排序；没有则为空列表而非 null
 */
public record AgentProductDetailVO(Long id,
                                   String title,
                                   String description,
                                   Integer originPrice,
                                   String coverColor,
                                   Integer status,
                                   String createTime,
                                   List<AgentSkuVO> skus) {
}
