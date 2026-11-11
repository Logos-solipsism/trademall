package com.trademall.modules.agent.vo;

/**
 * 面向外部 Agent 服务的 SKU 快照。
 *
 * <p>只放"下游建索引/答客户问"真正需要的字段：身份（skuId/skuCode）、规格描述、价格、库存。
 * <b>不放</b> specJson、lockedStock、version、deleted —— 前者是内部渲染用的结构，
 * 后三者是实现细节（版本号、锁库存、逻辑删除位），外部服务拿到只会误用。
 *
 * @param skuId    SKU 主键
 * @param skuCode  SKU 编码
 * @param specDesc 规格的中文描述（如"黑色 128G"）
 * @param price    售价（分）
 * @param stock    可售库存
 */
public record AgentSkuVO(Long skuId,
                         String skuCode,
                         String specDesc,
                         Integer price,
                         Integer stock) {
}
