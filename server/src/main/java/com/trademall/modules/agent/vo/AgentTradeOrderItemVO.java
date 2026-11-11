package com.trademall.modules.agent.vo;

/**
 * 普通订单里的商品明细行。
 *
 * <p>明细是"客服从订单号能不能答出买了什么"的最小完整集：谁（skuId/productId）、
 * 哪款（skuCode/specDesc）、多少钱几件（price/quantity/itemAmount）。
 * 收货信息刻意不出现在这里 —— 明细与隐私无关，混进来只会让脱敏边界变模糊。
 */
public record AgentTradeOrderItemVO(Long skuId,
                                    Long productId,
                                    String skuCode,
                                    String specDesc,
                                    Integer price,
                                    Integer quantity,
                                    Integer itemAmount) {
}
