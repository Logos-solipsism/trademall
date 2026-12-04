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
import com.trademall.modules.coupon.entity.CouponTemplate;
import com.trademall.modules.coupon.service.CouponAllocator;
import com.trademall.modules.coupon.service.CouponService;
import com.trademall.modules.sku.entity.ProductSku;
import com.trademall.modules.sku.mapper.ProductSkuMapper;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.entity.TradeOrderItem;
import com.trademall.modules.trade.mapper.TradeOrderItemMapper;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import com.trademall.modules.trade.stream.OrderStatusNotifier;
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
 * <p>金额三件套：{@code total_amount}（商品总额）/ {@code discount_amount}（券抵扣，不含运费）/
 * {@code freight_amount}（运费，不参与券），实付 {@code pay_amount = total − discount + freight}。
 * 运费定价见 {@link FreightAllocator}（只定价、不摊到行）；秒杀订单走的是另一条链路，完全不收运费。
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

    /** 快递公司最大长度：与 {@code trade_order.express_company VARCHAR(30)} 对齐 */
    private static final int EXPRESS_COMPANY_MAX_LENGTH = 30;

    /** 运单号最大长度：与 {@code trade_order.tracking_no VARCHAR(50)} 对齐 */
    private static final int TRACKING_NO_MAX_LENGTH = 50;

    private final TradeOrderMapper orderMapper;
    private final TradeOrderItemMapper itemMapper;
    private final CartItemMapper cartMapper;
    private final UserAddressMapper addressMapper;
    private final ProductSkuMapper skuMapper;
    private final MqProducer mqProducer;
    private final AfterSaleService afterSaleService;
    private final CouponService couponService;
    /** 订单状态变更的实时推送；推送失败绝不影响下单/支付/发货这些事实（见 OrderStatusNotifier 的注释） */
    private final OrderStatusNotifier statusNotifier;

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
        // 无券下单：userCouponId 为 null，下面这条路径不会进入任何优惠券分支（见 createOrderWithCoupon 的注释）
        return createOrderWithCoupon(addressId, null);
    }

    /**
     * 从购物车结算下单，可指定一张优惠券抵扣。
     *
     * <p><b>{@code userCouponId == null} 时，本方法与改动前的 {@code createOrder(Long)} 逐条等价</b>：
     * 同样的校验顺序、同样的库存扣减顺序、同样的清购物车范围、同样的关单消息投递时机。
     * 优惠券相关的一切都收在三处 {@code userCouponId != null} 的分支里，无券路径上一个都不会执行。
     *
     * <p>唯一的变化是<b>运费</b>（与券无关，两条路径都收）：商品总额满 9900 分免运费，
     * 否则加 1000 分进 pay_amount。运费为 0 时（以及历史上从未收过运费的老订单）金额与改动前逐字一致 ——
     * pay 仍恒等于 total、discount 仍恒为 0。
     *
     * <p>券在<b>订单与明细落库之后、扣库存之前</b>锁定，是刻意的顺序：
     * 整单在一个事务里，任何一步失败都会把券的锁定一起回滚；而把券放到最前面校验、
     * 放到落库之后才写状态，是为了让「券不可用」这类错误尽早抛出，不白插一条订单。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createOrderWithCoupon(Long addressId, Long userCouponId) {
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

        // 2.4) 运费：按<b>商品总额</b>定价，与券无关（券只抵商品金额，运费永不参与优惠）。
        // 满 9900 分（99 元）包邮，否则 1000 分（10 元）。门槛判定用 total 而不是实付：
        // 用实付判定等于"用券把订单压到线下再收一次运费"，用户领了券反被倒扣一笔。
        //
        // 运费不摊到行：它是加项，一次配送服务与件数无关，退款只可能是「整笔退」或「一分不退」。
        // 摊进去反而会让「退一箱的一半」莫名其妙退一半运费（见 FreightAllocator / RefundAmountCalculator）。
        int freight = FreightAllocator.freightOf(total);

        // 2.5) 优惠券：<b>只有带了券才会进入这一块</b>。无券路径上 discount 恒为 0、discountShares 恒为 null，
        // 下面的金额、状态、库存与消息投递全部与改动前一致。
        int discount = 0;
        int[] discountShares = null;
        if (userCouponId != null) {
            // 归属 / 状态 / 有效期 / 门槛：读校验只负责给出人话，并发正确性由后面 lock() 的条件 UPDATE 保证
            CouponTemplate template = couponService.requireUsable(userCouponId, userId, total);
            discount = template.getDiscountAmount();
            // 分摊按「行金额占总金额」比例、尾差归最后一行，逐分对得上订单总优惠
            discountShares = CouponAllocator.allocate(
                    items.stream().map(TradeOrderItem::getItemAmount).toList(), discount);
            for (int i = 0; i < items.size(); i++) {
                items.get(i).setDiscountAmount(discountShares[i]);
            }
        }

        // 3) 订单主表：金额单位是「分」
        //    pay_amount = total_amount − discount_amount + freight_amount
        // 三个数各自独立落库，而不是只存实付：退款按明细口径算、对账要能指出是哪一块错。
        // 包邮（freight == 0）且无券时，这行仍然等于改动前的样子：pay 恒等于 total。
        TradeOrder order = new TradeOrder();
        order.setOrderNo(TradeOrderNoGenerator.nextOrderNo(userId));
        order.setUserId(userId);
        order.setMerchantId(orderMerchantId);
        order.setTotalAmount((int) total);
        order.setPayAmount((int) total + freight);
        order.setDiscountAmount(0);
        order.setFreightAmount(freight);
        // 已退金额从 0 起算：部分退款靠它判断"商品钱退完了没有"，新单必须显式写 0
        order.setRefundedAmount(0);
        // 用了券才覆盖金额：无券时上面几行就是最终值（优惠为 0、实付 = 商品总额 + 运费）
        if (userCouponId != null) {
            order.setDiscountAmount(discount);
            order.setPayAmount((int) total - discount + freight);
            order.setUserCouponId(userCouponId);
        }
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

        // 3.5) 锁定券：条件 UPDATE（WHERE status='UNUSED' AND user_id=?），命中 0 行说明被别的订单抢先锁走，
        // 直接抛错让整单回滚 —— 券的锁定与订单在同一个事务里，不存在「订单落了但券没锁上」的中间态。
        if (userCouponId != null) {
            couponService.lock(userCouponId, userId, order.getOrderNo());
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
     * 快递信息与状态在同一条 UPDATE 里落库，所以也不会出现「已发货但运单号是空的」中间态。
     *
     * @param expressCompany 快递公司；与 trackingNo <b>成对</b>，两者都空表示「自送 / 无需物流」
     * @param trackingNo     运单号；与 expressCompany 成对
     */
    public Map<String, Object> ship(String orderNo, String expressCompany, String trackingNo) {
        Long merchantId = requireUserId();
        // 参数校验放在任何一次数据库访问之前：一对填错的快递信息不该先动订单状态再报错，
        // 那样商家看到的是「发货失败」，而库里已经是 SHIPPED —— 这种半成功最难收拾
        String[] express = requireExpressPair(expressCompany, trackingNo);
        String company = express[0];
        String tracking = express[1];

        TradeOrder order = findByOrderNo(orderNo);
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }
        if (!merchantId.equals(order.getMerchantId())) {
            throw new BizException(403, "无权操作该订单");
        }
        if (orderMapper.shipIfPaid(orderNo, company, tracking) == 0) {
            throw new BizException("只有已支付未发货的订单可以发货");
        }
        log.info("商家发货 orderNo={}, merchantId={}, expressCompany={}, trackingNo={}",
                orderNo, merchantId, company, tracking);
        // 推给买家而不是当前登录用户：这次请求的 UserContext 是商家，收消息的必须是订单所有者。
        // ship 没有事务（单条条件 UPDATE 自带原子性），notify 内部据此直接推，不会挂在空同步器上
        statusNotifier.notify(orderNo, order.getUserId(), TradeOrder.STATUS_SHIPPED);
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("orderNo", orderNo);
        vo.put("status", TradeOrder.STATUS_SHIPPED);
        vo.put("expressCompany", company);
        vo.put("trackingNo", tracking);
        vo.put("message", "已发货");
        return vo;
    }

    /**
     * 发货时的一对快递信息校验：<b>要么都填、要么都不填</b>。
     *
     * <p>为什么不允许「只填公司」或「只填单号」：只填公司的话买家拿着单号去查是空，
     * 只填单号的话他不知道去哪家查 —— 两种都是「看起来填了、实际查不到」的假数据，
     * 比干脆说「自送」更糟。两者都空是<b>合法的一种发货方式</b>（同城自送、虚拟商品），
     * 所以空不是错误，只有「填了一半」才是。
     *
     * <p>被否决的做法：在 DTO 上写 {@code @NotBlank} 约束。那会把「都空」也一起拒掉，
     * 等于逼商家为自送编一个假运单号 —— 校验的目的是拦住错数据，不是逼人编数据。
     *
     * @return 长度 2 的数组：[快递公司, 运单号]，两端都已 trim，空值统一成空串
     */
    private String[] requireExpressPair(String expressCompany, String trackingNo) {
        String company = expressCompany == null ? "" : expressCompany.trim();
        String tracking = trackingNo == null ? "" : trackingNo.trim();
        if (company.isEmpty() != tracking.isEmpty()) {
            throw new BizException("快递公司与运单号要么都填，要么都不填（都不填表示自送/无需物流）");
        }
        // 长度在这里挡住：DDL 里是 VARCHAR(30)/VARCHAR(50)，超长在 MySQL 上会直接报错或截断，
        // 截断了的运单号是查不到任何东西的脏数据，必须在入库前变成一句人话
        if (company.length() > EXPRESS_COMPANY_MAX_LENGTH) {
            throw new BizException("快递公司不能超过 " + EXPRESS_COMPANY_MAX_LENGTH + " 字");
        }
        if (tracking.length() > TRACKING_NO_MAX_LENGTH) {
            throw new BizException("运单号不能超过 " + TRACKING_NO_MAX_LENGTH + " 字");
        }
        return new String[]{company, tracking};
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
        statusNotifier.notify(orderNo, userId, TradeOrder.STATUS_COMPLETED);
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
        // 用了券的订单：LOCKED → USED。同一个事务里，核销失败则支付状态一并回滚，
        // 绝不会出现「钱收了、券还挂在锁定上」这种券永远退不回去的状态。
        if (order.getUserCouponId() != null) {
            couponService.consume(order.getUserCouponId(), userId, orderNo);
        }
        log.info("普通订单支付成功 orderNo={}, tradeNo={}", orderNo, tradeNo);
        // pay 是 @Transactional：这一行只是把推送<b>登记</b>到 afterCommit，
        // 券核销失败导致回滚时它根本不会执行 —— 用户不会收到一个不存在的"已支付"
        statusNotifier.notify(orderNo, userId, TradeOrder.STATUS_PAID);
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
        releaseCoupon(order);
        log.info("用户取消订单并回补库存 orderNo={}", orderNo);
        statusNotifier.notify(orderNo, userId, TradeOrder.STATUS_CANCELLED);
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
        releaseCoupon(order);
        log.info("普通订单超时关单并回补库存 orderNo={}", orderNo);
        // 超时关单由 MQ 消费者/兜底扫描触发，没有登录用户，收消息的人只能从订单上取
        statusNotifier.notify(orderNo, order.getUserId(), TradeOrder.STATUS_TIMEOUT);
        return true;
    }

    /**
     * 关单退券（用户取消与超时关单共用）。
     *
     * <p>只在订单确实用了券时才调用：{@code user_coupon_id} 为 null 的老订单不会碰到任何券逻辑。
     * 券已经被核销（USED）时 {@code CouponService#release} 命中 0 行并自然返回 ——
     * 那种情况下订单不可能是 PENDING_PAY，能走到这里的必然是一张还锁着的券。
     */
    private void releaseCoupon(TradeOrder order) {
        if (order.getUserCouponId() == null) {
            return;
        }
        couponService.release(order.getUserCouponId(), order.getUserId(), order.getOrderNo());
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
        // 显式写 0 而不是留给数据库默认值：无券订单「每一行都没有优惠」是业务事实，
        // 应该由代码写清楚、能被断言，而不是依赖一张表的 DEFAULT 恰好是 0
        item.setDiscountAmount(0);
        // 退款计数同样显式写 0：新单「一件都没退过」是业务事实，应该由代码写清楚、能被断言。
        // 可退余量完全由它推导（quantity − refunded_quantity），漏写会让新单看起来已经退过款
        item.setRefundedQuantity(0);
        item.setRefundedAmount(0);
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
        vo.put("discountAmount", order.getDiscountAmount() == null ? 0 : order.getDiscountAmount());
        vo.put("freightAmount", order.getFreightAmount() == null ? 0 : order.getFreightAmount());
        vo.put("skuCount", skuCount);
        vo.put("createTime", format(order.getCreateTime()));
        return vo;
    }

    private Map<String, Object> toVO(TradeOrder order) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("orderNo", order.getOrderNo());
        vo.put("totalAmount", order.getTotalAmount());
        vo.put("payAmount", order.getPayAmount());
        vo.put("discountAmount", order.getDiscountAmount() == null ? 0 : order.getDiscountAmount());
        // 运费与已退金额单独暴露：前端要能回答「这 10 块是什么」「已经退了多少」，
        // 而不是拿 pay_amount 反推（反推出来的差额分不清是券、运费还是退款）
        vo.put("freightAmount", order.getFreightAmount() == null ? 0 : order.getFreightAmount());
        vo.put("refundedAmount", order.getRefundedAmount() == null ? 0 : order.getRefundedAmount());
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
        // 快递两列与 ship_time 一起暴露：详情页要能直接回答「寄的哪家、单号多少」，
        // 而不是让买家去物流页里翻（没追加过轨迹时物流页是空的，但单号其实已经有了）
        vo.put("expressCompany", order.getExpressCompany() == null ? "" : order.getExpressCompany());
        vo.put("trackingNo", order.getTrackingNo() == null ? "" : order.getTrackingNo());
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
        vo.put("discountAmount", item.getDiscountAmount() == null ? 0 : item.getDiscountAmount());
        vo.put("refundedQuantity", item.getRefundedQuantity() == null ? 0 : item.getRefundedQuantity());
        vo.put("refundedAmount", item.getRefundedAmount() == null ? 0 : item.getRefundedAmount());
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
