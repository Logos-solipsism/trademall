package com.trademall.modules.agent.vo;

import java.util.List;

/**
 * 面向外部 Agent 服务的普通订单（trade_order）快照。
 *
 * <p><b>这里没有收货人姓名、手机号、省市区、详细地址，而且是永远不会有。</b>
 * 数据源 {@code TradeOrder} 上那七个字段一个都没映射过来，理由有三条：
 * <ol>
 *   <li>下游是<b>外部</b>服务，它拿到的令牌只该让它知道"这单买了什么、到哪一步了"；</li>
 *   <li>AI 客服的全部问题（"发货了吗""买了什么""多少钱"）都不需要地址，给了就是纯风险；</li>
 *   <li>字段不存在的脱敏是结构性的：将来有人想"顺手加个地址"，必须改 record 组件名，
 *       会撞上 {@code AgentSensitiveFieldTest} 的反射断言，而不是悄悄多出一个 JSON 键。</li>
 * </ol>
 *
 * <p>时间字段统一 ISO_LOCAL_DATE_TIME 字符串，未发生（如未支付）时输出空串 "",
 * 与既有 {@code AgentOrderVO} 保持一致 —— 下游同一套解析逻辑能吃两种订单。
 *
 * @param items 商品明细，按订单号一次批量查回后分组，不会为每单回查
 */
public record AgentTradeOrderVO(String orderNo,
                                Long userId,
                                Long merchantId,
                                Integer totalAmount,
                                Integer payAmount,
                                String status,
                                String createTime,
                                String payTime,
                                String shipTime,
                                String finishTime,
                                List<AgentTradeOrderItemVO> items) {
}
