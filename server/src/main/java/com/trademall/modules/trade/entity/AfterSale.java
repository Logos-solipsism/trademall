package com.trademall.modules.trade.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 售后退款单：一单一条、整单退。
 *
 * <p>唯一索引 uk_order_no 把「一个订单只能申请一次退款」焊在数据库上，
 * 服务层在插入前还会先查一次，冲突时给出「该订单已提交过退款申请」而不是一条 SQL 异常。
 */
@Data
@TableName("after_sale")
public class AfterSale {

    public static final String STATUS_APPLIED = "APPLIED";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_REFUNDED = "REFUNDED";

    /** 退款原因的展示上限，与 reason VARCHAR(200) 对齐 */
    public static final int REASON_MAX_LENGTH = 200;

    /** 商家备注的展示上限，与 remark VARCHAR(200) 对齐 */
    public static final int REMARK_MAX_LENGTH = 200;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String afterSaleNo;

    private String orderNo;

    private Long userId;

    /** 订单所属商家快照：申请时抄订单的 merchant_id，审批时以订单为准 */
    private Long merchantId;

    /** 退款金额（分）：整单退，等于订单 total_amount */
    private Integer amount;

    private String reason;

    private String status;

    private String remark;

    private LocalDateTime refundTime;

    private Integer version;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
