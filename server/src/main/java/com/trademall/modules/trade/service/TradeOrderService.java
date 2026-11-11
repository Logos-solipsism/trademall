package com.trademall.modules.trade.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.common.mq.MqEvents;
import com.trademall.common.mq.MqProducer;
import com.trademall.common.mq.MqTopics;
import com.trademall.modules.address.entity.UserAddress;
import com.trademall.modules.address.mapper.UserAddressMapper;
import com.trademall.modules.cart.entity.CartItem;
import com.trademall.modules.cart.mapper.CartItemMapper;
import com.trademall.modules.cart.vo.CartLineView;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 普通订单（从购物车结算，一单多 SKU）。
 *
 * <p>状态机：PENDING_PAY → PAID / CANCELLED / TIMEOUT，PAID → SHIPPED → COMPLETED，
 * 以及 PAID / SHIPPED / COMPLETED → REFUNDED（退款单驱动）。
 * 支付、用户取消、超时关单三件事都可能同一秒发生，所以每一次状态流转都用<b>条件 UPDATE</b>
 * （WHERE 里带 status），只有真的改动了那一行才继续做副作用（回补库存）。
 * 「先查再写」在这里是错的：查与写之间别人可能已经付过款了。
 *
 * <p>库存直接扣 product_sku.stock（条件 UPDATE：{@code WHERE stock >= quantity}），
 * 不做两段式预占。代价是「下单未支付期间库存被占着」，收益是没有一张中间表要维护 ——
 * 秒杀链路已经证明了预扣 + 回补这套在单库上够用。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TradeOrderService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    /** 「我的订单」一次最多返回多少条：不做分页，先按上限截断 */
    private static final int LIST_LIMIT = 50;

    private final TradeOrderMapper orderMapper;
    private final TradeOrderItemMapper itemMapper;
    private final CartItemMapper cartMapper;
    private final UserAddressMapper addressMapper;
    private final ProductSkuMapper skuMapper;
    private final MqProducer mqProducer;
    private final AfterSaleService afterSaleService;

    /** 普通订单的支付截止时间（秒），与延迟消息、兜底扫描共用同一个配置项 */
    @Value("${trademall.trade.order-timeout-seconds:1800}")
    private int orderTimeoutSeconds;

    /**
     * 从购物车结算下单。
     *
     * <p>整个方法一个事务：地址校验、明细快照、扣库存、清购物车行，任何一步失败全部回滚 ——
     * 特别是库存，条件 UPDATE 返回 0（某个规格被别人买光）时必须让<b>整单</b>失败，
     * 而不是「扣一半然后给用户一个残缺订单」。
     *
     * <p>延迟消息在<b>事务提交后</b>才发：事务回滚了就不该有关单消息，
     * 否则消费者会去关一张并不存在的订单。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createOrder(Long addressId) {
        Long userId = requireUserId();
        if (addressId == null) {
            throw new BizException("请选择收货地址");
        }

        // 1) 地址必须存在且属于当前用户：只按 id 查会让任何人拿别人的地址下单
        UserAddress address = addressMapper.selectOne(Wrappers.<UserAddress>lambdaQuery()
                .eq(UserAddress::getId, addressId)
                .eq(UserAddress::getUserId, userId));
        if (address == null) {
            throw new BizException("收货地址不存在或不属于当前用户");
        }

        // 2) 只结算勾选的行。联查已过滤掉 deleted=0 之外的脏数据，但「在售」要在业务层再判一次
        List<CartLineView> checked = cartMapper.selectCartLines(userId).stream()
                .filter(line -> line.getSelected() != null && line.getSelected() == 1)
                .toList();
        if (checked.isEmpty()) {
            throw new BizException("购物车里没有勾选的商品");
        }

        List<TradeOrderItem> items = new ArrayList<>(checked.size());
        long total = 0L;
        for (CartLineView line : checked) {
            requireOnSale(line);
            if (line.getQuantity() == null || line.getQuantity() <= 0) {
                throw new BizException("商品数量非法：" + label(line));
            }
            total += (long) line.getPrice() * line.getQuantity();
            items.add(snapshotOf(line));
        }
        if (total > Integer.MAX_VALUE) {
            throw new BizException("订单金额超出单笔上限");
        }

        // 一单只属于一个店铺：退款审批按订单的 merchant_id 判权限，混店就成了 A 店批 B 店的钱
        Long orderMerchantId = checked.get(0).getMerchantId();
        for (CartLineView line : checked) {
            if (line.getMerchantId() == null || !line.getMerchantId().equals(orderMerchantId)) {
                throw new BizException("购物车里包含多个店铺的商品，请分开结算");
            }
        }

        // 3) 订单主表：金额单位是「分」，不接优惠券与运费，pay_amount 恒等于 total_amount
        TradeOrder order = new TradeOrder();
        order.setOrderNo(TradeOrderNoGenerator.nextOrderNo(userId));
        order.setUserId(userId);
        order.setMerchantId(orderMerchantId);
        order.setTotalAmount((int) total);
        order.setPayAmount((int) total);
        order.setStatus(TradeOrder.STATUS_PENDING_PAY);
        order.setReceiverName(address.getReceiverName());
        order.setReceiverPhone(address.getReceiverPhone());
        order.setProvince(nullToEmpty(address.getProvince()));
        order.setCity(nullToEmpty(address.getCity()));
        order.setDistrict(nullToEmpty(address.getDistrict()));
        order.setDetail(address.getDetail());
        order.setVersion(0);
        order.setCreateTime(LocalDateTime.now());
        order.setUpdateTime(LocalDateTime.now());
        orderMapper.insert(order);

        for (TradeOrderItem item : items) {
            item.setOrderNo(order.getOrderNo());
            item.setCreateTime(LocalDateTime.now());
            itemMapper.insert(item);
        }

        // 4) 逐条条件扣减库存：任意一条扣不动就抛异常，让已经插入的订单与明细一起回滚
        for (CartLineView line : checked) {
            if (skuMapper.decreaseStock(line.getSkuId(), line.getQuantity()) == 0) {
                throw new BizException("规格库存不足：" + label(line));
            }
        }

        // 5) 只删本次结算的这几行：清空整辆车会把用户没勾选的商品一起删掉
        cartMapper.delete(Wrappers.<CartItem>lambdaQuery()
                .eq(CartItem::getUserId, userId)
                .in(CartItem::getSkuId, checked.stream().map(CartLineView::getSkuId).toList()));

        sendTimeoutMessageAfterCommit(order.getOrderNo());

        log.info("普通订单创建成功 orderNo={}, userId={}, amount={}, skuCount={}",
                order.getOrderNo(), userId, order.getTotalAmount(), items.size());
        return summaryOf(order, items.size());
    }

    /** 我的普通订单：只按当前用户过滤，时间倒序 */
    public List<Map<String, Object>> myOrders() {
        Long userId = requireUserId();
        return orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                        .eq(TradeOrder::getUserId, userId)
                        .orderByDesc(TradeOrder::getCreateTime)
                        .last("limit " + LIST_LIMIT))
                .stream().map(this::toVO).toList();
    }

    /** 商家：本店订单（按 merchant_id 过滤，时间倒序，同样按上限截断） */
    public List<Map<String, Object>> merchantOrders() {
        Long merchantId = requireUserId();
        return orderMapper.selectList(Wrappers.<TradeOrder>lambdaQuery()
                        .eq(TradeOrder::getMerchantId, merchantId)
                        .orderByDesc(TradeOrder::getCreateTime)
                        .last("limit " + LIST_LIMIT))
                .stream().map(this::toVO).toList();
    }

    /**
     * 商家发货：只有订单所属商家能发，且只有 PAID 能发。
     *
     * <p>归属判定用订单自己的 merchant_id —— 下单时已经保证一单只含一个店铺的商品，
     * 所以这里不需要再顺着明细反查 SKU/SPU（那条链路会随商家改挂商品而漂移）。
     *
     * <p>不加 @Transactional：单条条件 UPDATE 自带原子性，没有第二个写操作需要跟它同生共死。
     */
    public Map<String, Object> ship(String orderNo) {
        Long merchantId = requireUserId();
        TradeOrder order = findByOrderNo(orderNo);
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }
        if (!merchantId.equals(order.getMerchantId())) {
            throw new BizException(403, "无权操作该订单");
        }
        if (orderMapper.shipIfPaid(orderNo) == 0) {
            throw new BizException("只有已支付未发货的订单可以发货");
        }
        log.info("商家发货 orderNo={}, merchantId={}", orderNo, merchantId);
        return Map.of("orderNo", orderNo, "status", TradeOrder.STATUS_SHIPPED, "message", "已发货");
    }

    /**
     * 买家确认收货：只有订单本人能确认，且只有 SHIPPED 能确认。
     *
     * <p>同样不加 @Transactional：单条条件 UPDATE（WHERE status='SHIPPED'）推进状态，
     * 「重复点确认」拿不到第二行，自然成为幂等失败而不是把 COMPLETED 再改一遍。
     */
    public Map<String, Object> confirmReceipt(String orderNo) {
        Long userId = requireUserId();
        requireOwnedOrder(orderNo, userId, "无权操作该订单");
        if (orderMapper.confirmIfShipped(orderNo) == 0) {
            throw new BizException("只有已发货的订单可以确认收货");
        }
        log.info("买家确认收货 orderNo={}, userId={}", orderNo, userId);
        return Map.of("orderNo", orderNo, "status", TradeOrder.STATUS_COMPLETED, "message", "已确认收货");
    }

    /** 订单详情：必须校验归属 —— 只凭订单号就能读别人的订单是典型越权 */
    public Map<String, Object> detailOfMine(String orderNo) {
        Long userId = requireUserId();
        TradeOrder order = requireOwnedOrder(orderNo, userId, "无权查看该订单");
        Map<String, Object> vo = toVO(order);
        vo.put("items", itemsOf(orderNo).stream().map(this::itemToVO).toList());
        return vo;
    }

    /** 申请退款：入口在本服务，规则与审批全在 {@link AfterSaleService}（退款单是独立凭证） */
    public Map<String, Object> applyAfterSale(String orderNo, String reason) {
        return afterSaleService.apply(orderNo, reason);
    }

    /**
     * 模拟支付。
     *
     * <p>已支付再调用是<b>幂等</b>返回，不是报错：支付网关重试回调是常态。
     * 其余非 PENDING_PAY 状态一律拒绝 —— 被超时关单关掉的订单不能凭空复活。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> pay(String orderNo) {
        Long userId = requireUserId();
        TradeOrder order = requireOwnedOrder(orderNo, userId, "无权操作该订单");
        if (TradeOrder.STATUS_PAID.equals(order.getStatus())) {
            return Map.of("orderNo", orderNo, "status", order.getStatus(), "message", "订单已支付，无需重复支付");
        }
        if (!TradeOrder.STATUS_PENDING_PAY.equals(order.getStatus())) {
            throw new BizException("订单已关闭（" + order.getStatus() + "），无法支付");
        }
        String tradeNo = "PAY" + System.currentTimeMillis() + ThreadLocalRandom.current().nextInt(1000);
        if (orderMapper.payIfPending(orderNo, tradeNo) == 0) {
            // 条件更新 0 行：读完之后被超时关单或另一次支付抢先了
            throw new BizException("订单状态已变化，请刷新后查看");
        }
        log.info("普通订单支付成功 orderNo={}, tradeNo={}", orderNo, tradeNo);
        return Map.of("orderNo", orderNo, "status", TradeOrder.STATUS_PAID, "message", "支付成功");
    }

    /** 用户取消：只有 PENDING_PAY 可取消；回补库存只在条件更新真的改了那一行之后发生 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> cancel(String orderNo) {
        Long userId = requireUserId();
        TradeOrder order = requireOwnedOrder(orderNo, userId, "无权操作该订单");
        if (!TradeOrder.STATUS_PENDING_PAY.equals(order.getStatus())) {
            throw new BizException("只有待支付的订单可以取消（当前 " + order.getStatus() + "）");
        }
        if (orderMapper.cancelIfPending(orderNo) == 0) {
            throw new BizException("订单状态已变化，请刷新后查看");
        }
        restoreStock(orderNo);
        log.info("用户取消订单并回补库存 orderNo={}", orderNo);
        return Map.of("orderNo", orderNo, "status", TradeOrder.STATUS_CANCELLED, "message", "订单已取消");
    }

    /**
     * 超时关单（延迟消息消费者与兜底扫描共用）。
     *
     * <p>只有 PENDING_PAY → TIMEOUT 的条件更新返回 1 行才回补库存：
     * 已支付（PAID）或用户已取消（CANCELLED）的订单在这里命中 0 行，
     * 于是既不会被关掉，也不会把库存重复还回去。
     *
     * @return true 表示本次真的关掉了一单；false 表示订单已不在待支付状态
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean timeoutOrder(String orderNo) {
        TradeOrder order = findByOrderNo(orderNo);
        if (order == null) {
            log.warn("超时关单时订单不存在 orderNo={}", orderNo);
            return false;
        }
        if (orderMapper.timeoutIfPending(orderNo) == 0) {
            log.info("订单已不是待支付状态，关单跳过 orderNo={}, status={}", orderNo, order.getStatus());
            return false;
        }
        restoreStock(orderNo);
        log.info("普通订单超时关单并回补库存 orderNo={}", orderNo);
        return true;
    }

    private void restoreStock(String orderNo) {
        for (TradeOrderItem item : itemsOf(orderNo)) {
            skuMapper.increaseStock(item.getSkuId(), item.getQuantity());
        }
    }

    private void sendTimeoutMessageAfterCommit(String orderNo) {
        MqEvents.OrderTimeoutEvent event = new MqEvents.OrderTimeoutEvent(orderNo);
        // 延迟档位只能取 RocketMQ 支持的固定值（1s/5s/10s/…/30m），nearest 取「不小于」的那一档
        int delayLevel = MqProducer.nearestDelayLevel(orderTimeoutSeconds);
        Runnable send = () -> mqProducer.sendAsync(MqTopics.TRADE_ORDER_TIMEOUT, orderNo, event, delayLevel);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            // 没有事务上下文（单元测试 / 将来被非事务调用方复用）：直接发，不静默丢掉关单消息
            send.run();
        }
    }

    private void requireOnSale(CartLineView line) {
        if (line.getSkuStatus() == null || !ProductSku.STATUS_ON.equals(line.getSkuStatus())
                || line.getPrice() == null) {
            throw new BizException("商品已下架：" + label(line));
        }
        // product.status：1 在售，0 下架（product 实体没有暴露常量，这里按 schema 语义判断）
        if (line.getProductStatus() == null || line.getProductStatus() != 1) {
            throw new BizException("商品已下架：" + label(line));
        }
    }

    private TradeOrderItem snapshotOf(CartLineView line) {
        TradeOrderItem item = new TradeOrderItem();
        item.setSkuId(line.getSkuId());
        item.setProductId(line.getProductId());
        item.setSkuCode(nullToEmpty(line.getSkuCode()));
        item.setSpecDesc(nullToEmpty(line.getSpecDesc()));
        item.setPrice(line.getPrice());
        item.setQuantity(line.getQuantity());
        item.setItemAmount(line.getPrice() * line.getQuantity());
        return item;
    }

    private TradeOrder requireOwnedOrder(String orderNo, Long userId, String forbiddenMessage) {
        TradeOrder order = findByOrderNo(orderNo);
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }
        if (!userId.equals(order.getUserId())) {
            throw new BizException(403, forbiddenMessage);
        }
        return order;
    }

    private TradeOrder findByOrderNo(String orderNo) {
        return orderMapper.selectOne(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getOrderNo, orderNo).last("limit 1"));
    }

    private List<TradeOrderItem> itemsOf(String orderNo) {
        return itemMapper.selectList(Wrappers.<TradeOrderItem>lambdaQuery()
                .eq(TradeOrderItem::getOrderNo, orderNo)
                .orderByAsc(TradeOrderItem::getId));
    }

    private Map<String, Object> summaryOf(TradeOrder order, int skuCount) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("orderNo", order.getOrderNo());
        vo.put("status", order.getStatus());
        vo.put("totalAmount", order.getTotalAmount());
        vo.put("payAmount", order.getPayAmount());
        vo.put("skuCount", skuCount);
        vo.put("createTime", format(order.getCreateTime()));
        return vo;
    }

    private Map<String, Object> toVO(TradeOrder order) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("orderNo", order.getOrderNo());
        vo.put("totalAmount", order.getTotalAmount());
        vo.put("payAmount", order.getPayAmount());
        vo.put("status", order.getStatus());
        vo.put("receiverName", order.getReceiverName());
        vo.put("receiverPhone", order.getReceiverPhone());
        vo.put("province", order.getProvince());
        vo.put("city", order.getCity());
        vo.put("district", order.getDistrict());
        vo.put("detail", order.getDetail());
        vo.put("payTradeNo", order.getPayTradeNo());
        vo.put("payTime", format(order.getPayTime()));
        vo.put("shipTime", format(order.getShipTime()));
        vo.put("finishTime", format(order.getFinishTime()));
        vo.put("cancelTime", format(order.getCancelTime()));
        vo.put("cancelReason", order.getCancelReason());
        vo.put("createTime", format(order.getCreateTime()));
        // 支付截止时间：前端据此显示倒计时
        vo.put("payDeadline", order.getCreateTime() == null ? ""
                : order.getCreateTime().plusSeconds(orderTimeoutSeconds).format(TIME_FORMAT));
        return vo;
    }

    private Map<String, Object> itemToVO(TradeOrderItem item) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("skuId", item.getSkuId());
        vo.put("productId", item.getProductId());
        vo.put("skuCode", item.getSkuCode());
        vo.put("specDesc", item.getSpecDesc());
        vo.put("price", item.getPrice());
        vo.put("quantity", item.getQuantity());
        vo.put("itemAmount", item.getItemAmount());
        return vo;
    }

    private static String label(CartLineView line) {
        String spec = nullToEmpty(line.getSpecDesc());
        String code = nullToEmpty(line.getSkuCode());
        if (!spec.isBlank()) {
            return code.isBlank() ? spec : spec + "（" + code + "）";
        }
        return code.isBlank() ? "skuId=" + line.getSkuId() : code;
    }

    private static String format(LocalDateTime time) {
        return time == null ? "" : time.format(TIME_FORMAT);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
