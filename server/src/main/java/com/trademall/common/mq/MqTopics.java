package com.trademall.common.mq;

/**
 * Topic 规划。
 * 抢购接口只做"资格校验 + 发消息"，写订单、扣数据库库存、超时关单、缓存补偿全部在消费端完成。
 */
public final class MqTopics {

    /** 抢购下单（削峰：把数据库写入从抢购接口里挪走） */
    public static final String ORDER_CREATE = "topic_order_create";

    /** 订单超时关单（延迟消息，到点由消费者关单并回滚库存） */
    public static final String ORDER_TIMEOUT = "topic_order_timeout";

    /** 缓存删除补偿（删缓存失败时重试，另有延迟双删用同一条链路） */
    public static final String CACHE_EVICT = "topic_cache_evict";

    public static final String CG_ORDER_CREATE = "cg_order_create";
    public static final String CG_ORDER_TIMEOUT = "cg_order_timeout";
    public static final String CG_CACHE_EVICT = "cg_cache_evict";

    /*
     * 死信 topic：RocketMQ 的约定是 "%DLQ%" + 原消费组名，消息重试次数耗尽后由 broker 自动投过来。
     * 死信消费组必须另起一个：复用原组会让重放的消息又被原逻辑消费一遍，
     * 而原逻辑已经证明处理不了它（否则不会进死信）。
     */
    /** 抢购下单消息重试耗尽 */
    public static final String DLQ_ORDER_CREATE = "%DLQ%" + CG_ORDER_CREATE;
    /** 超时关单消息重试耗尽 */
    public static final String DLQ_ORDER_TIMEOUT = "%DLQ%" + CG_ORDER_TIMEOUT;
    /** 缓存删除补偿消息重试耗尽 */
    public static final String DLQ_CACHE_EVICT = "%DLQ%" + CG_CACHE_EVICT;

    public static final String DLQ_CG_ORDER_CREATE = "cg_dlq_order_create";
    public static final String DLQ_CG_ORDER_TIMEOUT = "cg_dlq_order_timeout";
    public static final String DLQ_CG_CACHE_EVICT = "cg_dlq_cache_evict";

    /*
     * 普通订单（购物车结算）的超时关单链路：与抢购链路各走各的 topic 和消费组。
     * 两条业务线的关单逻辑虽然都是"条件更新 + 回补库存"，但订单表、单号、超时时长都不同；
     * 共用一条 topic 会让两边消费者互相抢消息，扩缩容时也无法独立调整。
     */
    /** 普通订单超时关单（延迟消息） */
    public static final String TRADE_ORDER_TIMEOUT = "topic_trade_order_timeout";
    public static final String CG_TRADE_ORDER_TIMEOUT = "cg_trade_order_timeout";
    /** 普通订单超时关单消息重试耗尽 */
    public static final String DLQ_TRADE_ORDER_TIMEOUT = "%DLQ%" + CG_TRADE_ORDER_TIMEOUT;
    public static final String DLQ_CG_TRADE_ORDER_TIMEOUT = "cg_dlq_trade_order_timeout";

    private MqTopics() {
    }
}
