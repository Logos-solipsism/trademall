package com.trademall.modules.logistics.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 订单物流轨迹：发货之后「包裹到哪了」的那条时间线。
 *
 * <p><b>没有 deleted 字段，这是设计而不是遗漏。</b>轨迹是不可变的事件流：写错了应该补一条更正
 * （「上一站录错，实际 14:05 到达」），而不是把历史抹掉 —— 抹掉之后就再也答不上
 * 「用户当时看到的物流是什么样」，而那正是售后纠纷里唯一能对质的东西。
 * 逻辑删除列会给「删掉一条轨迹」提供一个看起来无害的入口，所以这里干脆不给。
 *
 * <p><b>trace_time 与 create_time 是两件事</b>：前者是事情真正发生的时间（商家可能事后补录，
 * 也可能照抄快递公司的上报时间），后者是这一行落库的时间。合成一个字段的话，
 * 「补录的三天前轨迹」会永远排在「刚刚补录的另一条」后面，评论区里没人看得懂。
 *
 * <p><b>status_desc 存原文而不是枚举</b>：真实快递公司有几十种状态码，映射成本平台认可的几个值
 * 需要一个没人维护的字典，而这条链路上根本没人消费那个枚举 —— 展示原文反而信息量更大。
 */
@Data
@TableName("order_logistics_trace")
public class OrderLogisticsTrace {

    /** 状态描述的最大长度：与 DDL 的 VARCHAR(100) 对齐，超长在服务层就挡住，不让它在 SQL 层报错 */
    public static final int STATUS_DESC_MAX_LENGTH = 100;

    /** 所在地的最大长度：与 DDL 的 VARCHAR(100) 对齐 */
    public static final int LOCATION_MAX_LENGTH = 100;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String orderNo;

    private LocalDateTime traceTime;

    private String statusDesc;

    private String location;

    private LocalDateTime createTime;
}
