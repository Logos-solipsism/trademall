package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 售后退款：一单一条、整单退、商家审批。
 *
 * <p>三个刻意的取舍（都写在这，改之前先想清楚）：
 * <ol>
 *   <li><b>整单退</b>：金额恒等于订单 total_amount。部分退款要引入「退了哪几行、每行退多少」的
 *       状态机与对账口径，而本期没有优惠券/运费这类按整单摊销的金额，部分退款只会增加出错面。</li>
 *   <li><b>被拒后不可再申请</b>：REJECTED 是终态。退款单是<b>资金凭证</b>，
 *       允许对同一订单反复建单意味着同一次支付可能对应多张可打款的单据，重复打款的风险
 *       远大于「让买家自己重开一单」的便利；真需要复议走人工客服，不改这张表的状态。</li>
 *   <li><b>只有 PAID（未发货）退款才回补库存</b>：SHIPPED / COMPLETED 的货已经出库，
 *       「货在买家手上、库存又加回去」会让库存虚高，最终表现为超卖。
 *       退货入库是仓储流程（质检后人工上架），不是退款接口顺手能做的事。</li>
 * </ol>
 *
 * <p>并发：审批走 APPLIED → APPROVED → REFUNDED 两条条件 UPDATE，同一事务。
 * 两个商家同时点「通过」时，只有先命中 APPLIED 的那一次能往下走，另一次拿到 0 行抛
 * 「退款单状态已变化」—— 同一笔钱不会被打两次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AfterSaleService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final AfterSaleMapper afterSaleMapper;
    private final TradeOrderMapper orderMapper;
    private final TradeOrderItemMapper itemMapper;
    private final ProductSkuMapper skuMapper;

    /**
     * 买家申请退款。
     *
     * <p>可申请：PAID / SHIPPED / COMPLETED（钱已付、货可能还没到手）。
     * 不可申请：PENDING_PAY（还没付钱，取消订单即可）、CANCELLED / TIMEOUT（已关单）、
     * REFUNDED（已退过款，重复申请等于重复打款）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> apply(String orderNo, String reason) {
        Long userId = requireUserId();
        TradeOrder order = findOrder(orderNo);
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }
        if (!userId.equals(order.getUserId())) {
            throw new BizException(403, "无权操作该订单");
        }
        if (!isRefundableStatus(order.getStatus())) {
            throw new BizException("当前订单状态（" + order.getStatus() + "）不支持退款");
        }
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty()) {
            throw new BizException("请填写退款原因");
        }
        if (trimmed.length() > AfterSale.REASON_MAX_LENGTH) {
            throw new BizException("退款原因不能超过 " + AfterSale.REASON_MAX_LENGTH + " 字");
        }
        // 服务层前置校验：给用户一句人话，而不是让唯一索引抛 DuplicateKeyException
        if (findAfterSaleByOrderNo(orderNo) != null) {
            throw new BizException("该订单已提交过退款申请");
        }

        AfterSale afterSale = new AfterSale();
        afterSale.setAfterSaleNo(TradeOrderNoGenerator.nextAfterSaleNo(userId));
        afterSale.setOrderNo(orderNo);
        afterSale.setUserId(userId);
        // 退款单的商家是订单快照：下单时已保证一单只属于一个店铺，这里不再反查 SKU/SPU
        afterSale.setMerchantId(order.getMerchantId());
        // 整单退：金额取订单总额，不做部分退款
        afterSale.setAmount(order.getTotalAmount());
        afterSale.setReason(trimmed);
        afterSale.setStatus(AfterSale.STATUS_APPLIED);
        afterSale.setRemark("");
        afterSale.setVersion(0);
        afterSale.setCreateTime(LocalDateTime.now());
        afterSale.setUpdateTime(LocalDateTime.now());
        afterSaleMapper.insert(afterSale);

        log.info("退款申请已提交 afterSaleNo={}, orderNo={}, amount={}",
                afterSale.getAfterSaleNo(), orderNo, afterSale.getAmount());
        return toVO(afterSale);
    }

    /** 商家：本店收到的退款申请（按申请时间倒序） */
    public List<Map<String, Object>> merchantList() {
        Long merchantId = requireUserId();
        return afterSaleMapper.selectList(Wrappers.<AfterSale>lambdaQuery()
                        .eq(AfterSale::getMerchantId, merchantId)
                        .orderByDesc(AfterSale::getCreateTime))
                .stream().map(this::toVO).toList();
    }

    /**
     * 商家审批通过并模拟打款：同一事务内 APPLIED → APPROVED → REFUNDED，订单置 REFUNDED。
     *
     * <p>只有订单原本是 PAID（未发货）才逐条回补库存；SHIPPED / COMPLETED 不回补（货已出库）。
     * 回补发生在状态推进成功之后 —— 重复审批拿不到 APPROVED，也就不会重复加库存。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> approve(String afterSaleNo) {
        Long merchantId = requireUserId();
        AfterSale afterSale = requireOwnedAfterSale(afterSaleNo, merchantId);
        TradeOrder order = findOrder(afterSale.getOrderNo());
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }

        if (afterSaleMapper.approveIfApplied(afterSaleNo) == 0) {
            throw new BizException("退款单状态已变化，请刷新后重试");
        }
        if (afterSaleMapper.refundIfApproved(afterSaleNo) == 0) {
            throw new BizException("退款单状态已变化，请刷新后重试");
        }
        if (orderMapper.markRefunded(order.getOrderNo()) == 0) {
            // 订单在审批过程中被改成了不可退的状态（正常流程不会发生）：整笔回滚，不留半截数据
            throw new BizException("订单状态已变化，退款未完成");
        }
        if (TradeOrder.STATUS_PAID.equals(order.getStatus())) {
            for (TradeOrderItem item : itemsOf(order.getOrderNo())) {
                skuMapper.increaseStock(item.getSkuId(), item.getQuantity());
            }
            log.info("退款完成并回补库存（未发货） afterSaleNo={}, orderNo={}", afterSaleNo, order.getOrderNo());
        } else {
            log.info("退款完成但不回补库存（已发货/已完成，货已出库） afterSaleNo={}, orderNo={}, orderStatus={}",
                    afterSaleNo, order.getOrderNo(), order.getStatus());
        }
        return Map.of("afterSaleNo", afterSaleNo, "status", AfterSale.STATUS_REFUNDED,
                "orderNo", order.getOrderNo(), "amount", afterSale.getAmount());
    }

    /** 商家驳回：APPLIED → REJECTED，写入备注。REJECTED 是终态，之后不可再申请 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> reject(String afterSaleNo, String remark) {
        Long merchantId = requireUserId();
        requireOwnedAfterSale(afterSaleNo, merchantId);
        String trimmed = remark == null ? "" : remark.trim();
        if (trimmed.length() > AfterSale.REMARK_MAX_LENGTH) {
            throw new BizException("备注不能超过 " + AfterSale.REMARK_MAX_LENGTH + " 字");
        }
        if (afterSaleMapper.rejectIfApplied(afterSaleNo, trimmed) == 0) {
            throw new BizException("退款单状态已变化，请刷新后重试");
        }
        log.info("退款申请被驳回 afterSaleNo={}, remark={}", afterSaleNo, trimmed);
        return Map.of("afterSaleNo", afterSaleNo, "status", AfterSale.STATUS_REJECTED);
    }

    /**
     * 归属校验：退款单 → 订单 → 以订单自己的 merchant_id 判定。
     *
     * <p>订单在下单时就确定了唯一商家（跨店结算被拒），after_sale.merchant_id 只是它的快照；
     * 审批时以订单为准，不再顺着 明细→SKU→SPU 反查 —— 商家后来把商品改挂到别的店铺，
     * 也不会把「已经卖出去的那笔钱」的审批权跟着挪走。
     */
    private AfterSale requireOwnedAfterSale(String afterSaleNo, Long merchantId) {
        AfterSale afterSale = afterSaleMapper.selectOne(Wrappers.<AfterSale>lambdaQuery()
                .eq(AfterSale::getAfterSaleNo, afterSaleNo).last("limit 1"));
        if (afterSale == null) {
            throw new BizException(404, "退款单不存在");
        }
        TradeOrder order = findOrder(afterSale.getOrderNo());
        if (order == null) {
            // 订单不存在时按「无权处理」拒绝，不泄露退款单是否存在之外的信息
            throw new BizException(403, "无权处理该退款单");
        }
        if (order.getMerchantId() == null || !order.getMerchantId().equals(merchantId)) {
            throw new BizException(403, "无权处理该退款单");
        }
        return afterSale;
    }

    private List<TradeOrderItem> itemsOf(String orderNo) {
        return itemMapper.selectList(Wrappers.<TradeOrderItem>lambdaQuery()
                .eq(TradeOrderItem::getOrderNo, orderNo)
                .orderByAsc(TradeOrderItem::getId));
    }

    private TradeOrder findOrder(String orderNo) {
        return orderMapper.selectOne(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getOrderNo, orderNo).last("limit 1"));
    }

    private AfterSale findAfterSaleByOrderNo(String orderNo) {
        return afterSaleMapper.selectOne(Wrappers.<AfterSale>lambdaQuery()
                .eq(AfterSale::getOrderNo, orderNo).last("limit 1"));
    }

    private static boolean isRefundableStatus(String status) {
        return TradeOrder.STATUS_PAID.equals(status)
                || TradeOrder.STATUS_SHIPPED.equals(status)
                || TradeOrder.STATUS_COMPLETED.equals(status);
    }

    private Map<String, Object> toVO(AfterSale afterSale) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("afterSaleNo", afterSale.getAfterSaleNo());
        vo.put("orderNo", afterSale.getOrderNo());
        vo.put("amount", afterSale.getAmount());
        vo.put("reason", afterSale.getReason());
        vo.put("status", afterSale.getStatus());
        vo.put("remark", afterSale.getRemark());
        vo.put("refundTime", afterSale.getRefundTime() == null ? "" : afterSale.getRefundTime().format(TIME_FORMAT));
        vo.put("createTime", afterSale.getCreateTime() == null ? "" : afterSale.getCreateTime().format(TIME_FORMAT));
        return vo;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
