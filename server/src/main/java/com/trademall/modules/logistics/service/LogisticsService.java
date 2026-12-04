package com.trademall.modules.logistics.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.trademall.common.context.UserContext;
import com.trademall.common.exception.BizException;
import com.trademall.modules.logistics.entity.OrderLogisticsTrace;
import com.trademall.modules.logistics.mapper.OrderLogisticsTraceMapper;
import com.trademall.modules.trade.entity.TradeOrder;
import com.trademall.modules.trade.mapper.TradeOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 物流轨迹：买家查、商家追加。
 *
 * <p><b>轨迹不改变订单状态。</b>状态只由发货（PAID → SHIPPED）与确认收货（SHIPPED → COMPLETED）
 * 这两个动作推进，物流只是「包裹在哪」的旁证。让追加轨迹顺手改状态是个很自然的诱惑，
 * 但它会立刻破坏状态机的唯一性：商家补录一条三天前的轨迹，就该把已经 COMPLETED 的订单
 * 退回 SHIPPED 吗？答案是不该，而只要代码里有「追加轨迹时改状态」的分支，
 * 迟早会有人用它去绕过条件 UPDATE 的校验。
 *
 * <p><b>只有 SHIPPED / COMPLETED 能追加轨迹</b>：没发货就没有物流，这条规则写在
 * {@link OrderLogisticsTraceMapper#insertIfShipped} 的 SQL 条件里，而不是先查状态再插入 ——
 * 查与写之间订单可能正好被退款单改成 REFUNDED，只有 WHERE 里的状态条件能覆盖那一瞬间。
 * 这里额外读一次订单<b>只为了给出人话（404/403/状态不对）</b>，不作为并发正确性的依据。
 *
 * <p><b>不接真实快递公司 API</b>：接 API 要签约、要按单号轮询并缓存，而本项目的验收命令是
 * 「离线、不需要任何中间件」，接了也验不了。手工追加的代价是商家要自己抄，收益是这条链路
 * 完全离线可测；将来要接 API 时只是把「谁调用 append」换掉，表结构一行都不用动。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LogisticsService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final OrderLogisticsTraceMapper traceMapper;
    private final TradeOrderMapper orderMapper;

    /**
     * 买家查物流：<b>必须校验订单归属</b>。
     *
     * <p>只凭订单号就能看到别人的物流，等于把「谁买了什么、寄到哪、什么时候到」全公开 ——
     * 这是比订单详情更敏感的一层，因为轨迹里带着城市与时间，能拼出收件人的作息。
     * 所以这里和订单详情走同一套判定：不存在给 404，不是本人的给 403。
     */
    public Map<String, Object> tracesOfMine(String orderNo) {
        Long userId = requireUserId();
        TradeOrder order = requireOrder(orderNo);
        if (!userId.equals(order.getUserId())) {
            throw new BizException(403, "无权查看该订单的物流");
        }
        return viewOf(order, tracesOf(orderNo));
    }

    /**
     * 商家追加一条轨迹。
     *
     * <p>归属按订单自己的 {@code merchant_id} 判定（与发货同一条规则）：下单时已经保证一单只属于
     * 一个店铺，所以不需要顺着明细反查 SKU/SPU —— 那条链路会随商家改挂商品而漂移。
     */
    public Map<String, Object> append(String orderNo, LocalDateTime traceTime, String statusDesc,
                                      String location) {
        Long merchantId = requireUserId();
        String desc = normalizeRequired(statusDesc, OrderLogisticsTrace.STATUS_DESC_MAX_LENGTH, "状态描述");
        String place = normalizeOptional(location, OrderLogisticsTrace.LOCATION_MAX_LENGTH, "所在地");
        // 没填时间就用「现在」：商家最常见的操作是「刚扫完一单就录进来」，逼他手打一个当前时间是纯负担。
        // 但不能默默用 NOW() 覆盖一个填了的旧时间 —— 补录历史轨迹是常态，那条时间才是真的
        LocalDateTime time = traceTime == null ? LocalDateTime.now() : traceTime;

        TradeOrder order = requireOrder(orderNo);
        if (!merchantId.equals(order.getMerchantId())) {
            throw new BizException(403, "无权操作该订单");
        }
        // 人话先行：绝大多数失败是「这单还没发货」，让他看到这句而不是一个 0 行更新。
        // 真正的闸门是下面那条带状态条件的 INSERT —— 这一步拦不住并发，也不打算拦
        if (!isShipped(order.getStatus())) {
            throw new BizException("只有已发货的订单可以追加物流轨迹，当前状态：" + order.getStatus());
        }
        if (traceMapper.insertIfShipped(orderNo, time, desc, place) == 0) {
            // 读到「已发货」之后、写入之前，订单状态被改掉了（发货后退款会把订单置成 REFUNDED）
            throw new BizException("订单状态已变化，请刷新后重试");
        }
        log.info("追加物流轨迹 orderNo={}, merchantId={}, traceTime={}", orderNo, merchantId, time);
        return viewOf(order, tracesOf(orderNo));
    }

    /** 轨迹按时间<b>正序</b>：物流是一条从发货到签收的时间线，倒序读等于把故事讲反 */
    private List<OrderLogisticsTrace> tracesOf(String orderNo) {
        return traceMapper.selectList(Wrappers.<OrderLogisticsTrace>lambdaQuery()
                .eq(OrderLogisticsTrace::getOrderNo, orderNo)
                .orderByAsc(OrderLogisticsTrace::getTraceTime)
                // 同一秒内的两条轨迹（批量补录很常见）必须有稳定顺序，否则两次请求的返回顺序可能不同
                .orderByAsc(OrderLogisticsTrace::getId));
    }

    private Map<String, Object> viewOf(TradeOrder order, List<OrderLogisticsTrace> traces) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("orderNo", order.getOrderNo());
        vo.put("orderStatus", order.getStatus());
        // 快递信息挂在订单上（一单一次发货），轨迹挂在明细表上（一单多条事件）：
        // 两者分开暴露，前端才能画「杭州 → 上海 → 已签收」的线
        vo.put("expressCompany", order.getExpressCompany() == null ? "" : order.getExpressCompany());
        vo.put("trackingNo", order.getTrackingNo() == null ? "" : order.getTrackingNo());
        vo.put("shipTime", order.getShipTime() == null ? "" : order.getShipTime().format(TIME_FORMAT));
        vo.put("traces", traces.stream().map(this::traceToVO).toList());
        return vo;
    }

    private Map<String, Object> traceToVO(OrderLogisticsTrace trace) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", trace.getId());
        vo.put("traceTime", trace.getTraceTime() == null ? "" : trace.getTraceTime().format(TIME_FORMAT));
        vo.put("statusDesc", trace.getStatusDesc());
        vo.put("location", trace.getLocation() == null ? "" : trace.getLocation());
        vo.put("createTime", trace.getCreateTime() == null ? "" : trace.getCreateTime().format(TIME_FORMAT));
        return vo;
    }

    /** 与 RefundAmountCalculator 的「已发货」口径一致：货出库了就算，签收与否不影响 */
    private boolean isShipped(String status) {
        return TradeOrder.STATUS_SHIPPED.equals(status) || TradeOrder.STATUS_COMPLETED.equals(status);
    }

    private TradeOrder requireOrder(String orderNo) {
        TradeOrder order = orderNo == null ? null : orderMapper.selectOne(Wrappers.<TradeOrder>lambdaQuery()
                .eq(TradeOrder::getOrderNo, orderNo).last("limit 1"));
        if (order == null) {
            throw new BizException(404, "订单不存在");
        }
        return order;
    }

    private String normalizeRequired(String value, int maxLength, String label) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            throw new BizException(label + "不能为空");
        }
        if (trimmed.length() > maxLength) {
            throw new BizException(label + "不能超过 " + maxLength + " 字");
        }
        return trimmed;
    }

    private String normalizeOptional(String value, int maxLength, String label) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(label + "不能超过 " + maxLength + " 字");
        }
        return trimmed;
    }

    private Long requireUserId() {
        Long userId = UserContext.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }
}
