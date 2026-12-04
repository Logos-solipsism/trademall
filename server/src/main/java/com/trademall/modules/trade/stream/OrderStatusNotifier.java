package com.trademall.modules.trade.stream;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 订单状态变更的推进入口：{@code notify(orderNo, userId, status)}。
 *
 * <p><b>为什么必须等事务提交之后才推（afterCommit）</b>：
 * 状态变更和推送如果在同一个事务里，用户可能在事务<b>回滚之前</b>就收到「已发货」。
 * 而回滚恰恰是这条链路上最需要被隐藏的一次失败 —— 库存没扣动、券没核销、条件 UPDATE 命中 0 行，
 * 都会让事务整体回滚，此时数据库里订单还是 {@code PAID}，用户手机上却躺着一条「商家已发货」。
 * 这类「推送与账本不一致」没有任何办法回收：消息已经送到浏览器了。
 * 所以这里把推送注册成 {@link TransactionSynchronization#afterCommit()}：
 * 提交了才推，回滚了什么都不发生。没有事务上下文时（单元测试、非事务调用方）直接推。
 *
 * <p><b>为什么推送失败绝不能往外抛</b>：
 * 推送是<b>观测性副作用</b>，订单状态是<b>事实</b>。一条断掉的连接不该让一单已经付成功的钱回滚，
 * 也不该让商家看到「发货失败」而库里的状态其实已经是 SHIPPED。
 * 于是本类的所有异常路径都只记日志：{@code afterCommit} 里抛异常会顺着提交链路冒到调用方，
 * 事务已提交但接口返回 500，是最难解释的一种结果。
 *
 * <p><b>不做跨实例</b>：见 {@link OrderStreamRegistry} 类注释里的「已知边界」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderStatusNotifier {

    private final OrderStreamRegistry registry;

    /**
     * 订单状态变更后调用：把一帧 {@code order_status} 推给<b>订单所有者</b>。
     *
     * <p>{@code userId} 走参数而不是 {@code UserContext}：这个方法的调用方不一定是被推送的那个人 ——
     * 商家发货时当前登录的是商家，要推的却是买家。用户身份在这里只能是订单上的 {@code user_id}。
     *
     * @param orderNo 订单号，前端据此定位要更新哪一行
     * @param userId  订单所有者（{@code trade_order.user_id}）
     * @param status  变更后的状态，取值见 {@code TradeOrder.STATUS_*}
     */
    public void notify(String orderNo, Long userId, String status) {
        if (orderNo == null || userId == null || status == null) {
            // 参数不全就不推：宁可少一帧，也不要推一帧前端无法解释的数据
            return;
        }
        if (isTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deliver(orderNo, userId, status);
                }
            });
            return;
        }
        // 没有事务上下文：说明这次状态变更本身就是一条自带原子性的条件 UPDATE（例如 ship），
        // 提交与否不由这里决定，直接推即可
        deliver(orderNo, userId, status);
    }

    /**
     * 真正把帧推出去。{@code ts} 取<b>推送时刻</b>而不是 {@code notify} 时刻：
     * 前端拿它做「这条消息有多新」的判断，等事务提交等到什么时候都该算在新鲜度里。
     */
    private void deliver(String orderNo, Long userId, String status) {
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "order_status");
            frame.put("orderNo", orderNo);
            frame.put("status", status);
            frame.put("ts", System.currentTimeMillis());
            int delivered = registry.push(userId, frame);
            log.debug("订单状态推送 orderNo={}, userId={}, status={}, 送达连接数={}",
                    orderNo, userId, status, delivered);
        } catch (Exception e) {
            // 吞掉：推送是观测，不是事实。这里抛出去会让 afterCommit 把异常带回提交链路，
            // 表现为"事务已提交、接口却报错"—— 订单成功而用户看到失败，比不推更糟
            log.warn("订单状态推送失败（不影响主流程） orderNo={}, userId={}, status={}, cause={}",
                    orderNo, userId, status, e.getMessage());
        }
    }

    /**
     * 是否有活跃事务。
     *
     * <p>两个条件都要判：{@code isSynchronizationActive()} 只说明「有人 init 了同步器」
     * （测试与嵌套场景下可以单独存在），{@code isActualTransactionActive()} 才说明真的在一个事务里。
     * 只判前者会在没有事务时把推送登记到一个永远不会 afterCommit 的同步器上，消息静默丢失。
     */
    private boolean isTransactionActive() {
        return TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive();
    }
}
