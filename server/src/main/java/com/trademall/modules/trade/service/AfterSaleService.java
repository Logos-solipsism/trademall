package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.AfterSale;
import com.trademall.modules.trade.entity.RefundItem;
import com.trademall.modules.trade.entity.RefundOrder;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.AfterSaleMapper;
import com.trademall.modules.trade.mapper.RefundItemMapper;
import com.trademall.modules.trade.mapper.RefundOrderMapper;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import com.trademall.modules.trade.stream.OrderStatusNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 售后退款：一单一条、整单退、商家审批。
 *
 * <p>两条退款链路并存，<b>各有各的表、各有各的行数不变量</b>：
 * <ul>
 *   <li><b>整单退</b>（{@code after_sale}，本类下半部分）：一单一条，{@code uk_order_no} 保证；
 *       金额恒等于订单实付；行为与引入部分退款之前逐字一致。</li>
 *   <li><b>部分退款</b>（{@code refund_order} + {@code refund_item}，{@link #applyPartial} 起）：
 *       按行按件退，一单可有多张；金额按<b>分摊后的实付</b>退（见 {@link RefundAmountCalculator}），
 *       运费按「整单退完且未发货」才退。</li>
 * </ul>
 * 两者刻意不合并：after_sale 上的唯一索引是「同一笔钱不会被打两次」的数据库兜底，
 * 部分退款天然一单多张，拆掉这条索引等于把老路径的保护也一起拆了。
 *
 * <p>三个刻意的取舍（都写在这，改之前先想清楚）：
 * <ol>
 *   <li><b>整单退的金额口径是订单实付</b>（{@code total_amount + freight_amount}）：
 *       退款要按明细口径算、运费要按规则判定 ——那套在部分退款里。</li>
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
    private final RefundOrderMapper refundOrderMapper;
    private final RefundItemMapper refundItemMapper;
    /** 订单状态变更的实时推送；退款审批成功与否只由数据库状态决定，推送失败不回滚任何一笔钱 */
    private final OrderStatusNotifier statusNotifier;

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
        // 整单退：金额取订单实付（商品总额 + 运费），不做部分退款。
        // 运费要退：整单撤销等于这次交易没发生过，未发货时配送服务还没开始；
        // 已发货的情况这里同样整笔退还 —— 这是引入运费之前就定下的口径（当时 pay_amount == total_amount），
        // 现在改成 + freight 只是让「金额恒等于订单实付」这条不变量继续成立，没有改变任何既有行为。
        afterSale.setAmount(order.getTotalAmount() + freightOf(order));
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
        // 推送登记在 afterCommit：审批事务若因"退款超出行实付"之类的原因回滚，
        // 用户就不会收到一条钱其实没退的"已退款"
        statusNotifier.notify(order.getOrderNo(), order.getUserId(), TradeOrder.STATUS_REFUNDED);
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


    // ==================== 部分退款（refund_order + refund_item） ====================

    /**
     * 买家申请部分退款：退哪一行、退几件。
     *
     * <p><b>可退余量的并发安全全压在这一步的条件 UPDATE 上</b>（{@code TradeOrderItemMapper#reserveRefundQuantity}）：
     * 申请时就用 {@code WHERE quantity - refunded_quantity >= n} 占住件数，而不是等审批才占。
     * 20 个请求同时退 1 件时，数据库对同一行的加减是串行的 —— 第一个把 {@code refunded_quantity}
     * 从 0 改成 1，其余 19 个的 WHERE 不再成立，全部命中 0 行并在这里抛「可退余量不足」。
     *
     * <p>为什么占位在申请而不是审批：要保证的是「同一件货不会同时出现在两张待审批的退款单里」。
     * 放到审批才占，两张单都能申请成功，谁先批谁拿走 —— 后批的那张是<b>合法</b>的申请却退不了，
     * 用户会看到「我明明申请通过了却没退钱」。驳回时再把占位原样放回去（{@link #releaseReserved}）。
     *
     * <p>金额口径见 {@link RefundAmountCalculator}：按<b>分摊后的实付</b>退，不按原价退；
     * 运费只有「整单退完且未发货」才整笔退。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> applyPartial(String orderNo, PartialRefundRequest request) {
        Long userId = requireUserId();
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw new BizException("请选择要退款的商品");
        }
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
        String reason = validateReason(request.reason());

        // 明细按订单读一次：下面的件数/金额校验全部以库里的快照为准，不信请求体里带的任何金额
        Map<Long, TradeOrderItem> itemsById = new LinkedHashMap<>();
        for (TradeOrderItem item : itemsOf(orderNo)) {
            itemsById.put(item.getId(), item);
        }

        String refundNo = TradeOrderNoGenerator.nextRefundNo(userId);
        List<RefundItem> details = new ArrayList<>(request.items().size());
        int goodsTotal = 0;
        for (PartialRefundRequest.ItemLine line : request.items()) {
            if (line == null || line.orderItemId() == null) {
                throw new BizException("退款明细缺少订单行 ID");
            }
            TradeOrderItem item = itemsById.get(line.orderItemId());
            if (item == null) {
                // 不泄露「这一行属于哪张订单」：不存在的行与别人订单的行给同一句人话
                throw new BizException("订单明细不存在：" + line.orderItemId());
            }
            if (line.quantity() == null || line.quantity() <= 0) {
                throw new BizException("退款件数必须大于 0");
            }
            int quantity = line.quantity();
            // 已占位件数（不是已打款金额）：见 RefundAmountCalculator 的说明 ——
            // 两张待审批的单各退一件时，按"已退金额"切分会让后一笔把前一笔的钱再算一遍
            int refundedQty = item.getRefundedQuantity() == null ? 0 : item.getRefundedQuantity();
            int discount = item.getDiscountAmount() == null ? 0 : item.getDiscountAmount();

            // 先算钱（纯函数，不碰库）：算不出来就别占位 —— 占位是要落库的
            int amount = RefundAmountCalculator.refundGoods(item.getPrice(), item.getQuantity(),
                    discount, refundedQty, quantity);

            // 再占位：条件 UPDATE 是这条链路唯一的并发闸门。返回 0 行 = 余量不够
            if (itemMapper.reserveRefundQuantity(item.getId(), quantity) == 0) {
                throw new BizException("可退余量不足（第 " + item.getId() + " 行剩余 "
                        + (item.getQuantity() - refundedQty) + " 件）");
            }

            RefundItem detail = new RefundItem();
            detail.setRefundNo(refundNo);
            detail.setOrderNo(orderNo);
            detail.setOrderItemId(item.getId());
            detail.setSkuId(item.getSkuId());
            detail.setQuantity(quantity);
            detail.setAmount(amount);
            detail.setCreateTime(LocalDateTime.now());
            details.add(detail);
            goodsTotal += amount;
        }

        // 运费：只有「这一单剩下的商品本来就全退完了」且「订单没发货」时才整笔退。
        // 判定放在落库前，因为它是退款单金额的一部分（amount = goods + freight），必须一起写进去
        boolean wholeOrderDone = wholeOrderWillBeRefunded(itemsById.values(), request.items());
        int freightBack = RefundAmountCalculator.refundFreight(
                order.getFreightAmount() == null ? 0 : order.getFreightAmount(),
                isShipped(order.getStatus()), wholeOrderDone);

        RefundOrder refund = new RefundOrder();
        refund.setRefundNo(refundNo);
        refund.setOrderNo(orderNo);
        refund.setUserId(userId);
        // 商家跟订单走：一单只含一个店铺的商品，这里不反查 SKU/SPU（同整单退的理由）
        refund.setMerchantId(order.getMerchantId());
        refund.setGoodsAmount(goodsTotal);
        refund.setFreightAmount(freightBack);
        refund.setAmount(goodsTotal + freightBack);
        refund.setReason(reason);
        refund.setStatus(RefundOrder.STATUS_APPLIED);
        refund.setRemark("");
        refund.setVersion(0);
        refund.setCreateTime(LocalDateTime.now());
        refund.setUpdateTime(LocalDateTime.now());
        refundOrderMapper.insert(refund);

        for (RefundItem detail : details) {
            refundItemMapper.insert(detail);
        }

        log.info("部分退款申请已提交 refundNo={}, orderNo={}, goodsAmount={}, freightAmount={}, lineCount={}",
                refundNo, orderNo, goodsTotal, freightBack, details.size());
        return toVO(refund);
    }

    /** 商家：本店收到的部分退款申请（按申请时间倒序） */
    public List<Map<String, Object>> merchantRefundList() {
        Long merchantId = requireUserId();
        return refundOrderMapper.selectList(Wrappers.<RefundOrder>lambdaQuery()
                        .eq(RefundOrder::getMerchantId, merchantId)
                        .orderByDesc(RefundOrder::getCreateTime))
                .stream().map(this::toVO).toList();
    }

    /**
     * 商家审批通过部分退款：同一事务内 APPLIED → APPROVED → REFUNDED，然后按结果决定订单状态。
     *
     * <p>顺序是刻意的：
     * <ol>
     *   <li>退款单自己的两条条件 UPDATE —— 先保证「这一笔钱只打一次」，重复审批拿不到 APPROVED；</li>
     *   <li>把这一笔累加到订单 {@code refunded_amount}（数据库原子加法，两张单并发审批不会互相覆盖）；</li>
     *   <li>把每一笔明细累加到对应行的 {@code refunded_amount}，带
     *       {@code refunded_amount + ? <= item_amount - discount_amount} 上界 —— 这是「退不超」的第二道闸；</li>
     *   <li>商品钱退光了才把订单置 REFUNDED（结果条件，不是过程条件）。</li>
     * </ol>
     *
     * <p>库存回补：与整单退同一条规矩 —— 只有订单原本是 PAID（未发货）才逐条回补；
     * SHIPPED / COMPLETED 的货已经出库，加回去会让库存虚高，最终表现为超卖。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> approvePartial(String refundNo) {
        Long merchantId = requireUserId();
        RefundOrder refund = requireOwnedRefund(refundNo, merchantId);
        TradeOrder order = findOrder(refund.getOrderNo());

        if (refundOrderMapper.approveIfApplied(refundNo) == 0) {
            throw new BizException("退款单状态已变化，请刷新后重试");
        }
        if (refundOrderMapper.refundIfApproved(refundNo) == 0) {
            throw new BizException("退款单状态已变化，请刷新后重试");
        }

        // 订单级已退金额：交给数据库做 refunded_amount = refunded_amount + ?（原子读改写）
        int goodsAmount = refund.getGoodsAmount() == null ? 0 : refund.getGoodsAmount();
        int freightAmount = refund.getFreightAmount() == null ? 0 : refund.getFreightAmount();
        refundOrderMapper.accumulateOrderRefunded(order.getOrderNo(), goodsAmount + freightAmount);

        for (RefundItem detail : refundItemsOf(refundNo)) {
            if (itemMapper.accumulateRefundAmount(detail.getOrderItemId(), detail.getAmount()) == 0) {
                // 上界条件挡住了：这一行累计退掉的钱超过了它真正付掉的钱（口径漂移或脏数据）。
                // 整笔回滚，宁可让商家重试也不把多出来的钱付出去
                throw new BizException("退款金额超出该行实付，退款未完成");
            }
            if (TradeOrder.STATUS_PAID.equals(order.getStatus())) {
                skuMapper.increaseStock(detail.getSkuId(), detail.getQuantity());
            }
        }

        // 商品钱退光了才置 REFUNDED。部分退款时这里命中 0 行是正常结果，不抛错：
        // 订单保持原状态（PAID / SHIPPED / COMPLETED），已退金额记在 refunded_amount 上
        boolean fullyRefunded = refundOrderMapper.markOrderRefundedIfFullyRefunded(order.getOrderNo()) > 0;
        if (fullyRefunded) {
            log.info("部分退款完成，订单商品钱已退光 refundNo={}, orderNo={}", refundNo, order.getOrderNo());
            // 只有真的置成 REFUNDED 才推：部分退款未退光时订单状态没变，
            // 推一帧"状态没变"的通知只会让前端把同一行重渲染一遍
            statusNotifier.notify(order.getOrderNo(), order.getUserId(), TradeOrder.STATUS_REFUNDED);
        } else {
            log.info("部分退款完成，订单保持原状态 refundNo={}, orderNo={}, orderStatus={}",
                    refundNo, order.getOrderNo(), order.getStatus());
        }
        return Map.of("refundNo", refundNo, "status", RefundOrder.STATUS_REFUNDED,
                "orderNo", order.getOrderNo(), "amount", refund.getAmount(),
                "orderStatus", fullyRefunded ? TradeOrder.STATUS_REFUNDED : order.getStatus());
    }

    /**
     * 商家驳回部分退款：APPLIED → REJECTED，并<b>把申请时占住的件数放回去</b>。
     *
     * <p>放回必须在状态推进成功之后：先放回再改状态，一旦状态推进失败就放回了两遍，
     * 可退余量凭空变大 —— 那是能退超的口子。反过来（先推进、后放回）最坏只是这几件暂时退不了，
     * 客服能手工修正；两种失败的代价不对称，所以顺序不能反。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> rejectPartial(String refundNo, String remark) {
        Long merchantId = requireUserId();
        requireOwnedRefund(refundNo, merchantId);
        String trimmed = remark == null ? "" : remark.trim();
        if (trimmed.length() > RefundOrder.REMARK_MAX_LENGTH) {
            throw new BizException("备注不能超过 " + RefundOrder.REMARK_MAX_LENGTH + " 字");
        }
        if (refundOrderMapper.rejectIfApplied(refundNo, trimmed) == 0) {
            throw new BizException("退款单状态已变化，请刷新后重试");
        }
        releaseReserved(refundNo);
        log.info("部分退款申请被驳回 refundNo={}, remark={}", refundNo, trimmed);
        return Map.of("refundNo", refundNo, "status", RefundOrder.STATUS_REJECTED);
    }

    /** 驳回时把申请阶段占住的件数逐行放回去 */
    private void releaseReserved(String refundNo) {
        for (RefundItem detail : refundItemsOf(refundNo)) {
            if (itemMapper.releaseRefundQuantity(detail.getOrderItemId(), detail.getQuantity()) == 0) {
                // 不抛错：状态已经推进成功，这里抛错会把驳回一起回滚。
                // 命中 0 行说明占位早已被别处放开（脏数据），记日志等人查 —— 最坏只是这几件暂时退不了
                log.warn("驳回释放退款占位命中 0 行（数据可能不一致）refundNo={}, orderItemId={}",
                        refundNo, detail.getOrderItemId());
            }
        }
    }

    /**
     * 归属校验：退款单 → 订单 → 以订单自己的 merchant_id 判定（与整单退同一条规矩）。
     *
     * <p>退款单上的 merchant_id 只是快照：商家后来把商品改挂到别的店铺，
     * 也不会把「已经卖出去的那笔钱」的审批权跟着挪走。
     */
    private RefundOrder requireOwnedRefund(String refundNo, Long merchantId) {
        RefundOrder refund = refundOrderMapper.selectOne(Wrappers.<RefundOrder>lambdaQuery()
                .eq(RefundOrder::getRefundNo, refundNo).last("limit 1"));
        if (refund == null) {
            throw new BizException(404, "退款单不存在");
        }
        TradeOrder order = findOrder(refund.getOrderNo());
        if (order == null) {
            throw new BizException(403, "无权处理该退款单");
        }
        if (order.getMerchantId() == null || !order.getMerchantId().equals(merchantId)) {
            throw new BizException(403, "无权处理该退款单");
        }
        return refund;
    }

    private List<RefundItem> refundItemsOf(String refundNo) {
        return refundItemMapper.selectList(Wrappers.<RefundItem>lambdaQuery()
                .eq(RefundItem::getRefundNo, refundNo)
                .orderByAsc(RefundItem::getId));
    }

    /**
     * 这次申请之后，整单商品是否全部退光。
     *
     * <p>只用来判定「运费退不退」，看件数不看钱：每行的
     * {@code 已占位 + 本次 >= quantity} 即该行退光；所有行都退光才算整单退光。
     * 判定依据是<b>占位</b>而不是已打款金额，因为同一件货不可能同时出现在两张待审批的单里
     * （申请时就占位了），所以「占位满」与「事实上的全退」在这里等价。
     */
    private boolean wholeOrderWillBeRefunded(Iterable<TradeOrderItem> allItems,
                                             List<PartialRefundRequest.ItemLine> lines) {
        Map<Long, Integer> thisRound = new LinkedHashMap<>();
        for (PartialRefundRequest.ItemLine line : lines) {
            if (line != null && line.orderItemId() != null && line.quantity() != null) {
                thisRound.merge(line.orderItemId(), line.quantity(), Integer::sum);
            }
        }
        for (TradeOrderItem item : allItems) {
            int reserved = item.getRefundedQuantity() == null ? 0 : item.getRefundedQuantity();
            int pending = thisRound.getOrDefault(item.getId(), 0);
            if (reserved + pending < item.getQuantity()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isShipped(String status) {
        return TradeOrder.STATUS_SHIPPED.equals(status) || TradeOrder.STATUS_COMPLETED.equals(status);
    }

    /** 退款原因的空/超长校验在两条链路上共用同一套文案 */
    private static String validateReason(String reason) {
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty()) {
            throw new BizException("请填写退款原因");
        }
        if (trimmed.length() > RefundOrder.REASON_MAX_LENGTH) {
            throw new BizException("退款原因不能超过 " + RefundOrder.REASON_MAX_LENGTH + " 字");
        }
        return trimmed;
    }

    private Map<String, Object> toVO(RefundOrder refund) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("refundNo", refund.getRefundNo());
        vo.put("orderNo", refund.getOrderNo());
        vo.put("amount", refund.getAmount());
        vo.put("goodsAmount", refund.getGoodsAmount());
        vo.put("freightAmount", refund.getFreightAmount());
        vo.put("reason", refund.getReason());
        vo.put("status", refund.getStatus());
        vo.put("remark", refund.getRemark());
        vo.put("refundTime", refund.getRefundTime() == null ? "" : refund.getRefundTime().format(TIME_FORMAT));
        vo.put("createTime", refund.getCreateTime() == null ? "" : refund.getCreateTime().format(TIME_FORMAT));
        return vo;
    }

    /**
     * 部分退款申请入参：只收「退哪一行 + 几件」，<b>不收金额</b>。
     *
     * <p>金额一律由服务端按订单快照算（{@link RefundAmountCalculator}）：
     * 让调用方传金额，等于把「退多少钱」的决定权交给客户端。
     */
    public record PartialRefundRequest(String reason, List<ItemLine> items) {
        public record ItemLine(Long orderItemId, Integer quantity) {
        }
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

    /** 订单运费：老订单（无该列时建的）读出来是 null，按 0 算 —— 行为与改动前一致 */
    private static int freightOf(TradeOrder order) {
        return order.getFreightAmount() == null ? 0 : order.getFreightAmount();
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
