package com.trademall.modules.agent.vo;

/**
 * 面向外部 Agent 服务的退款单（after_sale）快照。
 *
 * <p>退款进度是 AI 客服最高频的问题之一（"我的退款到哪了"），所以这一层必须能查；
 * 但同样只给结论性字段：单号、金额、原因、状态、退款时间。审核人等内部流转信息不外泄。
 *
 * <p>status 取值被锁死在 APPLIED / APPROVED / REJECTED / REFUNDED 四个上
 * （查询侧同样是白名单，见 {@code AgentCatalogQueryService}），
 * 让下游可以按这四个值穷举分支，而不用为"将来可能出现的第五种状态"留兜底。
 */
public record AgentAfterSaleVO(String afterSaleNo,
                               String orderNo,
                               Long userId,
                               Long merchantId,
                               Integer amount,
                               String reason,
                               String status,
                               String remark,
                               String refundTime,
                               String createTime) {
}
