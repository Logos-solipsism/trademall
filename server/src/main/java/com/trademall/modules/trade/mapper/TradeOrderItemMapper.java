package com.trademall.modules.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.trade.entity.TradeOrderItem;
import org.apache.ibatis.annotations.Mapper;

/** 普通订单明细：只做插入与按订单号读取，明细行不可变。 */
@Mapper
public interface TradeOrderItemMapper extends BaseMapper<TradeOrderItem> {
}
