package com.trademall.modules.address.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 收货地址。is_default 的「全用户唯一」由服务层在事务内先清后设保证（不是数据库约束能表达的）。 */
@Data
@TableName("user_address")
public class UserAddress {

    public static final Integer DEFAULT_YES = 1;
    public static final Integer DEFAULT_NO = 0;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String receiverName;

    private String receiverPhone;

    private String province;

    private String city;

    private String district;

    private String detail;

    private Integer isDefault;

    @TableLogic
    private Integer deleted;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
